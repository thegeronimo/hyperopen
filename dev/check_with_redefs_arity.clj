#!/usr/bin/env bb

(ns dev.check-with-redefs-arity
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def default-allowlist-path
  "dev/with_redefs_arity_allowlist.edn")

(def source-extensions
  [".cljs" ".cljc"])

(def parse-opts
  {:all true
   :read-cond :allow
   :features #{:cljs}
   :auto-resolve (fn [alias]
                   (if (= :current alias)
                     'with-redefs-arity.current
                     (symbol (name alias))))
   :readers (fn [_tag] identity)})

(defn default-config
  []
  {:src-dir "src"
   :test-dir "test"
   :allowlist-path default-allowlist-path})

(defn normalize-path
  [path]
  (str/replace path "\\" "/"))

(defn rel-path
  [root file]
  (normalize-path
   (.toString (.relativize (.toPath (io/file root))
                           (.toPath (io/file file))))))

(defn source-files-under
  [root rel-dir]
  (let [dir (io/file root rel-dir)]
    (if-not (.exists dir)
      []
      (->> (file-seq dir)
           (filter #(.isFile %))
           (map #(rel-path root %))
           (filter (fn [p] (some #(str/ends-with? p %) source-extensions)))
           sort
           vec))))

(defn read-forms
  [file]
  (edamame/parse-string-all (slurp file) parse-opts))

(defn list-form?
  [form]
  (seq? form))

(defn head-is?
  [form sym]
  (and (list-form? form) (= sym (first form))))

(defn ns-form-name
  [forms]
  (some (fn [form]
          (when (head-is? form 'ns)
            (second form)))
        forms))

(defn defn-arity-bodies
  "Number of arity bodies for a defn/defn- form, or nil when it is not one."
  [form]
  (when (and (list-form? form) (#{'defn 'defn-} (first form)))
    (let [tail (drop 2 form)
          tail (if (string? (first tail)) (rest tail) tail)
          tail (if (map? (first tail)) (rest tail) tail)
          tail (if (and (seq tail) (vector? (first tail)))
                 tail
                 tail)]
      (cond
        (vector? (first tail)) 1
        (and (seq tail) (every? list-form? (remove map? tail)))
        (count (filter list-form? tail))
        :else nil))))

(defn multi-arity-defns
  "Set of unqualified symbols defined with a multi-arity defn in forms."
  [forms]
  (->> forms
       (keep (fn [form]
               (when-let [n (defn-arity-bodies form)]
                 (when (> n 1)
                   (with-meta (second form) nil)))))
       set))

(defn require-specs
  [ns-form]
  (->> (drop 2 ns-form)
       (filter #(and (list-form? %) (= :require (first %))))
       (mapcat rest)
       (filter vector?)))

(defn- opt-value
  [spec k]
  (second (drop-while #(not= k %) spec)))

(defn ns-resolution
  "Returns {:aliases {alias-sym ns-sym} :refers {local-sym [ns-sym var-sym]}}."
  [ns-form]
  (reduce (fn [acc spec]
            (let [lib (first spec)
                  alias (opt-value spec :as)
                  refers (opt-value spec :refer)
                  renames (or (opt-value spec :rename) {})]
              (cond-> acc
                (symbol? alias) (assoc-in [:aliases alias] lib)
                (vector? refers)
                (update :refers into
                        (for [r refers :when (symbol? r)]
                          [(get renames r r) [lib r]])))))
          {:aliases {} :refers {}}
          (require-specs ns-form)))

(defn resolve-target
  "Resolve a with-redefs target symbol to [ns-sym var-sym], or nil."
  [{:keys [aliases refers]} sym]
  (when (symbol? sym)
    (if-let [prefix (namespace sym)]
      (let [prefix-sym (symbol prefix)]
        [(get aliases prefix-sym prefix-sym) (symbol (name sym))])
      (get refers sym))))

(defn binding-symbols
  "Every symbol that appears in a binding position of the form, deeply."
  [form]
  (let [syms (fn syms [x]
               (cond
                 (symbol? x) [x]
                 (or (vector? x) (seq? x) (set? x)) (mapcat syms x)
                 (map? x) (mapcat syms (mapcat identity x))
                 :else nil))]
    (->> (tree-seq coll? seq form)
         (mapcat (fn [x]
                   (cond
                     (and (seq? x) (#{'let 'loop 'binding 'for 'doseq 'when-let
                                      'if-let 'when-some 'if-some 'letfn} (first x))
                          (vector? (second x)))
                     (mapcat (fn [[b _]] (syms b)) (partition-all 2 (second x)))

                     (and (seq? x) (#{'fn 'fn* 'defn 'defn-} (first x)))
                     (let [tail (drop-while #(or (symbol? %) (string? %) (map? %)) (rest x))]
                       (if (vector? (first tail))
                         (syms (first tail))
                         (->> tail
                              (filter #(and (seq? %) (vector? (first %))))
                              (mapcat #(syms (first %))))))

                     :else nil)))
         set)))

(defn call-heads
  "Seq of [head-symbol row argc] for every list form with a symbol head."
  [form]
  (->> (tree-seq coll? seq form)
       (filter #(and (seq? %) (symbol? (first %))))
       (map (fn [x] [(first x) (or (:row (meta x)) (:row (meta (first x))) 1) (dec (count x))]))))

(defn direct-calls-in-file
  "Seq of {:var \"ns/name\" :path rel :line n} for direct calls in one src file."
  [rel forms]
  (let [ns-form (some #(when (head-is? % 'ns) %) forms)
        ns-name (when ns-form (second ns-form))
        resolution (when ns-form (ns-resolution ns-form))
        shadowed (binding-symbols forms)]
    (when resolution
      (for [form forms
            :let [defining (when (defn-arity-bodies form) (second form))]
            [head row argc] (call-heads form)
            :let [prefix (namespace head)
                  resolved (cond
                             prefix (resolve-target resolution head)
                             (contains? shadowed head) nil
                             (get (:refers resolution) head) (get (:refers resolution) head)
                             :else [ns-name head])]
            :when (and resolved
                       (not (and defining (= resolved [ns-name (with-meta defining nil)]))))]
        {:var (str (first resolved) "/" (second resolved))
         :path rel
         :line row
         :argc argc}))))

(defn build-src-index
  "Map of {:multi {ns-sym #{var-sym}} :calls {\"ns/var\" [{:path :line}]}}."
  [root src-dir]
  (let [files (for [rel (source-files-under root src-dir)
                    :let [forms (try (read-forms (io/file root rel))
                                     (catch Exception _ nil))]
                    :when forms]
                [rel forms])
        multi (reduce (fn [acc [_ forms]]
                        (let [ns-name (ns-form-name forms)
                              defs (when ns-name (multi-arity-defns forms))]
                          (if (seq defs)
                            (update acc ns-name (fnil into #{}) defs)
                            acc)))
                      {}
                      files)
        multi-vars (set (for [[n vs] multi v vs] (str n "/" v)))
        calls (->> files
                   (mapcat (fn [[rel forms]] (direct-calls-in-file rel forms)))
                   (filter #(contains? multi-vars (:var %)))
                   (group-by :var))]
    {:multi multi
     :calls calls}))

(defn arity-bodies-of-fn
  "Number of arity bodies when form is a fn/fn* literal, else nil."
  [form]
  (when (and (list-form? form) (#{'fn 'fn*} (first form)))
    (let [tail (rest form)
          tail (if (symbol? (first tail)) (rest tail) tail)]
      (cond
        (vector? (first tail)) 1
        (list-form? (first tail)) (count (filter list-form? tail))
        :else nil))))

(defn fn-param-vectors
  "Parameter vectors of a fn/fn* literal, else nil."
  [form]
  (when (and (list-form? form) (#{'fn 'fn*} (first form)))
    (let [tail (rest form)
          tail (if (symbol? (first tail)) (rest tail) tail)]
      (if (vector? (first tail))
        [(first tail)]
        (keep #(when (and (list-form? %) (vector? (first %))) (first %)) tail)))))

(defn covers-arity?
  [params argc]
  (let [fixed (take-while #(not= '& %) params)]
    (if (some #{'&} params)
      (>= argc (count fixed))
      (= argc (count fixed)))))

(defn uncovered-call
  "The first direct call the replacement cannot serve, or nil. A single-body
  fn literal serves none, because only multi-arity fns get the
  cljs$core$IFn$_invoke$arity$N properties those calls use."
  [form calls]
  (let [vectors (fn-param-vectors form)]
    (cond
      (empty? vectors) nil
      (= 1 (count vectors)) (first calls)
      :else (first (remove (fn [{:keys [argc]}] (some #(covers-arity? % argc) vectors)) calls)))))

(defn find-with-redefs
  [form]
  (cond
    (and (list-form? form) (#{'with-redefs 'cljs.core/with-redefs} (first form)))
    (cons form (mapcat find-with-redefs (rest form)))

    (or (seq? form) (vector? form) (set? form))
    (mapcat find-with-redefs form)

    (map? form)
    (mapcat find-with-redefs (mapcat identity form))

    :else nil))

(defn row-of
  [form fallback]
  (or (:row (meta form)) fallback))

(defn file-errors
  [root rel-file src-index]
  (let [forms (read-forms (io/file root rel-file))
        ns-form (some #(when (head-is? % 'ns) %) forms)
        resolution (when ns-form (ns-resolution ns-form))]
    (when resolution
      (for [wr (mapcat find-with-redefs forms)
            :let [bindings (second wr)]
            :when (vector? bindings)
            [target replacement] (partition 2 bindings)
            :let [resolved (resolve-target resolution target)]
            :let [var-name (when resolved (str (first resolved) "/" (second resolved)))
                  single? (= 1 (count (fn-param-vectors replacement)))
                  site (when (and resolved
                                  (contains? (get (:multi src-index) (first resolved) #{})
                                             (second resolved)))
                         (uncovered-call replacement (get (:calls src-index) var-name)))]
            :when site]
        {:code :single-arity-stub
         :path rel-file
         :line (row-of target (row-of wr 1))
         :var (str (first resolved) "/" (second resolved))
         :message (str "with-redefs replaces multi-arity "
                       (first resolved) "/" (second resolved)
                       (if single?
                         " with a single-arity fn"
                         (str " with a fn lacking arity " (:argc site)))
                       ", but src calls it directly with " (:argc site) " args at "
                       (:path site) ":" (:line site)
                       "; that call compiles to f.cljs$core$IFn$_invoke$arity$" (:argc site)
                       ", so the stub needs that arity")}))))

(defn read-allowlist
  [root allowlist-path]
  (let [f (io/file root allowlist-path)]
    (if (.exists f)
      (set (map (juxt :path :var) (edn/read-string (slurp f))))
      #{})))

(defn check-repo
  [root {:keys [src-dir test-dir allowlist-path]}]
  (let [src-index (build-src-index root src-dir)
        allowed (read-allowlist root allowlist-path)]
    (->> (source-files-under root test-dir)
         (mapcat (fn [rel]
                   (try
                     (file-errors root rel src-index)
                     (catch Exception ex
                       [{:code :parse-error
                         :path rel
                         :line 1
                         :message (str "could not parse: " (ex-message ex))}]))))
         (remove #(contains? allowed [(:path %) (:var %)]))
         vec)))

(defn print-errors!
  [errors]
  (doseq [{:keys [code path line message]} errors]
    (println (str "[" (name code) "] " path ":" line " - " message))))

(defn -main
  [& _args]
  (let [root (.getCanonicalPath (io/file "."))
        errors (check-repo root (default-config))]
    (if (empty? errors)
      (do
        (println "with-redefs arity check passed.")
        (System/exit 0))
      (do
        (print-errors! errors)
        (System/exit 1)))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
