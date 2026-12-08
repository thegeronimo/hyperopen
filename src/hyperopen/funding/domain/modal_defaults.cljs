(ns hyperopen.funding.domain.modal-defaults
  "The closed funding modal's default state, as plain data. The app's
  default state reads it at boot, before the lazy :funding_modal module
  (which holds the funding workflow) is loaded, so it requires nothing
  else from the funding domain.")

(def withdraw-default-asset-key
  :usdc)

(defn default-hyperunit-lifecycle-state
  []
  {:direction nil
   :asset-key nil
   :operation-id nil
   :state nil
   :status nil
   :source-tx-confirmations nil
   :destination-tx-confirmations nil
   :position-in-withdraw-queue nil
   :destination-tx-hash nil
   :state-next-at nil
   :last-updated-ms nil
   :error nil})

(defn default-hyperunit-fee-estimate-state
  []
  {:status :idle
   :by-chain {}
   :requested-at-ms nil
   :updated-at-ms nil
   :error nil})

(defn default-hyperunit-withdrawal-queue-state
  []
  {:status :idle
   :by-chain {}
   :requested-at-ms nil
   :updated-at-ms nil
   :error nil})

(defn default-funding-modal-state
  []
  {:open? false
   :mode nil
   :legacy-kind nil
   :anchor nil
   :opener-data-role nil
   :focus-return-data-role nil
   :focus-return-token 0
   :send-token nil
   :send-symbol nil
   :send-prefix-label nil
   :send-max-amount nil
   :send-max-display nil
   :send-max-input ""
   :deposit-step :asset-select
   :deposit-search-input ""
   :withdraw-step :asset-select
   :withdraw-search-input ""
   :deposit-selected-asset-key nil
   :deposit-generated-address nil
   :deposit-generated-signatures nil
   :deposit-generated-asset-key nil
   :amount-input ""
   :to-perp? true
   :transfer-dex ""
   :transfer-destination-address ""
   :transfer-from-subaccount ""
   :transfer-from nil
   :transfer-to nil
   :transfer-asset nil
   :transfer-evm nil
   :transfer-gas-topup nil
   :destination-input ""
   :withdraw-selected-asset-key withdraw-default-asset-key
   :withdraw-generated-address nil
   :hyperunit-lifecycle (default-hyperunit-lifecycle-state)
   :hyperunit-fee-estimate (default-hyperunit-fee-estimate-state)
   :hyperunit-withdrawal-queue (default-hyperunit-withdrawal-queue-state)
   :submitting? false
   :error nil})
