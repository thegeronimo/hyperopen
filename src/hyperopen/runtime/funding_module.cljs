(ns hyperopen.runtime.funding-module
  "Lazy-module entry for the funding workflow (the :funding_modal shadow
  module, with `hyperopen.views.funding-modal-module`): the funding modal's
  action handlers, the workflow effect handlers and the Transfer capacity
  index. Loaded on demand through hyperopen.funding-modules; nothing in here
  may be required from :main."
  (:require [hyperopen.funding.actions :as funding-actions]
            [hyperopen.runtime.effect-adapters.funding-workflow :as funding-workflow]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]))

(defn ^:export action-deps
  []
  {:open-funding-send-modal funding-actions/open-funding-send-modal
   :open-funding-transfer-modal funding-actions/open-funding-transfer-modal
   :open-funding-withdraw-modal funding-actions/open-funding-withdraw-modal
   :open-funding-deposit-modal funding-actions/open-funding-deposit-modal
   :close-funding-modal funding-actions/close-funding-modal
   :handle-funding-modal-keydown funding-actions/handle-funding-modal-keydown
   :set-funding-modal-field funding-actions/set-funding-modal-field
   :search-funding-deposit-assets funding-actions/search-funding-deposit-assets
   :search-funding-withdraw-assets funding-actions/search-funding-withdraw-assets
   :select-funding-deposit-asset funding-actions/select-funding-deposit-asset
   :return-to-funding-deposit-asset-select funding-actions/return-to-funding-deposit-asset-select
   :return-to-funding-withdraw-asset-select funding-actions/return-to-funding-withdraw-asset-select
   :enter-funding-deposit-amount funding-actions/enter-funding-deposit-amount
   :set-funding-deposit-amount-to-minimum funding-actions/set-funding-deposit-amount-to-minimum
   :enter-funding-transfer-amount funding-actions/enter-funding-transfer-amount
   :select-funding-withdraw-asset funding-actions/select-funding-withdraw-asset
   :enter-funding-withdraw-destination funding-actions/enter-funding-withdraw-destination
   :enter-funding-withdraw-amount funding-actions/enter-funding-withdraw-amount
   :set-hyperunit-lifecycle funding-actions/set-hyperunit-lifecycle
   :clear-hyperunit-lifecycle funding-actions/clear-hyperunit-lifecycle
   :set-hyperunit-lifecycle-error funding-actions/set-hyperunit-lifecycle-error
   :set-funding-transfer-direction funding-actions/set-funding-transfer-direction
   :set-funding-amount-to-max funding-actions/set-funding-amount-to-max
   :submit-funding-send funding-actions/submit-funding-send
   :submit-funding-transfer funding-actions/submit-funding-transfer
   :submit-funding-withdraw funding-actions/submit-funding-withdraw
   :submit-funding-deposit funding-actions/submit-funding-deposit
   :set-funding-transfer-location funding-actions/set-funding-transfer-location
   :swap-funding-transfer-locations funding-actions/swap-funding-transfer-locations
   :select-funding-transfer-asset funding-actions/select-funding-transfer-asset
   :set-funding-transfer-amount-percent funding-actions/set-funding-transfer-amount-percent
   :submit-funding-transfer-gas-topup funding-actions/submit-funding-transfer-gas-topup
   :reset-funding-transfer-evm funding-actions/reset-funding-transfer-evm
   :retry-funding-transfer-capability funding-actions/retry-funding-transfer-capability
   :add-funding-transfer-token-to-wallet funding-actions/add-funding-transfer-token-to-wallet
   :set-funding-modal funding-actions/set-funding-modal-compat})

(defn- with-order-toast
  [submit-effect]
  (fn [_ store request]
    (submit-effect nil store request {:show-toast! order-adapters/show-order-feedback-toast!})))

(defn ^:export effect-deps
  []
  {:api-fetch-hyperunit-fee-estimate funding-workflow/api-fetch-hyperunit-fee-estimate-effect
   :api-fetch-hyperunit-withdrawal-queue funding-workflow/api-fetch-hyperunit-withdrawal-queue-effect
   :api-submit-funding-send (with-order-toast funding-workflow/api-submit-funding-send-effect)
   :api-submit-funding-transfer (with-order-toast funding-workflow/api-submit-funding-transfer-effect)
   :api-submit-funding-withdraw (with-order-toast funding-workflow/api-submit-funding-withdraw-effect)
   :api-submit-funding-deposit (with-order-toast funding-workflow/api-submit-funding-deposit-effect)
   :fetch-hyperevm-in-flight-receipt funding-workflow/fetch-hyperevm-in-flight-receipt-effect
   :wallet-watch-asset funding-workflow/wallet-watch-asset-effect})

(defn ^:export transfer-capacity-refresh-index
  [state now-ms]
  (funding-actions/transfer-capacity-refresh-index state now-ms))

(goog/exportSymbol "hyperopen.runtime.funding_module.action_deps" action-deps)
(goog/exportSymbol "hyperopen.runtime.funding_module.effect_deps" effect-deps)
(goog/exportSymbol "hyperopen.runtime.funding_module.transfer_capacity_refresh_index" transfer-capacity-refresh-index)
