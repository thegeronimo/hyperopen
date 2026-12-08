(ns hyperopen.schema.contracts.strategies-action-args
  (:require [cljs.spec.alpha :as s]
            [hyperopen.schema.contracts.common :as common]))

(s/def ::strategy-id (s/or :keyword keyword? :string ::common/non-empty-string))
(s/def ::sleeve-id ::common/non-empty-string)
(s/def ::parameter-key (s/or :keyword keyword? :string ::common/non-empty-string))
(s/def ::mode #{:paper :live "paper" "live"})
(s/def ::text (s/or :string string? :number number?))

(s/def ::strategy-id-args (s/tuple ::strategy-id))
(s/def ::sleeve-id-args (s/tuple ::sleeve-id))
(s/def ::add-sleeve-args (s/or :id (s/tuple ::strategy-id) :id-and-now (s/tuple ::strategy-id number?)))
(s/def ::sleeve-account-args (s/tuple ::sleeve-id string?))
(s/def ::sleeve-mode-args (s/tuple ::sleeve-id ::mode))
(s/def ::sleeve-text-args (s/tuple ::sleeve-id ::text))
(s/def ::sleeve-boolean-args (s/tuple ::sleeve-id boolean?))
(s/def ::sleeve-parameter-draft-args (s/tuple ::sleeve-id ::parameter-key ::text))
(s/def ::sleeve-parameter-args (s/tuple ::sleeve-id ::parameter-key))
(s/def ::dev-clock-args (s/tuple (s/nilable number?)))
(s/def ::persisted-args (s/tuple map?))
(s/def ::persisted-error-args (s/tuple any?))
(s/def ::step-id (s/or :keyword keyword? :string ::common/non-empty-string))
(s/def ::tick-args (s/or :none (s/and vector? empty?) :now (s/tuple (s/nilable number?))))
(s/def ::apply-read-args (s/tuple ::sleeve-id ::step-id map?))
(s/def ::read-failed-args (s/tuple ::sleeve-id ::step-id any?))
(s/def ::run-committed-args (s/tuple map?))
(s/def ::sleeve-message-args (s/tuple ::sleeve-id any?))
(s/def ::start-replay-args (s/or :sleeve (s/tuple ::sleeve-id) :sleeve-weeks (s/tuple ::sleeve-id number?)))
(s/def ::apply-replay-args (s/tuple ::sleeve-id map?))
(s/def ::runs-committed-args (s/tuple ::sleeve-id sequential?))
(s/def ::placement-kind #{:entry :trim :exit :flatten "entry" "trim" "exit" "flatten"})
(s/def ::placement-applied-args (s/tuple ::sleeve-id ::placement-kind map?))
(s/def ::sleeve-map-args (s/tuple ::sleeve-id map?))
(s/def ::fills-read-args (s/tuple ::sleeve-id sequential?))
(s/def ::portfolio-view-args (s/tuple (s/or :keyword keyword? :string ::common/non-empty-string)))
(s/def ::review-rule-args (s/tuple ::sleeve-id ::parameter-key ::text))

(def strategies-action-args-spec-by-id
  {:actions/load-strategies-route ::common/path-args
   :actions/strategies-select-strategy ::strategy-id-args
   :actions/strategies-select-sleeve (s/tuple (s/nilable ::sleeve-id))
   :actions/strategies-set-settings-open ::common/boolean-args
   :actions/strategies-add-sleeve ::add-sleeve-args
   :actions/strategies-remove-sleeve ::sleeve-id-args
   :actions/strategies-set-sleeve-account ::sleeve-account-args
   :actions/strategies-set-sleeve-mode ::sleeve-mode-args
   :actions/strategies-set-sleeve-allocated ::sleeve-text-args
   :actions/strategies-set-sleeve-armed ::sleeve-boolean-args
   :actions/strategies-set-sleeve-parameter-draft ::sleeve-parameter-draft-args
   :actions/strategies-commit-sleeve-parameter ::sleeve-parameter-args
   :actions/strategies-toggle-sleeve-parameter ::sleeve-parameter-args
   :actions/strategies-set-dev-clock ::dev-clock-args
   :actions/strategies-apply-persisted ::persisted-args
   :actions/strategies-apply-persisted-error ::persisted-error-args
   :actions/strategies-tick ::tick-args
   :actions/strategies-apply-read ::apply-read-args
   :actions/strategies-read-failed ::read-failed-args
   :actions/strategies-run-committed ::run-committed-args
   :actions/strategies-commit-failed ::sleeve-message-args
   :actions/strategies-start-replay ::start-replay-args
   :actions/strategies-apply-replay ::apply-replay-args
   :actions/strategies-runs-committed ::runs-committed-args
   :actions/strategies-replay-failed ::sleeve-message-args
   :actions/strategies-approve-entry ::sleeve-id-args
   :actions/strategies-placement-applied ::placement-applied-args
   :actions/strategies-exit-pass-applied ::sleeve-map-args
   :actions/strategies-fills-read ::fills-read-args
   :actions/strategies-execution-failed ::sleeve-message-args
   :actions/strategies-flatten ::sleeve-id-args
   :actions/strategies-flattened ::sleeve-map-args
   :actions/strategies-confirm-resume ::sleeve-id-args
   :actions/strategies-dismiss-attention ::sleeve-text-args
   :actions/strategies-set-inbox-open ::common/boolean-args
   :actions/strategies-ensure-loaded ::common/no-args
   :actions/strategies-set-portfolio-view ::portfolio-view-args
   :actions/strategies-select-report-group (s/tuple ::text)
   :actions/strategies-set-review-rule ::review-rule-args
   :actions/strategies-export-report ::common/no-args
   :actions/strategies-import-document ::common/no-args
   :actions/strategies-document-picked (s/tuple (s/nilable string?))
   :actions/strategies-open-editor ::strategy-id-args
   :actions/strategies-set-editor-text (s/tuple ::text)
   :actions/strategies-close-editor ::common/no-args
   :actions/strategies-save-editor ::common/no-args
   :actions/strategies-export-document ::strategy-id-args})
