(ns hyperopen.views.trade-view.chart-shell-reconcile-test
  "The chart loading shell carries a Replicant key so the loaded chart replaces
   it instead of reusing and sliding its toolbar nodes (a layout shift). A keyed
   child beside a nil sibling is the shape that has frozen Replicant before, so
   these frames run through Replicant's DOM-free renderer."
  (:require [cljs.test :refer [deftest is]]
            [hyperopen.views.trade-view.layout-state :as layout-state]
            [hyperopen.views.trade-view.loading-shell :as loading-shell]
            [hyperopen.views.trade-view.shell :as shell]
            [replicant.core :as replicant-core]
            [replicant.mutation-log :as mlog]))

(defn- reconcile-frames
  [frames]
  (loop [[hiccup & more] frames
         element nil
         vdom nil
         step 0]
    (if (nil? hiccup)
      {:ok? true}
      (let [result (try
                     (binding [replicant-core/*dispatch* (fn [& _] nil)]
                       (mlog/render element hiccup vdom))
                     (catch :default e {::error e}))]
        (if-let [error (::error result)]
          {:ok? false :error error :step step}
          (recur more (:element (:el result)) (:vdom result) (inc step)))))))

(def ^:private chart-state
  {:router {:path "/trade"}
   :chart-options {:selected-timeframe :1d}})

(defn- loaded-chart
  [_state]
  [:div {:class ["w-full" "h-full"] :data-parity-id "chart-panel"}
   [:div {:class ["flex"]}
    [:div {:data-parity-id "chart-toolbar"}
     [:button "5m"] [:button "1h"] [:button "1d"] [:div {:class ["relative"]} "▼"]]
    [:div {:data-parity-id "chart-canvas"}]]])

(defn- chart-panel
  [desktop? content-fn doodles]
  (let [layout (layout-state/trade-layout desktop? :chart false)]
    (shell/render-trade-chart-panel desktop?
                                    {:layout layout}
                                    {:active-asset-panel-state {}
                                     :trade-chart-panel-state chart-state}
                                    {:render-active-asset-panel-state (fn [_] [:div "strip"])
                                     :trade-chart-panel-content-state content-fn
                                     :chart-doodles doodles})))

(deftest loading-shell-to-loaded-chart-reconciles-test
  (doseq [desktop? [true false]
          doodles [nil [:div {:data-role "doodles"}]]]
    (let [shell-frame (chart-panel desktop? loading-shell/trade-chart-loading-shell doodles)
          chart-frame (chart-panel desktop? loaded-chart doodles)]
      (is (:ok? (reconcile-frames [shell-frame shell-frame chart-frame chart-frame shell-frame chart-frame]))
          (str "desktop? " desktop? " doodles? " (some? doodles)))
      (is (:ok? (reconcile-frames [shell-frame
                                   (chart-panel desktop? loading-shell/trade-chart-loading-shell nil)
                                   chart-frame
                                   (chart-panel desktop? loaded-chart [:div {:data-role "doodles"}])]))))))
