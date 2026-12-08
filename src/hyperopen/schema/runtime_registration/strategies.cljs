(ns hyperopen.schema.runtime-registration.strategies
  "Registration rows for the Strategies section (HO-SPEC-015 v0.3): the
  `[:effects/strategies-io op params]` effect and the route, sleeve and
  settings actions. No action needs an effect-order policy: each emits at
  most one io effect after its projection writes.")

(def effect-binding-rows
  [[:effects/strategies-io :strategies-io]])

(def action-binding-rows
  [[:actions/load-strategies-route :load-strategies-route]
   [:actions/strategies-select-strategy :strategies-select-strategy]
   [:actions/strategies-select-sleeve :strategies-select-sleeve]
   [:actions/strategies-set-settings-open :strategies-set-settings-open]
   [:actions/strategies-add-sleeve :strategies-add-sleeve]
   [:actions/strategies-remove-sleeve :strategies-remove-sleeve]
   [:actions/strategies-set-sleeve-account :strategies-set-sleeve-account]
   [:actions/strategies-set-sleeve-mode :strategies-set-sleeve-mode]
   [:actions/strategies-set-sleeve-allocated :strategies-set-sleeve-allocated]
   [:actions/strategies-set-sleeve-armed :strategies-set-sleeve-armed]
   [:actions/strategies-set-sleeve-parameter-draft :strategies-set-sleeve-parameter-draft]
   [:actions/strategies-commit-sleeve-parameter :strategies-commit-sleeve-parameter]
   [:actions/strategies-toggle-sleeve-parameter :strategies-toggle-sleeve-parameter]
   [:actions/strategies-set-dev-clock :strategies-set-dev-clock]
   [:actions/strategies-apply-persisted :strategies-apply-persisted]
   [:actions/strategies-apply-persisted-error :strategies-apply-persisted-error]
   [:actions/strategies-tick :strategies-tick]
   [:actions/strategies-apply-read :strategies-apply-read]
   [:actions/strategies-read-failed :strategies-read-failed]
   [:actions/strategies-run-committed :strategies-run-committed]
   [:actions/strategies-commit-failed :strategies-commit-failed]
   [:actions/strategies-start-replay :strategies-start-replay]
   [:actions/strategies-apply-replay :strategies-apply-replay]
   [:actions/strategies-runs-committed :strategies-runs-committed]
   [:actions/strategies-replay-failed :strategies-replay-failed]
   [:actions/strategies-approve-entry :strategies-approve-entry]
   [:actions/strategies-placement-applied :strategies-placement-applied]
   [:actions/strategies-exit-pass-applied :strategies-exit-pass-applied]
   [:actions/strategies-fills-read :strategies-fills-read]
   [:actions/strategies-execution-failed :strategies-execution-failed]
   [:actions/strategies-flatten :strategies-flatten]
   [:actions/strategies-flattened :strategies-flattened]
   [:actions/strategies-confirm-resume :strategies-confirm-resume]
   [:actions/strategies-dismiss-attention :strategies-dismiss-attention]
   [:actions/strategies-set-inbox-open :strategies-set-inbox-open]
   [:actions/strategies-ensure-loaded :strategies-ensure-loaded]
   [:actions/strategies-set-portfolio-view :strategies-set-portfolio-view]
   [:actions/strategies-select-report-group :strategies-select-report-group]
   [:actions/strategies-set-review-rule :strategies-set-review-rule]
   [:actions/strategies-export-report :strategies-export-report]
   [:actions/strategies-import-document :strategies-import-document]
   [:actions/strategies-document-picked :strategies-document-picked]
   [:actions/strategies-open-editor :strategies-open-editor]
   [:actions/strategies-set-editor-text :strategies-set-editor-text]
   [:actions/strategies-close-editor :strategies-close-editor]
   [:actions/strategies-save-editor :strategies-save-editor]
   [:actions/strategies-export-document :strategies-export-document]])

(def effect-order-policy-required-action-ids #{})
