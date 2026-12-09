(ns hyperopen.runtime.collaborators.strategies
  (:require [hyperopen.strategies.actions :as strategies-actions]
            [hyperopen.strategies.document-actions :as document-actions]
            [hyperopen.strategies.evaluation-actions :as evaluation-actions]
            [hyperopen.strategies.live-run-actions :as live-run-actions]
            [hyperopen.strategies.run-actions :as run-actions]))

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
   :strategies-apply-persisted-error strategies-actions/apply-persisted-error
   :strategies-tick run-actions/tick
   :strategies-apply-read run-actions/apply-read
   :strategies-read-failed run-actions/read-failed
   :strategies-run-committed run-actions/run-committed
   :strategies-commit-failed run-actions/commit-failed
   :strategies-start-replay run-actions/start-replay
   :strategies-apply-replay run-actions/apply-replay
   :strategies-runs-committed run-actions/runs-committed
   :strategies-replay-failed run-actions/replay-failed
   :strategies-approve-entry live-run-actions/approve-entry
   :strategies-placement-applied live-run-actions/placement-applied
   :strategies-exit-pass-applied live-run-actions/exit-pass-applied
   :strategies-fills-read live-run-actions/fills-read
   :strategies-execution-failed live-run-actions/execution-failed
   :strategies-flatten live-run-actions/flatten-sleeve
   :strategies-flattened live-run-actions/flattened
   :strategies-confirm-resume run-actions/confirm-resume
   :strategies-dismiss-attention strategies-actions/dismiss-attention
   :strategies-set-inbox-open strategies-actions/set-inbox-open
   :strategies-ensure-loaded evaluation-actions/ensure-loaded
   :strategies-set-portfolio-view evaluation-actions/set-portfolio-view
   :strategies-select-report-group evaluation-actions/select-report-group
   :strategies-set-review-rule evaluation-actions/set-review-rule
   :strategies-export-report evaluation-actions/export-report
   :strategies-import-document document-actions/import-document
   :strategies-document-picked document-actions/document-picked
   :strategies-open-editor document-actions/open-editor
   :strategies-set-editor-text document-actions/set-editor-text
   :strategies-close-editor document-actions/close-editor
   :strategies-save-editor document-actions/save-editor
   :strategies-export-document document-actions/export-document})
