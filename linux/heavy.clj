(ns heavy.core
  "Run a memory/disk-heavy command so the desktop stays usable: in a capped, low-priority systemd scope, only
  when memory is free, one at a time per user on the machine."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.nio.channels FileChannel]
           [java.nio.file OpenOption StandardOpenOption]
           [java.time Instant LocalDateTime OffsetDateTime ZoneId]
           [java.time.format DateTimeFormatter]
           [sun.misc Signal SignalHandler]))

(def version "0.1.0")

;; Captured at load time: the inner process (inside the scope) runs this same file.
(def ^:private self-file *file*)

;; ---------------------------------------------------------------------------------------------------------------
;; Constants

(def exit-usage 64)
(def exit-refused 69)
(def exit-internal 70)
(def exit-busy 75)

(def default-high-g 3)
(def default-timeout-ms (* 5 60 1000))
(def reserve-g 4)
(def max-pressure 1.0)
(def max-aqu-sz 1.0)
(def max-await-ms 10.0)
(def min-ops-for-await 10)
(def max-swap-mb-s 1.0)
(def log-max-bytes (* 1024 1024))
(def gib (* 1024 1024 1024))

;; ---------------------------------------------------------------------------------------------------------------
;; Small helpers

(defn- now-ms [] (System/currentTimeMillis))

(defn- own-pid [] (.pid (java.lang.ProcessHandle/current)))

(defn sh-quote
  "Quote `s` for display as a shell word, only when needed."
  [s]
  (if (re-matches #"[A-Za-z0-9_@%+=:,./-]+" s)
    s
    (str "'" (str/replace s "'" "'\\''") "'")))

(defn cmd-str [cmd] (str/join " " (map sh-quote cmd)))

(defn tilde
  "Replace the home dir prefix of `path` with ~."
  [path home]
  (let [path (str path)]
    (cond (= path home) "~"
          (str/starts-with? path (str home "/")) (str "~" (subs path (count home)))
          :else path)))

(defn fmt-duration
  "45s, 3m12s, 1h05m."
  [ms]
  (let [s (quot (max 0 ms) 1000)
        h (quot s 3600) m (quot (rem s 3600) 60) sec (rem s 60)]
    (cond (pos? h) (format "%dh%02dm" h m)
          (pos? m) (format "%dm%02ds" m sec)
          :else (format "%ds" sec))))

(defn fmt-gib
  "Bytes in systemd's units (G = GiB, M = MiB): 2.9G, 4G, 120M."
  [bytes]
  (cond (and (pos? bytes) (zero? (rem bytes gib))) (str (quot bytes gib) "G")
        (< bytes gib) (str (quot bytes (* 1024 1024)) "M")
        :else (format "%.1fG" (/ (double bytes) gib))))

(defn- fmt-clock [ms]
  (.format (LocalDateTime/ofInstant (Instant/ofEpochMilli ms) (ZoneId/systemDefault))
           (DateTimeFormatter/ofPattern "HH:mm:ss")))

(defn- msg
  "Print one heavy line on stderr."
  [& parts]
  (binding [*out* *err*]
    (println (str "heavy: " (apply str parts)))
    (flush)))

(defn- read-file
  "File contents or nil. Not `slurp`: in bb it fails on /proc files with \"Invalid argument\"."
  [path]
  (try (String. (java.nio.file.Files/readAllBytes (fs/path (str path))) "UTF-8") (catch Exception _ nil)))

;; ---------------------------------------------------------------------------------------------------------------
;; Arguments

(defn parse-mem
  "\"6G\" -> {:high 6 :max 8}. MemoryMax is ceil(high * 4/3). nil if invalid."
  [s]
  (when-let [[_ n] (re-matches #"(?i)(\d+)g" (str s))]
    (let [high (parse-long n)]
      (when (<= 1 high 256)
        {:high high :max (long (Math/ceil (/ (* high 4) 3.0)))}))))

(defn parse-duration
  "\"30s\", \"5m\", \"1h\", \"0\", \"90\" (seconds) -> ms. nil if invalid."
  [s]
  (when-let [[_ n unit] (re-matches #"(\d+)([smh]?)" (str s))]
    (* (parse-long n) 1000 (case unit "m" 60 "h" 3600 1))))

(defn- usage-error [text] (throw (ex-info text {:exit exit-usage})))

(defn parse-args
  "Options only before the command; the first non-option word starts it. Returns a map with :mode
  (:run :status :help :version :inner), :mem, :timeout-ms, :force, :cmd, :result-file (inner)."
  [args]
  (let [mem0 (parse-mem (str default-high-g "G"))]
    (cond
      (= ["status"] (vec args)) {:mode :status}
      (= "--inner" (first args))
      (let [[_ result-file sep & cmd] args]
        (when (or (nil? result-file) (not= "--" sep) (empty? cmd)) (usage-error "--inner: bad arguments"))
        {:mode :inner :result-file result-file :cmd (vec cmd)})
      :else
      (loop [[a & more :as args] args
             opts {:mode :run :mem mem0 :mem-given false :timeout-ms default-timeout-ms :force false}]
        (let [opt-val (fn [name v]
                        (when (nil? v) (usage-error (str name " needs a value")))
                        v)
              [k v rest] (cond
                           (nil? a) [:end]
                           (str/includes? a "=") (let [[k v] (str/split a #"=" 2)]
                                                   (if (#{"--mem" "--timeout"} k) [k v more] [a nil more]))
                           (#{"--mem" "--timeout"} a) [a (first more) (next more)]
                           :else [a nil more])]
          (case k
            :end (usage-error "no command given")
            ("--help" "-h") (assoc opts :mode :help)
            "--version" (assoc opts :mode :version)
            "--force" (recur rest (assoc opts :force true))
            "--mem" (let [m (parse-mem (opt-val k v))]
                      (when-not m (usage-error (str "--mem: expected a whole number of G, 1G..256G, got " v)))
                      (recur rest (assoc opts :mem m :mem-given true)))
            "--timeout" (let [ms (parse-duration (opt-val k v))]
                          (when-not ms (usage-error (str "--timeout: expected 30s, 5m, 1h or 0, got " v)))
                          (recur rest (assoc opts :timeout-ms ms)))
            "--" (if (seq rest) (assoc opts :cmd (vec rest)) (usage-error "no command after --"))
            (if (str/starts-with? k "-")
              (usage-error (str "unknown option " k " (options go before the command; use -- before a "
                                "command that starts with -)"))
              (assoc opts :cmd (vec args)))))))))

(defn usage []
  (str/join
   "\n"
   ["Usage: heavy [options] [--] <command> [args...]"
    "       heavy status"
    "       heavy --help | --version"
    ""
    "Runs <command> in a capped, low-priority systemd scope (nice 19, ionice idle), one heavy job at a time per"
    "user on the machine, and only when memory, disk and swap are not under load."
    ""
    "Options (before the command):"
    (str "  --mem <n>G        MemoryHigh nG, MemoryMax ceil(n*4/3)G. Default " default-high-g "G (3G/4G)")
    "  --timeout <dur>   longest wait for the lock: 30s, 5m, 1h, 0 = fail at once. Default 5m"
    "  --force           skip the memory/disk/swap checks (not the lock); logged"
    "  --                end of options (for a command named like an option or 'status')"
    ""
    "Checks after getting the lock: memory pressure some avg10 <= 1.00, MemAvailable >= MemoryMax + 4G,"
    "1 s samples: disk aqu-sz <= 1, r/w_await <= 10 ms, swap in+out <= 1 MB/s; refused only when 3 samples"
    "in a row fail (a burst passes)."
    "When the command ends, processes it left in the scope (e.g. daemons) are stopped."
    ""
    "Exit codes: the command's own; 64 usage, 69 refused (memory/disk/swap, or not Linux with systemd user"
    "instance, cgroup v2 and PSI), 70 internal error, 75 busy (lock timeout, leftover scope of a killed heavy)."
    ""
    "Files: $XDG_RUNTIME_DIR/heavy/ (lock, holder, waiters), ~/.local/state/heavy/heavy.log"]))

;; ---------------------------------------------------------------------------------------------------------------
;; Config: every path from outside, so tests can pass fixtures

(defn- uid-from-status [status]
  (some->> status (re-find #"(?m)^Uid:\s+(\d+)") second parse-long))

(defn default-config []
  (let [home (System/getProperty "user.home")
        uid (uid-from-status (read-file "/proc/self/status"))
        runtime (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" uid))
        state (or (System/getenv "XDG_STATE_HOME") (str home "/.local/state"))]
    {:os-name (System/getProperty "os.name")
     :home home
     :uid uid
     :cwd (System/getProperty "user.dir")
     :runtime-dir (str runtime "/heavy")
     :log-file (str state "/heavy/heavy.log")
     :meminfo "/proc/meminfo"
     :pressure "/proc/pressure/memory"
     :diskstats "/proc/diskstats"
     :vmstat "/proc/vmstat"
     :self-cgroup "/proc/self/cgroup"
     :sys-block "/sys/block"
     :cgroup-root "/sys/fs/cgroup"
     :sample-ms 1000
     :progress-ms 30000
     :systemd-run "systemd-run"
     :systemctl "systemctl"
     :bb (.orElse (.command (.info (java.lang.ProcessHandle/current))) "bb")
     :self-file self-file}))

(defn user-cgroup-dir [{:keys [cgroup-root uid]}]
  (str cgroup-root "/user.slice/user-" uid ".slice/user@" uid ".service"))

(defn app-slice-dir
  "Where heavy's scopes live (systemd-run --slice=app.slice). :app-slice overrides it in tests."
  [cfg]
  (or (:app-slice cfg) (str (user-cgroup-dir cfg) "/app.slice")))

(defn platform-problems
  "What this machine lacks for heavy (strings); empty on Linux with cgroup v2, PSI and a systemd user instance."
  [{:keys [os-name cgroup-root pressure uid systemd-run] :as cfg}]
  (if (not= "Linux" os-name)
    [(str "Linux (this is " os-name ")")]
    (cond-> []
      (not (fs/exists? (str cgroup-root "/cgroup.controllers")))
      (conj (str "cgroup v2 (no " cgroup-root "/cgroup.controllers)"))
      (or (nil? uid) (not (fs/directory? (user-cgroup-dir cfg))))
      (conj "a running systemd user instance (no user@<uid>.service cgroup)")
      (not (fs/which systemd-run))
      (conj (str systemd-run " on PATH"))
      (not (fs/exists? pressure))
      (conj (str "memory pressure info (no " pressure ", kernel without PSI?)")))))

(defn- platform-ok?
  "Prints what is missing and returns false if heavy can't work on this machine."
  [cfg]
  (let [probs (platform-problems cfg)]
    (or (empty? probs)
        (do (msg "needs Linux with systemd (user instance), cgroup v2 and PSI; missing: " (str/join "; " probs))
            false))))

;; ---------------------------------------------------------------------------------------------------------------
;; Processes

(defn proc-start
  "Start time (clock ticks since boot, field 22 of /proc/<pid>/stat) as a string; nil if no such process."
  [pid]
  (when-let [s (read-file (str "/proc/" pid "/stat"))]
    (nth (str/split (subs s (+ 2 (str/last-index-of s ")"))) #" ") 19 nil)))

(defn alive? [{:keys [pid start]}]
  (and pid start (= start (proc-start pid))))

(defn proc-desc
  "\"4711 java -Xmx512m ...\" (args cut to 100 chars)."
  [pid]
  (let [args (some-> (read-file (str "/proc/" pid "/cmdline")) (str/replace "\u0000" " ") str/trim)
        comm (some-> (read-file (str "/proc/" pid "/comm")) str/trim)
        text (if (str/blank? args) (or comm "?") args)]
    (str pid " " (if (> (count text) 100) (str (subs text 0 100) "...") text))))

(defn- cgroup-pids [dir]
  (some->> (read-file (str dir "/cgroup.procs")) str/split-lines (remove str/blank?) (map parse-long)))

(defn- cgroup-long [dir file]
  (some-> (read-file (str dir "/" file)) str/trim (#(when (re-matches #"\d+" %) (parse-long %)))))

(defn memory-events [dir]
  (into {} (for [line (some-> (read-file (str dir "/memory.events")) str/split-lines)
                 :let [[k v] (str/split line #"\s+")]
                 :when v]
             [(keyword k) (parse-long v)])))

;; ---------------------------------------------------------------------------------------------------------------
;; Log (logfmt, one line per event)

(defn logfmt-value [v]
  (let [s (str v)]
    (if (re-matches #"[^\s\"=\\]+" s)
      s
      (str "\"" (-> s (str/replace "\\" "\\\\") (str/replace "\"" "\\\"") (str/replace "\n" "\\n")) "\""))))

(defn log-line [ts event kvs]
  (str/join " " (concat [ts (str "event=" event)]
                        (for [[k v] kvs :when (some? v)] (str (name k) "=" (logfmt-value v))))))

(defn log! [{:keys [log-file]} event & kvs]
  (try
    (let [f (fs/file log-file)]
      (fs/create-dirs (fs/parent f))
      (when (and (fs/exists? f) (> (fs/size f) log-max-bytes))
        (fs/move f (str log-file ".1") {:replace-existing true}))
      (spit f (str (log-line (.format (OffsetDateTime/now) (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssXXX"))
                             event
                             (partition 2 kvs))
                   "\n")
            :append true))
    (catch Exception e (msg "could not write log " log-file ": " (ex-message e)))))

;; ---------------------------------------------------------------------------------------------------------------
;; Checks

(defn parse-pressure
  "some avg10 from /proc/pressure/memory."
  [text]
  (some->> text (re-find #"(?m)^some avg10=([\d.]+)") second parse-double))

(defn parse-meminfo
  "MemAvailable in bytes."
  [text]
  (some->> text (re-find #"(?m)^MemAvailable:\s+(\d+) kB") second parse-long (* 1024)))

(defn parse-diskstats
  "{name {:reads :rticks :writes :wticks :weighted}} for the given disk names."
  [text disks]
  (into {} (for [line (some-> text str/split-lines)
                 :let [f (str/split (str/trim line) #"\s+")]
                 :when (and (>= (count f) 14) (contains? disks (nth f 2)))]
             [(nth f 2) {:reads (parse-long (nth f 3)) :rticks (parse-long (nth f 6))
                         :writes (parse-long (nth f 7)) :wticks (parse-long (nth f 10))
                         :weighted (parse-long (nth f 13))}])))

(defn parse-vmstat
  "pswpin + pswpout (pages)."
  [text]
  (reduce + (for [k ["pswpin" "pswpout"]]
              (or (some->> text (re-find (re-pattern (str "(?m)^" k " (\\d+)"))) second parse-long) 0))))

(defn physical-disks
  "Names under /sys/block that have a device link (no loop, ram, zram, dm)."
  [sys-block]
  (set (for [d (fs/list-dir sys-block) :when (fs/exists? (fs/path d "device"))] (str (fs/file-name d)))))

(defn memory-reading [cfg]
  {:pressure (parse-pressure (read-file (:pressure cfg)))
   :available (parse-meminfo (read-file (:meminfo cfg)))})

(defn memory-problems
  "Problems (strings) for a job with MemoryMax `max-g`."
  [{:keys [pressure available]} max-g]
  (let [need (* (+ max-g reserve-g) gib)]
    (cond-> []
      (nil? available) (conj "MemAvailable not readable")
      (and available (< available need))
      (conj (format "MemAvailable %s, need >= %dG (MemoryMax %dG + %dG reserve)"
                    (fmt-gib available) (+ max-g reserve-g) max-g reserve-g))
      (nil? pressure) (conj "memory pressure not readable")
      (and pressure (> pressure max-pressure))
      (conj (format "memory pressure some avg10 %.2f, max %.2f" pressure max-pressure)))))

(defn unescape-unit
  "systemd unit name escapes back to characters: app-gnome-jetbrains\\x2didea-1.scope -> app-gnome-jetbrains-idea-1.scope"
  [s]
  (str/replace s #"\\x([0-9a-fA-F]{2})" (fn [[_ hex]] (str (char (Integer/parseInt hex 16))))))

(defn parse-io-stat
  "rbytes + wbytes over all devices of a cgroup's io.stat."
  [text]
  (reduce + (for [[_ n] (re-seq #"\b[rw]bytes=(\d+)" (or text ""))] (parse-long n))))

(defn- leaf-cgroups
  "Cgroup dirs below `dir` without child cgroups."
  [dir]
  (let [subs (filter fs/directory? (fs/list-dir dir))]
    (if (empty? subs) [dir] (mapcat leaf-cgroups subs))))

(defn- cgroup-io [cfg]
  (into {} (for [d (try (leaf-cgroups (:cgroup-root cfg)) (catch Exception _ []))
                 :let [b (parse-io-stat (read-file (str d "/io.stat")))]
                 :when (pos? b)]
             [(str d) b])))

(defn top-io
  "The `n` cgroups with the most bytes read+written between readings a and b: [{:name :mb-s :comm}]."
  [a b n]
  (let [s (max 0.001 (/ (- (:t b) (:t a)) 1e9))]
    (->> (for [[dir b1] (:cg b)
               :let [delta (- b1 (get (:cg a) dir 0))]
               :when (pos? delta)]
           {:name (unescape-unit (str (fs/file-name dir))) :mb-s (/ delta 1e6 s)
            :comm (some-> (first (cgroup-pids dir)) (#(read-file (str "/proc/" % "/comm"))) str/trim)})
         (sort-by :mb-s >)
         (take n))))

(defn io-problems
  "Problems (strings) from two readings."
  [[a b]]
  (let [ms (max 1.0 (/ (- (:t b) (:t a)) 1e6))
        swap-mb-s (/ (* (- (:swap b) (:swap a)) 4096.0) 1e6 (/ ms 1000))]
    (cond-> (vec (for [[disk d1] (:disks b)
                       :let [d0 (get (:disks a) disk)]
                       :when d0
                       :let [delta #(- (% d1) (% d0))
                             aqu (/ (delta :weighted) ms)
                             reads (delta :reads) writes (delta :writes)
                             r-await (when (>= reads min-ops-for-await) (/ (double (delta :rticks)) reads))
                             w-await (when (>= writes min-ops-for-await) (/ (double (delta :wticks)) writes))
                             probs (cond-> []
                                     (> aqu max-aqu-sz) (conj (format "aqu-sz %.2f (max %.0f)" aqu max-aqu-sz))
                                     (and r-await (> r-await max-await-ms))
                                     (conj (format "r_await %.1f ms (max %.0f)" r-await max-await-ms))
                                     (and w-await (> w-await max-await-ms))
                                     (conj (format "w_await %.1f ms (max %.0f)" w-await max-await-ms)))]
                       :when (seq probs)]
                   (str "disk " disk ": " (str/join ", " probs))))
      (> swap-mb-s max-swap-mb-s)
      (conj (format "swap traffic %.1f MB/s (max %.0f)" swap-mb-s max-swap-mb-s)))))

(def io-windows
  "Disk/swap load must show in this many consecutive sample windows to refuse (sustained, not a burst)."
  3)

(defn io-check
  "Sample windows of :sample-ms. {:problems [] } when one window is fine (an idle machine costs one window);
  otherwise the last window's problems and the top disk users over all windows."
  [cfg]
  (let [disks (physical-disks (:sys-block cfg))
        read-all (fn [] {:t (System/nanoTime)
                         :disks (parse-diskstats (read-file (:diskstats cfg)) disks)
                         :swap (parse-vmstat (read-file (:vmstat cfg)))
                         :cg (cgroup-io cfg)})
        start (read-all)]
    (loop [prev start n 1]
      (Thread/sleep (long (:sample-ms cfg)))
      (let [cur (read-all)
            probs (io-problems [prev cur])]
        (cond (empty? probs) {:problems []}
              (< n io-windows) (recur cur (inc n))
              :else {:problems (mapv #(str % " in " io-windows " samples of " (fmt-duration (:sample-ms cfg)))
                                     probs)
                     :top (top-io start cur 5)})))))

(defn- cgroup-leaves
  "Non-slice cgroup dirs below `dir`, descending into .slice dirs."
  [dir]
  (mapcat (fn [d] (if (str/ends-with? (str (fs/file-name d)) ".slice") (cgroup-leaves d) [d]))
          (filter fs/directory? (fs/list-dir dir))))

(defn top-cgroups
  "The `n` biggest cgroups under the user's systemd instance: [{:name :bytes :comm}]."
  [cfg n]
  (->> (try (cgroup-leaves (user-cgroup-dir cfg)) (catch Exception _ []))
       (keep (fn [d] (when-let [b (cgroup-long d "memory.current")]
                       {:name (unescape-unit (str (fs/file-name d))) :bytes b
                        :comm (some-> (first (cgroup-pids d)) (#(read-file (str "/proc/" % "/comm"))) str/trim)})))
       (sort-by :bytes >)
       (take n)))

;; ---------------------------------------------------------------------------------------------------------------
;; Nesting and orphans

(defn own-cgroup-path
  "Cgroup v2 path of this process, e.g. /user.slice/.../heavy-4711.scope."
  [cfg]
  (some->> (read-file (:self-cgroup cfg)) (re-find #"(?m)^0::(.*)$") second))

(defn heavy-scope-of
  "The heavy-<pid>.scope name if `cgroup-path` is inside one."
  [cgroup-path]
  (some->> cgroup-path (re-seq #"heavy-\d+\.scope") last))

(defn heavy-scopes
  "Active heavy-*.scope cgroup dirs under app.slice."
  [cfg]
  (let [dir (app-slice-dir cfg)]
    (if (fs/directory? dir)
      (vec (sort (map str (fs/glob dir "heavy-*.scope"))))
      [])))

;; ---------------------------------------------------------------------------------------------------------------
;; Lock and state files

(defn- lock-channel ^FileChannel [cfg]
  (fs/create-dirs (:runtime-dir cfg))
  (fs/set-posix-file-permissions (:runtime-dir cfg) "rwx------")
  (FileChannel/open (fs/path (:runtime-dir cfg) "lock")
                    ^"[Ljava.nio.file.OpenOption;"
                    (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE])))

(defn- holder-file [cfg] (str (:runtime-dir cfg) "/holder.edn"))
(defn- waiters-dir [cfg] (str (:runtime-dir cfg) "/waiters"))

(defn- read-edn-file [f]
  (try (edn/read-string (slurp (str f))) (catch Exception _ nil)))

(defn read-holder
  "Holder info if its process is alive."
  [cfg]
  (let [h (read-edn-file (holder-file cfg))]
    (when (alive? h) h)))

(defn read-waiters
  "Live waiters, oldest first; removes files of dead ones."
  [cfg]
  (let [dir (waiters-dir cfg)]
    (if (fs/directory? dir)
      (->> (fs/list-dir dir)
           (keep (fn [f] (let [w (read-edn-file f)]
                           (if (alive? w) w (do (fs/delete-if-exists f) nil)))))
           (sort-by :since))
      [])))

(defn- job-info [cfg opts]
  (let [pid (own-pid)
        {:keys [high max]} (:mem opts)]
    {:pid pid :start (proc-start pid) :cmd (:cmd opts) :cwd (:cwd cfg) :since (now-ms)
     :mem (str high "G/" max "G")}))

(defn who
  "pid 4711 \"./mvnw test\" in ~/work/x since 13:33:41 (6m10s)"
  [cfg {:keys [pid cmd cwd since]}]
  (str "pid " pid " \"" (cmd-str cmd) "\" in " (tilde cwd (:home cfg))
       " since " (fmt-clock since) " (" (fmt-duration (- (now-ms) since)) ")"))

(defn acquire-lock!
  "Lock `ch`, waiting up to timeout-ms. Calls (on-busy) once when it has to wait and (on-progress waited-ms)
  every :progress-ms. Returns {:lock l :waited ms} or {:timeout true :waited ms}."
  [cfg ^FileChannel ch timeout-ms on-busy on-progress]
  (if-let [l (.tryLock ch)]
    {:lock l :waited 0}
    (if (zero? timeout-ms)
      {:timeout true :waited 0}
      (let [t0 (now-ms)
            f (future (.lock ch))]
        (on-busy)
        (loop []
          (let [left (- (+ t0 timeout-ms) (now-ms))]
            (if (<= left 0)
              (do (.close ch) {:timeout true :waited (- (now-ms) t0)})
              (let [r (deref f (min left (:progress-ms cfg)) ::pending)]
                (if (= r ::pending)
                  (do (when (< (+ (- (now-ms) t0) 500) timeout-ms) (on-progress (- (now-ms) t0)))
                      (recur))
                  {:lock r :waited (- (now-ms) t0)})))))))))

;; ---------------------------------------------------------------------------------------------------------------
;; Signals

(defn- on-signal! [sig f]
  (Signal/handle (Signal. ^String sig) (reify SignalHandler (handle [_ _] (f)))))

(defn- ignore-sigint!
  "Ctrl+C reaches the command through the terminal's process group; heavy waits for it to end."
  []
  (on-signal! "INT" (fn [])))

;; ---------------------------------------------------------------------------------------------------------------
;; Inner: runs inside the scope, reports what only the scope's cgroup knows

(defn run-inner [cfg {:keys [result-file cmd]}]
  (ignore-sigint!)
  (let [exit (try (:exit @(apply p/process {:inherit true} cmd))
                  (catch java.io.IOException e
                    (msg "cannot run " (sh-quote (first cmd)) ": " (ex-message e))
                    127))
        dir (some->> (own-cgroup-path cfg) (str (:cgroup-root cfg)))
        me (own-pid)
        result {:exit exit
                :peak (some-> dir (cgroup-long "memory.peak"))
                :high (some-> dir (cgroup-long "memory.high"))
                :max (some-> dir (cgroup-long "memory.max"))
                :events (some-> dir memory-events)
                :leftovers (vec (for [pid (some-> dir cgroup-pids) :when (not= pid me)] (proc-desc pid)))}]
    (spit result-file (pr-str result))
    exit))

;; ---------------------------------------------------------------------------------------------------------------
;; Outer

(defn- refuse
  "Refusal for memory (`io-top` nil) or disk/swap load (`io-top` = top disk users)."
  [cfg opts reading problems io-top]
  (msg "refused, " (str/join "; " problems) ".")
  (let [comm-str #(if % (str " (" % ")") "")]
    (if io-top
      (when (seq io-top)
        (msg "biggest disk users during the samples:")
        (binding [*out* *err*]
          (doseq [{:keys [name mb-s comm]} io-top]
            (println (format "  %7.1f MB/s  %s%s" mb-s name (comm-str comm))))))
      (let [top (top-cgroups cfg 5)]
        (when (seq top)
          (msg "biggest memory users:")
          (binding [*out* *err*]
            (doseq [{:keys [name bytes comm]} top]
              (println (format "  %7s  %s%s" (fmt-gib bytes) name (comm-str comm)))))))))
  (msg (if io-top "wait for the disk/swap load to settle" "free memory")
       ", or override with: heavy --force " (cmd-str (:cmd opts)))
  (log! cfg "refuse" :pid (own-pid) :reason (str/join "; " problems)
        :available (some-> (:available reading) fmt-gib) :pressure (:pressure reading)
        :mem (str (get-in opts [:mem :high]) "G/" (get-in opts [:mem :max]) "G")
        :cwd (tilde (:cwd cfg) (:home cfg)) :cmd (cmd-str (:cmd opts)))
  exit-refused)

(defn- refuse-orphans [cfg opts scopes]
  (doseq [dir scopes
          :let [unit (str (fs/file-name dir))]]
    (msg "refused: " unit " from an earlier heavy run is still active (its heavy process is gone), "
         (some-> (cgroup-long dir "memory.current") fmt-gib) " in use:")
    (binding [*out* *err*]
      (doseq [pid (cgroup-pids dir)] (println (str "  " (proc-desc pid))))))
  (msg "stop it with: " (str/join "; " (for [d scopes] (str "systemctl --user stop " (fs/file-name d)))))
  (log! cfg "orphan" :pid (own-pid) :scopes (str/join "," (map fs/file-name scopes))
        :cwd (tilde (:cwd cfg) (:home cfg)) :cmd (cmd-str (:cmd opts)))
  exit-busy)

(defn- stop-scope! [cfg unit]
  (try (p/shell {:out :string :err :string :continue true} (:systemctl cfg) "--user" "stop" unit)
       (catch Exception _ nil)))

(defn- end-line [{:keys [exit peak max events]} elapsed opts]
  (let [hits (:high events 0)
        ooms (:oom_kill events 0)]
    (str "exit " exit " after " (fmt-duration elapsed)
         (when (and peak max) (str ", peak " (fmt-gib peak) " of " (fmt-gib max)))
         (when (pos? hits) (str ", MemoryHigh hit " hits "x"))
         (when (pos? ooms) (str ", " ooms " process(es) killed at MemoryMax"))
         (when (or (pos? hits) (pos? ooms))
           (str " (try --mem " (inc (get-in opts [:mem :high])) "G)")))))

(defn run-scoped
  "Lock held, checks passed: run the command in its scope, then clean up. Returns the exit code."
  [cfg opts state]
  (let [{:keys [high max]} (:mem opts)
        pid (own-pid)
        unit (str "heavy-" pid ".scope")
        result-file (str (:runtime-dir cfg) "/result-" pid ".edn")
        argv (into [(:systemd-run cfg) "--user" "--scope" "--quiet" "--slice=app.slice"
                      (str "--unit=" unit) (str "--description=heavy: " (cmd-str (:cmd opts)))
                      "-p" (str "MemoryHigh=" high "G") "-p" (str "MemoryMax=" max "G")
                      "nice" "-n" "19" "ionice" "-c3"
                      (:bb cfg) (str (:self-file cfg)) "--inner" result-file "--"]
                     (:cmd opts))
        t0 (now-ms)
        _ (swap! state assoc :unit unit :t0 t0)
        _ (log! cfg "start" :pid pid :scope unit :mem (str high "G/" max "G") :force (when (:force opts) true)
                :cwd (tilde (:cwd cfg) (:home cfg)) :cmd (cmd-str (:cmd opts)))
        exit (:exit @(apply p/process {:inherit true :extra-env {"HEAVY_SCOPE" unit}} argv))
        elapsed (- (now-ms) t0)
        result (read-edn-file result-file)
        leftovers (:leftovers result)]
    (fs/delete-if-exists result-file)
    (when (seq leftovers)
      (msg "stopping " (count leftovers) " process(es) the command left in " unit ":")
      (binding [*out* *err*] (doseq [l leftovers] (println (str "  " l)))))
    (when (or (seq leftovers) (fs/exists? (str (app-slice-dir cfg) "/" unit)))
      (stop-scope! cfg unit))
    (if result
      (do (msg (end-line result elapsed opts))
          (log! cfg "end" :pid pid :scope unit :exit (:exit result) :duration (fmt-duration elapsed)
                :peak (some-> (:peak result) fmt-gib) :high-hits (get-in result [:events :high])
                :oom-kills (get-in result [:events :oom_kill])
                :leftovers (when (seq leftovers) (str/join "; " leftovers))
                :cmd (cmd-str (:cmd opts)))
          (:exit result))
      (do (msg "the scope ended without a result (exit " exit " after " (fmt-duration elapsed)
               "); killed at MemoryMax or by a signal?")
          (log! cfg "end" :pid pid :scope unit :exit exit :duration (fmt-duration elapsed) :result "missing"
                :cmd (cmd-str (:cmd opts)))
          exit))))

(defn run-nested [cfg opts scope]
  (let [outer-high (some->> (own-cgroup-path cfg) (str (:cgroup-root cfg)) (#(cgroup-long % "memory.high")))]
    (msg "nested in " scope ", using its lock and caps")
    (when (and (:mem-given opts) outer-high (> (* (get-in opts [:mem :high]) gib) outer-high))
      (msg "--mem " (get-in opts [:mem :high]) "G is above the outer MemoryHigh " (fmt-gib outer-high)
           "; the outer caps apply"))
    (log! cfg "nested" :pid (own-pid) :scope scope :force (when (:force opts) true)
          :cwd (tilde (:cwd cfg) (:home cfg)) :cmd (cmd-str (:cmd opts)))
    (let [t0 (now-ms)
          exit (:exit @(apply p/process {:inherit true} (:cmd opts)))]
      (log! cfg "nested-end" :pid (own-pid) :scope scope :exit exit :duration (fmt-duration (- (now-ms) t0))
            :cmd (cmd-str (:cmd opts)))
      exit)))

(defn run-outer
  "Lock, checks, run. `signals?` installs the SIGINT/SIGTERM handlers (off in tests)."
  [cfg opts & {:keys [signals?]}]
  (if-let [scope (heavy-scope-of (own-cgroup-path cfg))]
    (run-nested cfg opts scope)
    (let [ch (lock-channel cfg)
          me (job-info cfg opts)
          waiter-file (str (waiters-dir cfg) "/" (:pid me) ".edn")
          state (atom {})]
      (when signals?
        (ignore-sigint!)
        (doseq [sig ["TERM" "HUP"]]
          (on-signal! sig (fn []
                            (let [{:keys [unit t0]} @state]
                              (fs/delete-if-exists waiter-file)
                              (when (= (:pid (read-edn-file (holder-file cfg))) (:pid me))
                                (fs/delete-if-exists (holder-file cfg)))
                              (if unit
                                (do (msg "got SIG" sig ", stopping " unit)
                                    (stop-scope! cfg unit)
                                    (log! cfg "end" :pid (:pid me) :scope unit :signal sig
                                          :duration (fmt-duration (- (now-ms) t0)) :cmd (cmd-str (:cmd opts))))
                                (log! cfg "abort" :pid (:pid me) :signal sig :cmd (cmd-str (:cmd opts))))
                              (System/exit 143))))))
      (let [holder-desc #(if-let [h (read-holder cfg)] (who cfg h) "an unknown process")
            {:keys [timeout waited]}
            (acquire-lock!
             cfg ch (:timeout-ms opts)
             (fn []
               (fs/create-dirs (waiters-dir cfg))
               (spit waiter-file (pr-str me))
               (msg "busy: " (holder-desc) "; waiting up to " (fmt-duration (:timeout-ms opts))
                    " (--timeout). The time until the job starts goes to waiting.")
               (log! cfg "wait" :pid (:pid me) :holder (some-> (read-holder cfg) :pid)
                     :cwd (tilde (:cwd cfg) (:home cfg)) :cmd (cmd-str (:cmd opts))))
             (fn [ms]
               (msg "still waiting (" (fmt-duration ms) ") for "
                    (if-let [h (read-holder cfg)] (str "pid " (:pid h) " \"" (cmd-str (:cmd h)) "\"")
                            "an unknown process"))))]
        (fs/delete-if-exists waiter-file)
        (cond
          timeout
          (do (.close ch)
              (msg (if (zero? (:timeout-ms opts))
                     "busy: "
                     (str "gave up after " (fmt-duration waited) " waiting for "))
                   (holder-desc)
                   "; retry later" (when (pos? (:timeout-ms opts)) " or raise --timeout"))
              (log! cfg "timeout" :pid (:pid me) :waited (fmt-duration waited)
                    :cwd (tilde (:cwd cfg) (:home cfg)) :cmd (cmd-str (:cmd opts)))
              exit-busy)

          :else
          (try
            (spit (holder-file cfg) (pr-str (assoc me :since (now-ms))))
            (when (pos? waited)
              (msg "got the lock after waiting " (fmt-duration waited) "; starting now")
              (log! cfg "lock" :pid (:pid me) :waited (fmt-duration waited)))
            (let [orphans (heavy-scopes cfg)
                  max-g (get-in opts [:mem :max])
                  reading (memory-reading cfg)]
              (cond
                (seq orphans) (refuse-orphans cfg opts orphans)

                (:force opts)
                (do (log! cfg "force" :pid (:pid me) :available (some-> (:available reading) fmt-gib)
                          :pressure (:pressure reading) :problems (str/join "; " (memory-problems reading max-g)))
                    (run-scoped cfg opts state))

                :else
                (let [mem-probs (memory-problems reading max-g)
                      io (when (empty? mem-probs) (io-check cfg))]
                  (cond
                    (seq mem-probs) (refuse cfg opts reading mem-probs nil)
                    (seq (:problems io)) (refuse cfg opts reading (:problems io) (or (:top io) []))
                    :else (run-scoped cfg opts state)))))
            (finally
              (when (= (:pid (read-edn-file (holder-file cfg))) (:pid me))
                (fs/delete-if-exists (holder-file cfg)))
              ;; Closing the channel releases the lock (bb has no FileLock class for .release).
              (.close ch))))))))

;; ---------------------------------------------------------------------------------------------------------------
;; Status

(defn status-text [cfg]
  (let [reading (memory-reading cfg)
        max-g (:max (parse-mem (str default-high-g "G")))
        probs (memory-problems reading max-g)
        holder (read-holder cfg)
        waiters (read-waiters cfg)
        orphans (remove #(= (str (fs/file-name %)) (str "heavy-" (:pid holder) ".scope")) (heavy-scopes cfg))
        log-tail (some->> (read-file (:log-file cfg)) str/split-lines (take-last 5))]
    (str/join
     "\n"
     (concat
      [(str "memory   MemAvailable " (some-> (:available reading) fmt-gib)
            ", pressure some avg10 " (some->> (:pressure reading) (format "%.2f"))
            (if (empty? probs) "   ok for default caps" (str "   not ok: " (str/join "; " probs))))
       (str "running  "
            (if holder
              (let [dir (str (app-slice-dir cfg) "/heavy-" (:pid holder) ".scope")
                    cur (cgroup-long dir "memory.current")]
                (str (who cfg holder) ", " (:mem holder)
                     (when cur (str ", " (fmt-gib cur) " in use"))))
              "none"))]
      (if (seq waiters)
        (map-indexed (fn [i w] (str (if (zero? i) "waiting  " "         ") (who cfg w))) waiters)
        ["waiting  none"])
      [(str "orphans  " (if (seq orphans)
                          (str/join ", " (map #(str (fs/file-name %) " (systemctl --user stop "
                                                    (fs/file-name %) ")") orphans))
                          "none"))]
      (when (seq log-tail) (cons (str "log      " (tilde (:log-file cfg) (:home cfg))) (map #(str "  " %) log-tail)))))))

;; ---------------------------------------------------------------------------------------------------------------
;; Entry

(defn run-cli
  "Returns the exit code."
  [cfg args & {:keys [signals?]}]
  (try
    (let [opts (parse-args args)]
      (case (:mode opts)
        :help (do (println (usage)) 0)
        :version (do (println "heavy" version) 0)
        :status (if (platform-ok? cfg) (do (println (status-text cfg)) 0) exit-refused)
        :inner (run-inner cfg opts)
        :run (if (platform-ok? cfg) (run-outer cfg opts :signals? signals?) exit-refused)))
    (catch clojure.lang.ExceptionInfo e
      (if (= exit-usage (:exit (ex-data e)))
        (do (msg (ex-message e)) (binding [*out* *err*] (println) (println (usage))) exit-usage)
        (do (msg "internal error: " (ex-message e)) exit-internal)))
    (catch Exception e
      (msg "internal error: " (ex-message e))
      exit-internal)))

(defn -main [& args]
  (System/exit (run-cli (default-config) args :signals? true)))

(when (= *file* (System/getProperty "babashka.file")) (apply -main *command-line-args*))
