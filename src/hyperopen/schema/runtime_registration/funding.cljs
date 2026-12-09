(ns hyperopen.schema.runtime-registration.funding)

(def effect-binding-rows
  [[:effects/restore-dialog-focus :restore-dialog-focus]
   [:effects/api-fetch-user-funding-history :api-fetch-user-funding-history]
   [:effects/export-funding-history-csv :export-funding-history-csv]
   [:effects/api-fetch-hyperunit-fee-estimate :api-fetch-hyperunit-fee-estimate]
   [:effects/api-fetch-hyperunit-withdrawal-queue :api-fetch-hyperunit-withdrawal-queue]
   [:effects/api-submit-funding-send :api-submit-funding-send]
   [:effects/api-submit-funding-transfer :api-submit-funding-transfer]
   [:effects/api-submit-funding-repay :api-submit-funding-repay]
   [:effects/api-submit-funding-withdraw :api-submit-funding-withdraw]
   [:effects/api-submit-funding-deposit :api-submit-funding-deposit]
   [:effects/wallet-watch-asset :wallet-watch-asset]
   [:effects/load-funding-module-then-dispatch :load-funding-module-then-dispatch]])

(def effect-order-policy-required-action-ids
  #{:actions/apply-funding-history-filters
    :actions/view-all-funding-history
    :actions/submit-funding-send
    :actions/submit-funding-transfer
    :actions/submit-funding-transfer-gas-topup
    :actions/submit-funding-repay
    :actions/submit-funding-withdraw
    :actions/submit-funding-deposit})

(def action-binding-rows
  [[:actions/set-funding-history-filters :set-funding-history-filters]
   [:actions/toggle-funding-history-filter-open :toggle-funding-history-filter-open]
   [:actions/toggle-funding-history-filter-coin :toggle-funding-history-filter-coin]
   [:actions/add-funding-history-filter-coin :add-funding-history-filter-coin]
   [:actions/handle-funding-history-coin-search-keydown :handle-funding-history-coin-search-keydown]
   [:actions/reset-funding-history-filter-draft :reset-funding-history-filter-draft]
   [:actions/apply-funding-history-filters :apply-funding-history-filters]
   [:actions/view-all-funding-history :view-all-funding-history]
   [:actions/export-funding-history-csv :export-funding-history-csv]
   [:actions/set-funding-history-page-size :set-funding-history-page-size]
   [:actions/set-funding-history-page :set-funding-history-page]
   [:actions/next-funding-history-page :next-funding-history-page]
   [:actions/prev-funding-history-page :prev-funding-history-page]
   [:actions/set-funding-history-page-input :set-funding-history-page-input]
   [:actions/apply-funding-history-page-input :apply-funding-history-page-input]
   [:actions/handle-funding-history-page-input-keydown :handle-funding-history-page-input-keydown]
   [:actions/sort-funding-history :sort-funding-history]
   [:actions/set-funding-modal :set-funding-modal]
   [:actions/open-funding-send-modal :open-funding-send-modal]
   [:actions/open-funding-transfer-modal :open-funding-transfer-modal]
   [:actions/open-funding-withdraw-modal :open-funding-withdraw-modal]
   [:actions/open-funding-deposit-modal :open-funding-deposit-modal]
   [:actions/close-funding-modal :close-funding-modal]
   [:actions/handle-funding-modal-keydown :handle-funding-modal-keydown]
   [:actions/set-funding-modal-field :set-funding-modal-field]
   [:actions/search-funding-deposit-assets :search-funding-deposit-assets]
   [:actions/search-funding-withdraw-assets :search-funding-withdraw-assets]
   [:actions/select-funding-deposit-asset :select-funding-deposit-asset]
   [:actions/return-to-funding-deposit-asset-select :return-to-funding-deposit-asset-select]
   [:actions/return-to-funding-withdraw-asset-select :return-to-funding-withdraw-asset-select]
   [:actions/enter-funding-deposit-amount :enter-funding-deposit-amount]
   [:actions/set-funding-deposit-amount-to-minimum :set-funding-deposit-amount-to-minimum]
   [:actions/enter-funding-transfer-amount :enter-funding-transfer-amount]
   [:actions/select-funding-withdraw-asset :select-funding-withdraw-asset]
   [:actions/enter-funding-withdraw-destination :enter-funding-withdraw-destination]
   [:actions/enter-funding-withdraw-amount :enter-funding-withdraw-amount]
   [:actions/set-hyperunit-lifecycle :set-hyperunit-lifecycle]
   [:actions/clear-hyperunit-lifecycle :clear-hyperunit-lifecycle]
   [:actions/set-hyperunit-lifecycle-error :set-hyperunit-lifecycle-error]
   [:actions/set-funding-transfer-direction :set-funding-transfer-direction]
   [:actions/set-funding-amount-to-max :set-funding-amount-to-max]
   [:actions/submit-funding-send :submit-funding-send]
   [:actions/submit-funding-transfer :submit-funding-transfer]
   [:actions/submit-funding-repay :submit-funding-repay]
   [:actions/submit-funding-withdraw :submit-funding-withdraw]
   [:actions/submit-funding-deposit :submit-funding-deposit]
   [:actions/set-funding-transfer-location :set-funding-transfer-location]
   [:actions/swap-funding-transfer-locations :swap-funding-transfer-locations]
   [:actions/select-funding-transfer-asset :select-funding-transfer-asset]
   [:actions/set-funding-transfer-amount-percent :set-funding-transfer-amount-percent]
   [:actions/submit-funding-transfer-gas-topup :submit-funding-transfer-gas-topup]
   [:actions/reset-funding-transfer-evm :reset-funding-transfer-evm]
   [:actions/retry-funding-transfer-capability :retry-funding-transfer-capability]
   [:actions/add-funding-transfer-token-to-wallet :add-funding-transfer-token-to-wallet]])
