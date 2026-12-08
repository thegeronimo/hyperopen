(ns hyperopen.runtime.collaborators.strategies
  (:require [hyperopen.strategies.actions :as strategies-actions]))

(defn- add-sleeve
  [state strategy-id]
  (strategies-actions/add-sleeve state strategy-id (strategies-actions/now-ms state)))

(defn action-deps []
  {:load-strategies-route strategies-actions/load-strategies-route
   :strategies-select-strategy strategies-actions/select-strategy
   :strategies-select-sleeve strategies-actions/select-sleeve
   :strategies-set-settings-open strategies-actions/set-settings-open
   :strategies-add-sleeve add-sleeve
   :strategies-remove-sleeve strategies-actions/remove-sleeve
   :strategies-set-sleeve-account strategies-actions/set-sleeve-account
   :strategies-set-sleeve-mode strategies-actions/set-sleeve-mode
   :strategies-set-sleeve-allocated strategies-actions/set-sleeve-allocated
   :strategies-set-sleeve-armed strategies-actions/set-sleeve-armed
   :strategies-set-sleeve-parameter-draft strategies-actions/set-sleeve-parameter-draft
   :strategies-commit-sleeve-parameter strategies-actions/commit-sleeve-parameter
   :strategies-toggle-sleeve-parameter strategies-actions/toggle-sleeve-parameter
   :strategies-set-dev-clock strategies-actions/set-dev-clock
   :strategies-apply-persisted strategies-actions/apply-persisted
   :strategies-apply-persisted-error strategies-actions/apply-persisted-error})
