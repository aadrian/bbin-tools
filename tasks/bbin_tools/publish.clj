(ns bbin-tools.publish
  "Checks a tool's own repo against the publishing rules and copies its single source file into a platform
  directory of this repo."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def platforms #{"any" "linux" "macos"})

(def raw-base "https://raw.githubusercontent.com/aadrian/bbin-tools/master")

(def guard "(when (= *file* (System/getProperty \"babashka.file\")) (apply -main *command-line-args*))")

;; Libraries built into bb 1.13: no babashka.deps/add-deps needed.
(def built-in-libs
  '#{org.clojure/clojure babashka/fs babashka/process org.babashka/cli babashka/cli org.babashka/http-client
     babashka/babashka.curl cheshire/cheshire clj-commons/clj-yaml selmer/selmer hiccup/hiccup
     org.clojure/tools.cli org.clojure/data.csv org.clojure/data.xml org.clojure/core.async
     org.clojure/core.match org.clojure/test.check org.clojure/tools.logging com.cognitect/transit-clj
     rewrite-clj/rewrite-clj borkdude/edamame nrepl/bencode})

(defn- die [& xs]
  (binding [*out* *err*] (println (apply str xs)))
  (System/exit 1))

(defn- normalize [s] (str/replace (str/trim s) #"\s+" " "))

(defn- read-edn [f] (when (fs/exists? f) (edn/read-string (slurp (str f)))))

(defn- sh [dir & cmd]
  (let [{:keys [exit out]} @(apply p/process {:dir (str dir) :out :string :err :string} cmd)]
    (when (zero? exit) (str/trim out))))

;; ---------------------------------------------------------------------------------------------------------------
;; Tool facts

(defn tool-info [tool-dir]
  (let [dir (fs/absolutize tool-dir)
        _ (when-not (fs/directory? dir) (die "not a directory: " tool-dir))
        srcs (if (fs/directory? (fs/path dir "src"))
               (->> (fs/glob (fs/path dir "src") "**.{clj,cljc,bb}") (map str) sort vec)
               [])
        src (when (= 1 (count srcs)) (first srcs))
        text (some-> src slurp)
        ns-name (some->> text (re-find #"(?m)^\(ns\s+([^\s()]+)") second)
        bin-name (some-> (read-edn (fs/path dir "bb.edn")) :bbin/bin keys first name)
        cmd-name (or bin-name (some-> ns-name (str/split #"\.") first))]
    {:dir dir
     :srcs srcs
     :src src
     :text text
     :ns-name ns-name
     :cmd-name cmd-name
     :file-name (some-> cmd-name (str/replace "-" "_") (str ".clj"))
     :deps (keys (:deps (read-edn (fs/path dir "deps.edn"))))}))

;; ---------------------------------------------------------------------------------------------------------------
;; Rules: each returns nil when met, else a problem string

(defn- rule-single-ns [{:keys [srcs ns-name dir]}]
  (cond
    (empty? srcs) "no source file under src/"
    (< 1 (count srcs)) (str (count srcs) " source files under src/, one needed: "
                            (str/join ", " (map #(str (fs/relativize dir %)) srcs)))
    (nil? ns-name) "no (ns ...) form found"))

(defn- rule-no-resource [{:keys [text]}]
  (when (re-find #"\bio/resource\b|clojure\.java\.io/resource" text)
    "uses io/resource; inline the resource as data"))

(defn- rule-deps [{:keys [deps text]}]
  (let [missing (remove #(or (built-in-libs %)
                             (and (str/includes? text "add-deps") (str/includes? text (str %))))
                        deps)]
    (when (seq missing)
      (str "not built into bb and not loaded with babashka.deps/add-deps: " (str/join ", " missing)))))

(defn- rule-guard [{:keys [text]}]
  (when-not (str/ends-with? (normalize text) (normalize guard))
    (str "the file must end with " guard)))

(defn- rule-platform [{:keys [text]} platform]
  (when (and (not= "any" platform) (not (str/includes? text "os.name")))
    (str "a " platform "/ tool must refuse on other platforms (clear message, non-zero exit); "
         "no os.name check found")))

(defn- rule-no-private [{:keys [text]}]
  (let [home (System/getProperty "user.home")
        email (sh "." "git" "config" "user.email")
        hits (filter #(and (seq %) (str/includes? text %)) [home email])]
    (when (seq hits)
      (str "contains private data: " (str/join ", " hits)))))

(defn- rule-smoke [{:keys [src file-name]}]
  (let [tmp (fs/create-temp-dir {:prefix "bbin-tools-smoke"})
        f (fs/path tmp file-name)]
    (try
      (fs/copy src f)
      (let [proc (p/process {:dir (str tmp) :out :string :err :string} "bb" (str f) "--help")
            res (deref proc 30000 ::timeout)]
        (cond
          (= ::timeout res) (do (p/destroy-tree proc) "bb <file> --help in an empty dir: no exit after 30s")
          (not (zero? (:exit res))) (str "bb <file> --help in an empty dir: exit " (:exit res)
                                         (when-let [e (not-empty (str/trim (:err res)))]
                                           (str "\n    " (str/replace e "\n" "\n    "))))
          (str/blank? (:out res)) "bb <file> --help in an empty dir: exit 0 but no output (-main not called?)"))
      (finally (fs/delete-tree tmp)))))

(defn check
  "Returns [[rule problem-or-nil] ...]. Rules after a failed rule 1 are skipped (nothing to check)."
  [info platform]
  (let [r1 (rule-single-ns info)]
    (if r1
      [["1 single namespace" r1]]
      [["1 single namespace" nil]
       ["2 no io/resource" (rule-no-resource info)]
       ["3 deps built into bb" (rule-deps info)]
       ["4 -main guard at end" (rule-guard info)]
       ["5 smoke test" (rule-smoke info)]
       ["6 platform refusal" (rule-platform info platform)]
       ["7 no private data" (rule-no-private info)]])))

(defn- print-results [results]
  (doseq [[rule problem] results]
    (println (format "%-24s %s" rule (if problem (str "FAIL  " problem) "ok")))))

;; ---------------------------------------------------------------------------------------------------------------
;; Tasks

(defn- parse-args [[tool-dir platform :as args] task]
  (when-not (and (= 2 (count args)) (platforms platform))
    (die "usage: bb " task " <tool-dir> <platform>   (platform: " (str/join ", " (sort platforms)) ")"))
  [tool-dir platform])

(defn publishable? [args]
  (let [[tool-dir platform] (parse-args args "publishable?")
        info (tool-info tool-dir)
        results (check info platform)]
    (print-results results)
    (when (some second results) (System/exit 1))
    (println "\npublishable as" (str platform "/" (:file-name info)) "->" (:cmd-name info))))

(defn- run-tests
  "Runs the tool's own `bb test` in its dir; exits on failure. No test task: warns and goes on."
  [dir]
  (if (contains? (:tasks (read-edn (fs/path dir "bb.edn"))) 'test)
    (do (println "\nbb test in the tool's repo")
        (let [{:keys [exit]} @(p/process {:dir (str dir) :inherit true} "bb" "test")]
          (when-not (zero? exit) (die "\nnot published: bb test exit " exit))))
    (println "\nwarning: no test task in the tool's bb.edn; publishing untested")))

(defn publish [args]
  (let [[tool-dir platform] (parse-args args "publish")
        {:keys [dir src text file-name cmd-name] :as info} (tool-info tool-dir)
        results (check info platform)]
    (print-results results)
    (when (some second results) (die "\nnot published"))
    (let [dirty (sh dir "git" "status" "--porcelain" "--" src "test")
          commit (sh dir "git" "rev-parse" "--short" "HEAD")
          elsewhere (->> (disj platforms platform) (map #(fs/path % file-name)) (filter fs/exists?))
          target (fs/path platform file-name)
          url (str raw-base "/" platform "/" file-name)
          version (second (re-find #"\(def\s+(?:\^:\S+\s+)?version\s+\"([^\"]+)\"" text))]
      (cond
        (nil? commit) (die "\nnot published: " dir " is not a git repo with commits")
        (seq dirty) (die "\nnot published: uncommitted changes in the tool's repo:\n" dirty)
        (seq elsewhere) (die "\nnot published: already in " (str/join ", " (map str elsewhere))
                             "; move it with git mv first"))
      (run-tests dir)
      (fs/create-dirs platform)
      (let [old (when (fs/exists? target) (slurp (str target)))]
        (fs/copy src target {:replace-existing true})
        (println)
        (println (cond (nil? old) "added  " (= old text) "same   " :else "updated") (str target))
        (println "command" cmd-name (if version (str "(version " version ")") "(no version def)"))
        (println "source  commit" commit "of the tool's repo")
        (println "install bbin install" url)
        (when-not (and (fs/exists? "README.md") (str/includes? (slurp "README.md") url))
          (println "\nREADME.md lacks this install line; add the tool to the" platform "section."))))))
