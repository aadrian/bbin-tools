(ns sdk-helper.core
  "Helper for SDKMAN where the `sdk` client's ergonomics or defaults are weak. Never installs or switches
  anything. See README.md for usage and HANDOVER.md for the design.
  One file on purpose (bbin-tools publishes single-file scripts); sections: log, sdkman, patch, CLI."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.string :as str]))

;; ================================================================ log
;; Minimal levelled logging to stderr, so stdout stays free for results.
;; The level is set once from the CLI options (--verbose / --quiet).

(def levels {:debug 0 :info 1 :warn 2 :error 3})

(def ^:dynamic *level* :info)

(def prefixes {:debug "  " :info "- " :warn "! " :error "Error: "})

(defn enabled? [level]
  (>= (levels level) (levels *level*)))

(defn level-for
  "Log level from parsed CLI options: --verbose wins over --quiet."
  [{:keys [verbose quiet]}]
  (cond verbose :debug
        quiet :warn
        :else :info))

(defn log [level & xs]
  (when (enabled? level)
    (binding [*out* *err*]
      (println (str (prefixes level) (str/join " " xs))))))

(defn debug [& xs] (apply log :debug xs))
(defn info [& xs] (apply log :info xs))
(defn warn [& xs] (apply log :warn xs))
(defn error [& xs] (apply log :error xs))

;; ================================================================ sdkman
;; Read-only access to SDKMAN: its settings and installed versions under SDKMAN_DIR, and the candidates
;; API (plain text, the same endpoints the `sdk` client uses). Nothing is cached, like `sdk`.

(def default-api "https://api.sdkman.io/2")

;; ---------------------------------------------------------------- settings

(defn parse-config
  "`key=value` lines of etc/config -> {\"key\" \"value\"}; blank lines and # comments skipped."
  [text]
  (into {} (for [line (str/split-lines (or text ""))
                 :let [[_ k v] (re-matches #"\s*([^#=\s][^=]*?)\s*=\s*(.*?)\s*" line)]
                 :when k]
             [k v])))

(defn- slurp-if [f] (when (fs/regular-file? f) (slurp (fs/file f))))

(defn sdkman-settings
  "Where SDKMAN lives and how to reach its API, as the `sdk` client sees it.
  `env` is a map like (System/getenv); the home directory comes from user.home (tests can override it)."
  ([] (sdkman-settings (System/getenv)))
  ([env]
   (let [dir (or (get env "SDKMAN_DIR") (str (fs/path (System/getProperty "user.home") ".sdkman")))
         config (parse-config (slurp-if (fs/path dir "etc" "config")))
         seconds #(some-> (get config %) parse-long)]
     {:dir dir
      :api (or (get env "SDKMAN_CANDIDATES_API") default-api)
      :platform (or (some-> (slurp-if (fs/path dir "var" "platform")) str/trim not-empty) "linuxx64")
      :connect-timeout (or (seconds "sdkman_curl_connect_timeout") 7)
      :max-time (or (seconds "sdkman_curl_max_time") 10)
      :insecure (= "true" (get config "sdkman_insecure_ssl"))})))

;; ---------------------------------------------------------------- local state

(defn cached-candidates
  "Candidate ids from SDKMAN's own cache (var/candidates, refreshed by `sdk update`), or nil."
  [{:keys [dir]}]
  (some-> (slurp-if (fs/path dir "var" "candidates")) str/trim not-empty (str/split #",")))

(defn installed
  "Installed versions of `candidate` and the one `current` points to: {:versions [...] :current v}.
  Versions are sorted as strings; nil when nothing is installed."
  [{:keys [dir]} candidate]
  (let [d (fs/path dir "candidates" candidate)
        link (fs/path d "current")]
    (when (fs/directory? d)
      (let [versions (->> (fs/list-dir d)
                          (filter fs/directory?)
                          (map (comp str fs/file-name))
                          (remove #{"current"})
                          sort
                          vec)]
        (when (seq versions)
          {:versions versions
           :current (when (fs/sym-link? link) (str (fs/file-name (fs/read-link link))))})))))

;; ---------------------------------------------------------------- API

(defn- client [{:keys [connect-timeout insecure]}]
  (http/client (cond-> {:connect-timeout (* 1000 connect-timeout)}
                 insecure (assoc :ssl-context {:insecure true}))))

(defn fetch
  "GET `path` (below the API base) as text. Network or API trouble -> ex-info of type ::network."
  [{:keys [api max-time] :as settings} path]
  (let [url (str api path)]
    (debug "GET" url)
    (let [{:keys [status body]}
          (try
            (http/get url {:client (client settings) :timeout (* 1000 max-time) :throw false})
            (catch Exception e
              (throw (ex-info (str "Cannot reach " api ": " (or (ex-message e) (.getName (class e))))
                              {:type ::network :url url} e))))]
      (cond
        (not= 200 status) (throw (ex-info (str "SDKMAN API answered " status " for " url) {:type ::network :url url}))
        (re-find #"(?i)<html" (str body)) (throw (ex-info (str "SDKMAN API answered with an HTML page for " url
                                                                " (proxy or maintenance?)")
                                                           {:type ::network :url url}))
        :else body))))

(defn parse-candidate-list
  "The long text of /candidates/list -> [{:id :name :version :url}], in API order. Each candidate is a
  block between lines of 80 dashes: `Name (default-version)   url`, the description, `$ sdk install <id>`."
  [text]
  (vec (for [block (rest (str/split text #"(?m)^-{80}\s*$"))
             :let [[_ name version url] (re-find #"(?m)^(\S.*?) \(([^)]*)\)\s+(\S+)\s*$" block)
                   id (second (re-find #"\$ sdk install (\S+)" block))]
             :when (and id name)]
         {:id id :name name :version version :url url})))

(defn candidate-list [settings]
  (parse-candidate-list (fetch settings "/candidates/list")))

(defn all-candidates
  "Candidate ids: SDKMAN's cache, else the API."
  [settings]
  (or (cached-candidates settings)
      (str/split (str/trim (fetch settings "/candidates/all")) #",")))

(defn versions-table
  "The versions table `sdk list <candidate>` shows, with the installed/current markers filled in."
  [{:keys [platform] :as settings} candidate]
  (let [{:keys [versions current]} (installed settings candidate)
        enc #(java.net.URLEncoder/encode (str %) "UTF-8")]
    (fetch settings (str "/candidates/" (enc candidate) "/" platform "/versions/list"
                         "?current=" (enc (or current ""))
                         "&installed=" (enc (str/join "," versions))))))

;; ================================================================ patch
;; Switch `sdk list <candidate>` over to `sdk-helper list <candidate>`, via SDKMAN's extension hook:
;; `sdkman-init.sh` sources `<SDKMAN_DIR>/ext/sdkman-*.sh` after its own `src/`, so a file there can wrap
;; the `__sdk_list` function. The ext file (the hook) stays installed; the wrapper checks a flag file on
;; every call, so `on`/`off` only touch the flag and work at once in every shell that has the hook loaded.
;; Only shells that were already open when the hook was first installed need it sourced once. The hook
;; exports SDK_HELPER_HOOK=1 so sdk-helper can tell whether its parent shell has it. Plain `sdk list` is
;; never redirected.

(defn hook-file [{:keys [dir]}] (fs/path dir "ext" "sdkman-sdk-helper.sh"))

(defn flag-file
  "~/.config/sdk-helper/patch-in (XDG_CONFIG_HOME respected), as the wrapper computes it."
  ([] (flag-file (System/getenv)))
  ([env]
   (fs/path (or (not-empty (get env "XDG_CONFIG_HOME")) (fs/path (System/getProperty "user.home") ".config"))
            "sdk-helper" "patch-in")))

(def hook-script
  "The hook, for bash and zsh (sdkman-init.sh runs in both). `typeset -f`, not bash's `declare -F`: in
  zsh `-F` declares a float parameter, so that test was always true and left `__sdk_list=0.0` behind.
  Checked by hand 2026-12-29 in zsh 5.9, macOS bash 3.2 and bash 5.2; `patch-test` runs bash only."
  "# Written by `sdk-helper patch on`, removed by `sdk-helper patch uninstall`. Do not edit.
# Wraps SDKMAN's __sdk_list: `sdk list <candidate>` runs `sdk-helper list <candidate>` while the flag file
# exists (`sdk-helper patch on|off`); plain `sdk list` and everything else stay SDKMAN's.
if typeset -f __sdk_list >/dev/null && ! declare -f __sdk_list | grep -q __sdk_helper_orig_list; then
	export SDK_HELPER_HOOK=1
	eval \"$(declare -f __sdk_list | sed '1s/__sdk_list/__sdk_helper_orig_list/')\"
	__sdk_list() {
		if [[ -n \"$1\" && -f \"${XDG_CONFIG_HOME:-$HOME/.config}/sdk-helper/patch-in\" ]] && command -v sdk-helper >/dev/null; then
			echo \"(sdk-helper patch-in: sdk list $* -> sdk-helper list $*; 'sdk-helper patch off' to undo)\" >&2
			sdk-helper list \"$@\"
		else
			__sdk_helper_orig_list \"$@\"
		fi
	}
fi
")

(defn sdkman-has-list-fn?
  "Does SDKMAN still define __sdk_list (the function the wrapper replaces)?"
  [{:keys [dir]}]
  (let [f (fs/path dir "src" "sdkman-list.sh")]
    (and (fs/exists? f) (boolean (re-find #"(?m)^\s*(function\s+)?__sdk_list\b" (slurp (fs/file f)))))))

(defn patch-state
  "`settings` from sdkman-settings plus :flag (the flag file path) and :hook (the parent shell has the hook)."
  [{:keys [flag hook] :as settings}]
  (let [ext (hook-file settings)]
    {:flag (fs/exists? flag)
     :hook (boolean hook)
     :ext (cond (not (fs/exists? ext)) :missing
                (= hook-script (slurp (fs/file ext))) :current
                :else :outdated)
     :list-fn (sdkman-has-list-fn? settings)
     :on-path (boolean (fs/which "sdk-helper"))}))

(defn- patch-warnings [{:keys [list-fn on-path]}]
  (when-not list-fn (warn "SDKMAN no longer defines __sdk_list; the patch has no effect"))
  (when-not on-path (warn "sdk-helper is not on the PATH; the patch falls back to SDKMAN's list")))

(def source-hint "source \"$SDKMAN_DIR/bin/sdkman-init.sh\"")

(defn patch-status! [settings]
  (let [{:keys [flag ext hook] :as st} (patch-state settings)]
    (println (str "patch: " (if (and flag (not= :missing ext)) "on" "off")))
    (println (str "  flag file " (:flag settings) ": " (if flag "present" "missing")))
    (println (str "  hook      " (hook-file settings) ": " (name ext)))
    (println (str "  this shell: hook " (if hook "loaded" "not loaded")))
    (when (and flag (= :missing ext)) (warn "Flag without hook: run `sdk-helper patch on` again"))
    (when (= :outdated ext) (warn "Hook from another sdk-helper version: `sdk-helper patch on` rewrites it"))
    (when (and (not hook) (not= :missing ext))
      (warn "This shell was opened before the hook was installed; run once:" source-hint))
    (patch-warnings st)))

(defn patch-on!
  "Install (or refresh) the hook, then set the flag."
  [settings]
  (let [ext (hook-file settings) flag (:flag settings) before (patch-state settings)]
    (fs/create-dirs (fs/parent ext))
    (when-not (= :current (:ext before))
      (spit (fs/file ext) hook-script)
      (info "Wrote" (str ext)))
    (when-not (:flag before)
      (fs/create-dirs (fs/parent flag))
      (spit (fs/file flag) "")
      (info "Created" (str flag)))
    (println "patch: on. `sdk list <candidate>` runs `sdk-helper list <candidate>`.")
    (when-not (:hook before)
      (println "This shell was opened before the hook was installed; run once here (new shells have it):")
      (println (str "  " source-hint)))
    (patch-warnings before)))

(defn patch-off!
  "Remove the flag only: instant in every shell; the hook stays for the next `on`."
  [settings]
  (when (fs/delete-if-exists (:flag settings))
    (info "Removed" (str (:flag settings))))
  (println "patch: off. `sdk list <candidate>` is SDKMAN's again."))

(defn patch-uninstall!
  "Remove flag and hook. Open shells keep the wrapper until they close, but without the flag it calls SDKMAN's."
  [settings]
  (doseq [f [(:flag settings) (hook-file settings)]]
    (when (fs/delete-if-exists f)
      (info "Removed" (str f))))
  (println "patch: uninstalled. `sdk list <candidate>` is SDKMAN's again."))

(defn patch!
  "`patch` with `arg` nil, \"on\", \"off\" or \"uninstall\". The flag file and whether the parent shell
  has the hook come from the environment unless given in `settings`."
  [settings arg]
  (let [settings (cond-> (update settings :flag #(or % (flag-file)))
                   (not (contains? settings :hook)) (assoc :hook (= "1" (System/getenv "SDK_HELPER_HOOK"))))]
    (case arg
      nil (patch-status! settings)
      "on" (patch-on! settings)
      "off" (patch-off! settings)
      "uninstall" (patch-uninstall! settings)
      (throw (ex-info (str "Unknown patch argument: " arg " (on, off, uninstall or nothing)")
                      {:type ::usage})))))

;; ================================================================ CLI

(def version "0.1.0")

(def usage
  "Usage: sdk-helper [--verbose | --quiet] list [<text> | <candidate>]
       sdk-helper [--verbose | --quiet] patch [on | off | uninstall]
       sdk-helper --help | --version
`l` is short for `list`.")

(def spec
  {:verbose {:coerce :boolean :desc "Log details (debug level)"}
   :quiet {:alias :q :coerce :boolean :desc "Log only warnings and errors"}
   :help {:alias :h :coerce :boolean :desc "Show this help"}
   :version {:alias :v :coerce :boolean :desc "Show the version"}})

(def help
  (str usage "

Helper for SDKMAN where the sdk client is awkward. Never installs anything;
the only write into SDKMAN_DIR is the opt-in `patch on`.

Commands:
  list    All available candidates, one line each: id, default version,
          name, homepage (the short form `sdk list` lacks). With <text>,
          only candidates whose id or name contains it.
  list <candidate>
          The versions table of `sdk list <candidate>`, printed without
          a pager, so it stays in the terminal and can be copied.
  patch [on | off | uninstall]
          Make `sdk list <candidate>` (also `sdk l <candidate>`) run
          `sdk-helper list <candidate>`; plain `sdk list` stays SDKMAN's.
          `on` installs the hook $SDKMAN_DIR/ext/sdkman-sdk-helper.sh
          (SDKMAN's extension folder) once and sets the flag file
          ~/.config/sdk-helper/patch-in; `off` removes the flag. Both are
          instant in every shell that has the hook loaded (shells opened
          before the first `on` need it sourced once). `uninstall`
          removes flag and hook. Without an argument: the current state.

Exit codes: 0 ok, 2 usage, 3 network or SDKMAN API trouble.

Options:
" (cli/format-opts {:spec spec})))

;; ---------------------------------------------------------------- pure

(def multi-vendor
  "Candidates with several vendors' builds (a Vendor column in their versions table). SDKMAN's default
  version and homepage for them are one vendor's (Java: Temurin), so they are left out. Checked
  2026-10-07 against all 78 candidates: only java."
  #{"java"})

(def max-version-width
  "Cap for the version column; a longer version (tornadovm 7.1.0-jdk21-opencl) shifts only its own row."
  12)

(defn candidate-rows
  "Candidates -> [id version name url] rows, multi-vendor ones without version and url."
  [candidates]
  (for [{:keys [id version name url]} candidates]
    (if (multi-vendor id)
      [id "" name ""]
      [id version name url])))

(defn- pad [s width] (format (str "%-" (max 1 width) "s") s))

(defn table
  "Rows -> aligned lines, two spaces between columns, no trailing spaces. Column widths fit the data,
  capped by `caps` ({column-index max}); longer values just push the rest of their row."
  [rows caps]
  (when (seq rows)
    (let [n (count (first rows))
          widths (vec (for [i (range n)]
                        (let [w (apply max (map #(count (nth % i)) rows))]
                          (min w (get caps i w)))))]
      (for [row rows]
        (str/trimr (str/join "  " (map-indexed (fn [i v] (if (= i (dec n)) v (pad v (widths i)))) row)))))))

(defn matching
  "Candidates whose id or name contains `text` (case-insensitive)."
  [candidates text]
  (let [t (str/lower-case text)]
    (filter #(or (str/includes? (str/lower-case (:id %)) t)
                 (str/includes? (str/lower-case (:name %)) t))
            candidates)))

(defn tidy-table
  "SDKMAN's versions table without trailing spaces on each line."
  [text]
  (str (str/join "\n" (map str/trimr (str/split-lines text))) "\n"))

;; ---------------------------------------------------------------- IO

(defn list-candidates! [settings text]
  (let [all (candidate-list settings)
        shown (if text (matching all text) all)]
    (if (seq shown)
      (run! println (table (candidate-rows shown) {1 max-version-width}))
      (throw (ex-info (str "No candidate id or name contains " (pr-str text)) {:type ::usage})))))

(defn list-versions!
  "The versions table, printed (no pager: it stays in the terminal like any other output)."
  [settings candidate]
  (print (tidy-table (versions-table settings candidate)))
  (flush))

(defn list!
  "`list` -> all candidates; `list <candidate>` (exact id) -> its versions; else a filter on id/name."
  [arg]
  (let [settings (sdkman-settings)]
    (cond
      (nil? arg) (list-candidates! settings nil)
      (some #{arg} (all-candidates settings)) (list-versions! settings arg)
      :else (list-candidates! settings arg))))

(defn parse
  "{:args [positional...] :opts {...}}; throws ex-info on unknown options."
  [args]
  (cli/parse-args args {:spec spec :restrict true}))

(defn -main [& args]
  (try
    (let [{:keys [opts] pos :args} (parse args)]
      (binding [*level* (level-for opts)]
        (debug "args:" (pr-str args) "opts:" (pr-str opts))
        (cond
          (:help opts) (println help)
          (:version opts) (println "sdk-helper" version)
          (empty? pos) (println usage)
          (and (#{"list" "l"} (first pos)) (<= (count pos) 2)) (list! (second pos))
          (and (= "patch" (first pos)) (<= (count pos) 2)) (patch! (sdkman-settings) (second pos))
          :else (throw (ex-info (str "Unknown command: " (str/join " " pos)) {:type ::usage})))))
    (catch clojure.lang.ExceptionInfo e
      (let [type (:type (ex-data e))
            usage? (#{:org.babashka/cli ::usage} type)]
        (error (ex-message e))
        (when usage? (binding [*out* *err*] (println usage)))
        (System/exit (cond usage? 2
                           (= ::network type) 3
                           :else 1))))))

;; Run as a script (`bb core.clj`, a bbin URL install), where nothing calls -main. False under `-m`.
(when (= *file* (System/getProperty "babashka.file")) (apply -main *command-line-args*))
