(ns hyperopen.views.strategies-view
  "The Strategies route: home, a strategy's current run with its sleeve
  settings beside it, and a run's page."
  (:require [hyperopen.platform :as platform]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.editor-model :as editor-model]
            [hyperopen.strategies.application.run-detail-model :as run-detail-model]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.infrastructure.execution-gate :as execution-gate]
            [hyperopen.strategies.application.view-model :as vm]
            [hyperopen.views.strategies.current-run :as current-run]
            [hyperopen.views.strategies.home :as home]
            [hyperopen.views.strategies.run-detail :as run-detail]
            [hyperopen.views.strategies.sleeve-settings :as sleeve-settings]))

(defn- shell
  [& children]
  (into [:div {:class ["flex" "w-full" "flex-col" "bg-ho-bg" "text-ho-text"]
               :data-parity-id "strategies-root"}]
        children))

(defn- strategy-sleeve-id
  [state strategy-id]
  (let [selected (get-in state [:strategies :ui :selected-sleeve-id])
        candidates (sleeves/sleeves-for-strategy state strategy-id)]
    (if (some #(= selected (:id %)) candidates)
      selected
      (:id (first candidates)))))

(defn- sleeve-screen
  [state sleeve-id now-ms opts strategy-id]
  (let [gate-status (execution-gate/status)
        model (when sleeve-id (vm/current-run-model state sleeve-id now-ms ^boolean goog.DEBUG gate-status))
        settings? (get-in state [:strategies :ui :settings-open?])]
    [:div {:class ["mx-auto" "flex" "w-full" "max-w-[1400px]" "flex-col" "gap-4" "p-4" "lg:flex-row"]}
     (if model
       (current-run/current-run-view model opts)
       (current-run/no-sleeve-view strategy-id))
     (if (and settings? model)
       (sleeve-settings/settings-panel (vm/settings-model state sleeve-id gate-status))
       [:div {:class ["hidden"]}])]))

(defn strategies-view
  [state]
  (let [now-ms (platform/now-ms)
        {:keys [kind strategy-id run-id]} (actions/parse-strategies-route (get-in state [:router :path]))]
    (case kind
      :strategy (shell (sleeve-screen state (strategy-sleeve-id state strategy-id) now-ms {} strategy-id))
      :run (shell (run-detail/run-detail-view (run-detail-model/run-detail-model state run-id)))
      (shell (home/home-view (assoc (vm/home-model state now-ms)
                                    :editor (editor-model/editor-model state)))))))

(defn ^:export route-view
  [state]
  (strategies-view state))

(goog/exportSymbol "hyperopen.views.strategies_view.route_view" route-view)
