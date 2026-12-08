(ns hyperopen.funding-modules
  "Loader for the funding workflow in the lazy :funding_modal shadow module
  (with the funding modal views). Its action handlers, effect handlers and
  the Transfer capacity index resolve from goog globals exported by
  `hyperopen.runtime.funding-module` once shadow.loader fetched the module,
  keeping the funding workflow out of the :main bundle."
  (:require [goog.object :as gobj]
            [shadow.loader :as loader]))

(def ^:private funding-module-name
  "funding_modal")

(def ^:private runtime-export-path
  ["hyperopen" "runtime" "funding_module"])

(def ^:private exported-function-paths
  {:action-deps (conj runtime-export-path "action_deps")
   :effect-deps (conj runtime-export-path "effect_deps")
   :transfer-capacity-refresh-index (conj runtime-export-path "transfer_capacity_refresh_index")})

(defonce ^:private resolved-exports* (atom nil))
(defonce ^:private inflight-load* (atom nil))

(defn reset-funding-module-state!
  []
  (reset! resolved-exports* nil)
  (reset! inflight-load* nil))

(defn- resolve-exported-function
  [path-segments]
  (let [root (or (some-> js/goog .-global)
                 js/globalThis)]
    (reduce (fn [acc segment]
              (when acc
                (gobj/get acc segment)))
            root
            path-segments)))

(defn- resolve-exports
  []
  (reduce-kv (fn [resolved k path-segments]
               (assoc resolved k (resolve-exported-function path-segments)))
             {}
             exported-function-paths))

(defn- exports-ready?
  [resolved]
  (and (map? resolved)
       (= (count resolved) (count exported-function-paths))
       (every? fn? (vals resolved))))

(defn resolved-exports
  "The module's exports, or nil while it is not loaded."
  []
  (or @resolved-exports*
      (when (fn? (resolve-exported-function (:action-deps exported-function-paths)))
        (let [resolved (resolve-exports)]
          (when (exports-ready? resolved)
            (reset! resolved-exports* resolved))))))

(defn ready?
  []
  (some? (resolved-exports)))

(defn action-handler
  "The module's action handler under `handler-key`, or nil while the module
  is not loaded."
  [handler-key]
  (some-> (get (resolved-exports) :action-deps)
          (apply [])
          (get handler-key)))

(defn effect-handler
  "The module's effect handler under `handler-key`, or nil while the module
  is not loaded."
  [handler-key]
  (some-> (get (resolved-exports) :effect-deps)
          (apply [])
          (get handler-key)))

(defn export-fn
  [k]
  (get (resolved-exports) k))

(defn load-funding-module!
  "Promise of the resolved exports. Concurrent calls share one load; a failed
  load is forgotten so the next call retries."
  []
  (if-let [existing (resolved-exports)]
    (js/Promise.resolve existing)
    (if-let [existing-load @inflight-load*]
      existing-load
      (let [load-promise
            (-> (loader/load funding-module-name)
                (.then (fn [_]
                         (reset! inflight-load* nil)
                         (or (resolved-exports)
                             (throw (js/Error.
                                     "Loaded funding_modal module without exported funding runtime.")))))
                (.catch (fn [error]
                          (reset! inflight-load* nil)
                          (throw error))))]
        (reset! inflight-load* load-promise)
        load-promise))))
