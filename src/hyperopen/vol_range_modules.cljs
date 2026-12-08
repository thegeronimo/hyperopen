(ns hyperopen.vol-range-modules
  "Loader for the lazy :vol_range shadow module (same pattern as
  hyperopen.margin-rec-modules). Vol Range runtime and views resolve from
  goog globals exported by `hyperopen.runtime.vol-range-module` and
  `hyperopen.views.vol-range-module` once shadow.loader fetched the module,
  keeping Vol Range out of the :main bundle. Every accessor here returns nil
  (or a placeholder) until the module is loaded."
  (:require [goog.object :as gobj]
            [shadow.loader :as loader]))

(def ^:private vol-range-module-name
  "vol_range")

(def ^:private runtime-export-path
  ["hyperopen" "runtime" "vol_range_module"])

(def ^:private view-export-path
  ["hyperopen" "views" "vol_range_module"])

(def ^:private exported-function-paths
  {:action-deps (conj runtime-export-path "action_deps")
   :effect-deps (conj runtime-export-path "effect_deps")
   :install-runtime! (conj runtime-export-path "install_runtime_BANG_")
   :user-stream-taps (conj runtime-export-path "user_stream_taps")
   :order-form-ui (conj view-export-path "order_form_ui")
   :ticket-model (conj view-export-path "ticket_model")
   :stable-chart-model (conj view-export-path "stable_chart_model")
   :current-scope-key (conj view-export-path "current_scope_key")
   :render-ticket (conj view-export-path "render_ticket")
   :render-review-dialog (conj view-export-path "render_review_dialog")
   :render-replace-dialog (conj view-export-path "render_replace_dialog")
   :render-dock-panel (conj view-export-path "render_dock_panel")})

(defonce ^:private resolved-exports* (atom nil))
(defonce ^:private inflight-load* (atom nil))

(defn default-state
  []
  {:loaded? false})

(defn module-loaded?
  "True once the store recorded the module load; view-state slices carry it so
  memoized panels repaint when the module arrives."
  [state]
  (true? (get-in state [:vol-range-module :loaded?])))

(defn mark-loaded
  [state]
  (assoc-in state [:vol-range-module :loaded?] true))

(defn reset-vol-range-module-state!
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

(defn- exports-ready?
  [resolved]
  (and (map? resolved)
       (= (count resolved) (count exported-function-paths))
       (every? fn? (vals resolved))))

(defn- resolve-exports
  []
  (reduce-kv (fn [resolved k path-segments]
               (assoc resolved k (resolve-exported-function path-segments)))
             {}
             exported-function-paths))

(defn resolved-exports
  "The module's exported functions, or nil while it is not loaded. Until
  then only one sentinel export is probed, since views ask on every render."
  []
  (or @resolved-exports*
      (when (fn? (resolve-exported-function (:install-runtime! exported-function-paths)))
        (let [resolved (resolve-exports)]
          (when (exports-ready? resolved)
            (reset! resolved-exports* resolved)
            resolved)))))

(defn ready?
  []
  (some? (resolved-exports)))

(defn export-fn
  "The exported function under `k`, or nil while the module is not loaded."
  [k]
  (get (resolved-exports) k))

(defn load-vol-range-module!
  "Promise of the resolved exports. Concurrent calls share one load; a failed
  load is forgotten so the next call retries."
  []
  (if-let [existing (resolved-exports)]
    (js/Promise.resolve existing)
    (if-let [existing-load @inflight-load*]
      existing-load
      (let [resolve-loaded!
            (fn []
              (let [resolved (resolve-exports)]
                (when-not (exports-ready? resolved)
                  (throw (js/Error.
                          "Loaded vol_range module without exported runtime.")))
                (reset! resolved-exports* resolved)
                (reset! inflight-load* nil)
                resolved))
            load-promise
            (-> (loader/load vol-range-module-name)
                (.then (fn [_] (resolve-loaded!)))
                (.catch (fn [error]
                          (reset! inflight-load* nil)
                          (throw error))))]
        (reset! inflight-load* load-promise)
        load-promise))))

(defn- call-export
  [k args]
  (when-let [f (export-fn k)]
    (apply f args)))

(defn ticket-model
  "The Vol Range ticket model, or nil while the module is not loaded."
  [state now-ms]
  (call-export :ticket-model [state now-ms]))

(defn stable-chart-model
  "The draft chart overlay model, or nil while the module is not loaded."
  [state now-ms]
  (call-export :stable-chart-model [state now-ms]))

(defn current-scope-key
  [state]
  (call-export :current-scope-key [state]))

(defn order-form-ui
  "Vol Range inputs the order form reads at the view boundary. While the
  module loads, a Scale ticket only learns that Vol Range is pending."
  [state vm now-ms]
  (if-let [f (export-fn :order-form-ui)]
    (f state vm now-ms)
    (when (= :scale (:type vm))
      {:vol-range-pending? true})))
