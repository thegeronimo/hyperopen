#!/usr/bin/env bb

(ns dev.check-namespace-boundaries
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [edamame.core :as edamame]))

(def default-exceptions-path
  "dev/namespace_boundary_exceptions.edn")

(def default-source-dirs
  ["src"])

(def owner-pattern
  #"^[a-z][a-z0-9-]*$")

(defn utc-today
  []
  (java.time.LocalDate/now (java.time.ZoneId/of "UTC")))

(defn default-config
  []
  {:exceptions-path default-exceptions-path
   :source-dirs default-source-dirs
   :today (utc-today)})

(defn normalize-path
  [path]
  (str/replace path "\\" "/"))

(defn err
  [code path message]
  {:code code :path path :message message})

(defn rel-path
  [root file]
  (normalize-path
   (.toString (.relativize (.toPath (io/file root))
                           (.toPath (io/file file))))))

(defn cljs-files-under
  [root rel-dir]
  (let [dir (io/file root rel-dir)]
    (if-not (.exists dir)
      []
      (->> (file-seq dir)
           (filter #(.isFile %))
           (map #(rel-path root %))
           (filter #(str/ends-with? % ".cljs"))
           sort
           vec))))

(defn scan-cljs-paths
  [root {:keys [source-dirs]}]
  (->> source-dirs
       (mapcat #(cljs-files-under root %))
       distinct
       sort
       vec))

(defn parse-date
  [s]
  (try
    (java.time.LocalDate/parse s)
    (catch Exception _ nil)))


(def parse-opts
  {:all true
   :read-cond :allow
   :features #{:cljs}
   :auto-resolve (fn [alias]
                   (if (= :current alias)
                     'boundary-check.current
                     (symbol (name alias))))
   :readers (fn [_tag] identity)})

(def require-clause-keys
  #{:require :require-macros :use})

(defn parse-forms
  [text]
  (edamame/parse-string-all text parse-opts))

(defn ns-form?
  [form]
  (and (seq? form)
       (= 'ns (first form))))

(defn libspec-names
  [spec]
  (cond
    (symbol? spec)
    [(str spec)]

    (string? spec)
    [spec]

    (vector? spec)
    (let [lib (first spec)]
      (if (or (symbol? lib) (string? lib))
        [(str lib)]
        []))

    (and (seq? spec) (symbol? (first spec)))
    (for [suffix (rest spec)
          :let [lib (if (sequential? suffix) (first suffix) suffix)]
          :when (symbol? lib)]
      (str (first spec) "." lib))

    :else
    []))

(defn ns-form-requires
  [ns-form]
  (->> (drop 2 ns-form)
       (filter #(and (seq? %)
                     (contains? require-clause-keys (first %))))
       (mapcat rest)
       (mapcat libspec-names)
       distinct
       vec))

(defn required-namespaces
  [text]
  (if-let [ns-form (first (filter ns-form? (parse-forms text)))]
    (ns-form-requires ns-form)
    []))

(defn collect-symbols
  [forms]
  (let [acc (volatile! (transient #{}))]
    (walk/postwalk (fn [x]
                     (when (symbol? x)
                       (vswap! acc conj! x))
                     x)
                   forms)
    (persistent! @acc)))

(defn namespace-info
  [path text]
  (let [forms (parse-forms text)
        ns-form (first (filter ns-form? forms))]
    {:path path
     :ns-name (some-> ns-form second str)
     :requires (if ns-form (ns-form-requires ns-form) [])
     :symbols (collect-symbols forms)}))

(defn read-namespace-infos
  [root config]
  (reduce (fn [acc path]
            (try
              (update acc :infos conj (namespace-info path (slurp (io/file root path))))
              (catch Exception ex
                (update acc :errors conj (err :unparseable-namespace
                                              path
                                              (str "could not parse namespace: " (.getMessage ex)))))))
          {:infos [] :errors []}
          (scan-cljs-paths root config)))

(defn read-exceptions
  [root rel-path]
  (let [file (io/file root rel-path)]
    (cond
      (not (.exists file))
      {:entries []
       :errors [(err :missing-boundary-exceptions-file
                     rel-path
                     "boundary exception registry is missing")]}

      :else
      (try
        {:entries (edn/read-string (slurp file))
         :errors []}
        (catch Exception ex
          {:entries []
           :errors [(err :invalid-boundary-exceptions-file
                         rel-path
                         (str "could not read EDN: " (.getMessage ex)))]})))))

(defn view-path?
  [rel-path]
  (str/starts-with? rel-path "src/hyperopen/views/"))

(defn domain-path?
  [rel-path]
  (str/includes? rel-path "/domain/"))

(defn view-import?
  [import-ns]
  (str/starts-with? import-ns "hyperopen.views."))

(defn violation-key
  [{:keys [path import-ns]}]
  [path import-ns])

(defn boundary-violations
  [infos]
  (->> infos
       (mapcat (fn [{:keys [path requires]}]
                 (for [import-ns requires
                       :when (and (not (view-path? path))
                                  (view-import? import-ns))]
                   {:path path
                    :import-ns import-ns})))
       distinct
       vec))

(defn validate-exception-entry
  [registry-path scan-paths today idx entry]
  (let [entry-label (str "entry " (inc idx))
        path (:path entry)
        import-ns (:import-ns entry)
        owner (:owner entry)
        reason (:reason entry)
        retire-by-raw (:retire-by entry)
        retire-by (when (string? retire-by-raw)
                    (parse-date retire-by-raw))
        target-path (if (string? path) path registry-path)
        errors (-> []
                   (cond->
                     (not (map? entry))
                     (conj (err :invalid-boundary-exception
                                registry-path
                                (str entry-label " must be a map")))

                     (and (map? entry) (not (and (string? path) (seq path))))
                     (conj (err :invalid-boundary-exception
                                registry-path
                                (str entry-label " is missing :path")))

                     (and (string? path) (not (contains? scan-paths path)))
                     (conj (err :invalid-boundary-exception
                                target-path
                                "boundary exception path must point at a scanned .cljs namespace"))

                     (and (map? entry) (not (and (string? import-ns)
                                                 (view-import? import-ns))))
                     (conj (err :invalid-boundary-exception
                                target-path
                                (str entry-label " must declare a hyperopen.views.* :import-ns")))

                     (and (map? entry) (not (and (string? owner)
                                                 (re-matches owner-pattern owner))))
                     (conj (err :invalid-boundary-exception
                                target-path
                                (str entry-label " has invalid :owner")))

                     (and (map? entry) (not (and (string? reason)
                                                 (not (str/blank? reason)))))
                     (conj (err :invalid-boundary-exception
                                target-path
                                (str entry-label " has blank :reason")))

                     (and (map? entry) (nil? retire-by))
                     (conj (err :invalid-boundary-exception
                                target-path
                                (str entry-label " has invalid :retire-by; expected YYYY-MM-DD")))

                     (and retire-by (.isBefore retire-by today))
                     (conj (err :expired-boundary-exception
                                target-path
                                (str "boundary exception expired on " retire-by-raw)))

                     (and (string? path) (domain-path? path))
                     (conj (err :boundary-exception-forbidden
                                target-path
                                "domain namespaces cannot use boundary exceptions for hyperopen.views.* imports"))))]
    {:entry (when (every? #(= :expired-boundary-exception (:code %)) errors) entry)
     :errors errors}))

(defn validate-exceptions
  [registry-path data config scan-paths]
  (if-not (vector? data)
    {:entries []
     :errors [(err :invalid-boundary-exceptions-file
                   registry-path
                   "boundary exception registry must contain a vector of maps")]}
    (let [validated (map-indexed #(validate-exception-entry registry-path
                                                            scan-paths
                                                            (:today config)
                                                            %1
                                                            %2)
                                 data)
          entries (keep :entry validated)
          duplicate-keys (->> entries
                              (group-by violation-key)
                              (keep (fn [[key rows]]
                                      (when (> (count rows) 1)
                                        key)))
                              set)]
      {:entries (->> entries
                     (remove #(contains? duplicate-keys (violation-key %)))
                     vec)
       :errors (into []
                     (concat
                      (mapcat :errors validated)
                      (map (fn [[path import-ns]]
                             (err :duplicate-boundary-exception
                                  path
                                  (str "multiple boundary exception entries target " import-ns)))
                           (sort duplicate-keys))))})))


(defn ns-or-child?
  [prefix ns-name]
  (and (string? ns-name)
       (or (= prefix ns-name)
           (str/starts-with? ns-name (str prefix ".")))))

(defn workbench-import?
  [import-ns]
  (ns-or-child? "hyperopen.workbench" import-ns))

(def core-entrypoint-ns
  "hyperopen.core")

(def core-entrypoint-requirers
  #{})

(def solver-dependencies
  #{"osqp"
    "quadprog"
    "hyperopen.portfolio.optimizer.infrastructure.osqp"
    "hyperopen.portfolio.optimizer.infrastructure.quadprog"
    "hyperopen.portfolio.optimizer.infrastructure.solver-adapter"})

(def solver-hosts
  #{"hyperopen.portfolio.optimizer.worker"
    "hyperopen.portfolio.optimizer.infrastructure.osqp"
    "hyperopen.portfolio.optimizer.infrastructure.quadprog"
    "hyperopen.portfolio.optimizer.infrastructure.solver-adapter"
    "hyperopen.portfolio.optimizer.infrastructure.fallback"
    "hyperopen.portfolio.optimizer.infrastructure.problem-adapter"})

(defn solver-host?
  [ns-name]
  (contains? solver-hosts ns-name))

(defn npm-package-root
  [import-ns]
  (if (str/starts-with? import-ns "@")
    (str/join "/" (take 2 (str/split import-ns #"/")))
    (first (str/split import-ns #"/"))))

(defn solver-dependency?
  [import-ns]
  (and (string? import-ns)
       (or (contains? solver-dependencies import-ns)
           (contains? solver-dependencies (npm-package-root import-ns)))))

(defn domain-forbidden-import?
  [import-ns]
  (boolean
   (or (some #{"infrastructure"} (str/split import-ns #"\."))
       (ns-or-child? "hyperopen.platform" import-ns)
       (= "hyperopen.websocket.client" import-ns)
       (ns-or-child? "hyperopen.api" import-ns)
       (ns-or-child? "hyperopen.app" import-ns))))

(def domain-forbidden-js-globals
  #{"fetch" "localStorage" "sessionStorage" "indexedDB"
    "setTimeout" "setInterval" "document" "window"})

(defn js-segments
  [sym]
  (when (= "js" (namespace sym))
    (str/split (name sym) #"\.")))

(def browser-storage-globals
  #{"localStorage" "sessionStorage" "indexedDB"})

(defn js-global-symbol?
  [globals sym]
  (boolean
   (or (some globals (js-segments sym))
       (and (nil? (namespace sym))
            (when-let [[_ property] (re-matches #"(?:\.-?|-)(.+)" (name sym))]
              (contains? globals property))))))

(defn domain-forbidden-js-global?
  [sym]
  (js-global-symbol? domain-forbidden-js-globals sym))

(def browser-storage-allowlist
  #{"hyperopen.wallet.agent-session"
    "hyperopen.views.trading-chart.utils.chart-options"})

(defn browser-storage-symbol?
  [sym]
  (js-global-symbol? browser-storage-globals sym))

(defn browser-storage-host?
  [ns-name]
  (or (ns-or-child? "hyperopen.platform" ns-name)
      (contains? browser-storage-allowlist ns-name)))

(defn namespace-rule-errors
  [{:keys [path ns-name requires symbols]}]
  (let [sorted-symbols (sort-by str symbols)]
    (concat
     (for [import-ns requires
           :when (workbench-import? import-ns)]
       (err :forbidden-workbench-import
            path
            (str "production namespace cannot require " import-ns
                 "; workbench code stays out of the src require path")))
     (for [import-ns requires
           :when (and (= core-entrypoint-ns import-ns)
                      (not (contains? core-entrypoint-requirers ns-name)))]
       (err :forbidden-core-import
            path
            "only entrypoint namespaces may require hyperopen.core; require hyperopen.core.compat for legacy aliases (ADR 0001)"))
     (for [import-ns requires
           :when (and (solver-dependency? import-ns)
                      (not (solver-host? ns-name)))]
       (err :forbidden-solver-import
            path
            (str "solver dependency " import-ns
                 " may be required only by hyperopen.portfolio.optimizer.worker or the optimizer solver infrastructure namespaces (ADR 0027)")))
     (when (domain-path? path)
       (concat
        (for [import-ns requires
              :when (domain-forbidden-import? import-ns)]
          (err :forbidden-domain-effect-import
               path
               (str "domain namespace cannot require " import-ns
                    "; domain decision logic stays pure")))
        (for [sym sorted-symbols
              :when (domain-forbidden-js-global? sym)]
          (err :forbidden-domain-js-global
               path
               (str "domain namespace cannot reference " sym
                    "; inject the side effect from infrastructure")))))
     (when-not (browser-storage-host? ns-name)
       (for [sym sorted-symbols
             :when (browser-storage-symbol? sym)]
         (err :forbidden-browser-storage
              path
              (str "browser storage access " sym
                   " belongs in hyperopen.platform* or an allowlisted storage boundary")))))))

(defn namespace-rules-errors
  [infos]
  (->> infos
       (mapcat namespace-rule-errors)
       distinct
       vec))

(defn check-repo
  ([root]
   (check-repo root (default-config)))
  ([root config]
   (let [scan-paths (set (scan-cljs-paths root config))
         {:keys [infos] parse-errors :errors} (read-namespace-infos root config)
         violations (boundary-violations infos)
         violation-set (set (map violation-key violations))
         {raw-entries :entries read-errors :errors} (read-exceptions root (:exceptions-path config))
         {validated-entries :entries validated-errors :errors} (validate-exceptions (:exceptions-path config)
                                                                                    raw-entries
                                                                                    config
                                                                                    scan-paths)
         exception-keys (set (map violation-key validated-entries))]
     (-> []
         (into parse-errors)
         (into read-errors)
         (into validated-errors)
         (into (for [{:keys [path import-ns]} violations
                     :when (domain-path? path)]
                 (err :forbidden-domain-view-import
                      path
                      (str "domain namespace cannot import " import-ns))))
         (into (for [{:keys [path import-ns] :as violation} violations
                     :when (and (not (domain-path? path))
                                (not (contains? exception-keys (violation-key violation))))]
                 (err :missing-boundary-exception
                      path
                      (str "non-view namespace imports " import-ns
                           "; add a boundary exception or move the helper out of views/"))))
         (into (for [{:keys [path import-ns]} validated-entries
                     :when (not (contains? violation-set [path import-ns]))]
                 (err :stale-boundary-exception
                      path
                      (str "remove stale boundary exception for " import-ns))))
         (into (namespace-rules-errors infos))))))

(def warning-codes
  #{:missing-boundary-exception
    :stale-boundary-exception
    :expired-boundary-exception
    :duplicate-boundary-exception
    :invalid-boundary-exception})

(defn warning?
  [{:keys [code]}]
  (contains? warning-codes code))

(defn passed?
  [findings]
  (every? warning? findings))

(defn counted
  [n singular plural]
  (str n " " (if (= 1 n) singular plural)))

(defn finding-line
  [level {:keys [code path message]}]
  (str level " [" (name code) "] " path " - " message))

(defn expired-lines
  [expired]
  (for [[_ rows] (sort-by key (group-by :message expired))]
    (finding-line "warning"
                  (assoc (first rows)
                         :path (counted (count rows) "entry" "entries")))))

(defn summary-line
  [errors warnings]
  (let [warning-count (counted (count warnings) "warning" "warnings")]
    (cond
      (seq errors)
      (str "Namespace boundary check failed: "
           (counted (count errors) "error" "errors") ", " warning-count ".")

      (seq warnings)
      (str "Namespace boundary check passed with " warning-count ".")

      :else
      "Namespace boundary check passed.")))

(defn report-lines
  [findings]
  (let [{warnings true errors false} (group-by warning? findings)
        {expired true others false} (group-by #(= :expired-boundary-exception (:code %)) warnings)]
    (concat (expired-lines expired)
            (map #(finding-line "warning" %) others)
            (map #(finding-line "error" %) errors)
            [(summary-line errors warnings)])))

(defn -main
  [& _args]
  (let [root (.getCanonicalPath (io/file "."))
        findings (check-repo root (default-config))]
    (run! println (report-lines findings))
    (System/exit (if (passed? findings) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
