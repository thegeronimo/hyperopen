(ns hyperopen.runtime.collaborators.order
  (:require [hyperopen.funding.repay :as funding-repay]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.order.outcome-option-sort :as outcome-option-sort]
            [hyperopen.outcomes.application.merge-actions :as outcome-merge-actions]))

(defn action-deps []
  {:select-order-entry-mode order-actions/select-order-entry-mode
   :select-pro-order-type order-actions/select-pro-order-type
   :toggle-pro-order-type-dropdown order-actions/toggle-pro-order-type-dropdown
   :close-pro-order-type-dropdown order-actions/close-pro-order-type-dropdown
   :handle-pro-order-type-dropdown-keydown order-actions/handle-pro-order-type-dropdown-keydown
   :toggle-margin-mode-dropdown order-actions/toggle-margin-mode-dropdown
   :close-margin-mode-dropdown order-actions/close-margin-mode-dropdown
   :handle-margin-mode-dropdown-keydown order-actions/handle-margin-mode-dropdown-keydown
   :toggle-leverage-popover order-actions/toggle-leverage-popover
   :close-leverage-popover order-actions/close-leverage-popover
   :handle-leverage-popover-keydown order-actions/handle-leverage-popover-keydown
   :set-order-ui-leverage-draft order-actions/set-order-ui-leverage-draft
   :confirm-order-ui-leverage order-actions/confirm-order-ui-leverage
   :toggle-size-unit-dropdown order-actions/toggle-size-unit-dropdown
   :close-size-unit-dropdown order-actions/close-size-unit-dropdown
   :handle-size-unit-dropdown-keydown order-actions/handle-size-unit-dropdown-keydown
   :toggle-tpsl-unit-dropdown order-actions/toggle-tpsl-unit-dropdown
   :close-tpsl-unit-dropdown order-actions/close-tpsl-unit-dropdown
   :handle-tpsl-unit-dropdown-keydown order-actions/handle-tpsl-unit-dropdown-keydown
   :toggle-tif-dropdown order-actions/toggle-tif-dropdown
   :close-tif-dropdown order-actions/close-tif-dropdown
   :handle-tif-dropdown-keydown order-actions/handle-tif-dropdown-keydown
   :toggle-outcome-option-dropdown order-actions/toggle-outcome-option-dropdown
   :close-outcome-option-dropdown order-actions/close-outcome-option-dropdown
   :set-outcome-option-query order-actions/set-outcome-option-query
   :set-outcome-option-sort outcome-option-sort/set-outcome-option-sort
   :handle-outcome-option-dropdown-keydown order-actions/handle-outcome-option-dropdown-keydown
   :set-order-ui-leverage order-actions/set-order-ui-leverage
   :set-order-margin-mode order-actions/set-order-margin-mode
   :set-order-size-percent order-actions/set-order-size-percent
   :set-order-size-display order-actions/set-order-size-display
   :set-order-size-input-mode order-actions/set-order-size-input-mode
   :set-outcome-ticket-entry order-actions/set-outcome-ticket-entry
   :submit-outcome-merge outcome-merge-actions/submit-outcome-merge
   :focus-order-price-input order-actions/focus-order-price-input
   :blur-order-price-input order-actions/blur-order-price-input
   :set-order-price-to-mid order-actions/set-order-price-to-mid
   :set-order-price-from-orderbook order-actions/set-order-price-from-orderbook
   :toggle-order-tpsl-panel order-actions/toggle-order-tpsl-panel
   :update-order-form order-actions/update-order-form
   :dismiss-order-feedback-toast order-actions/dismiss-order-feedback-toast
   :expand-order-feedback-toast order-actions/expand-order-feedback-toast
   :collapse-order-feedback-toast order-actions/collapse-order-feedback-toast
   :dismiss-order-submission-confirmation order-actions/dismiss-order-submission-confirmation
   :handle-order-submission-confirmation-keydown
   order-actions/handle-order-submission-confirmation-keydown
   :confirm-order-submission order-actions/confirm-order-submission
   :submit-order order-actions/submit-order
   :submit-unlocked-order-request order-actions/submit-unlocked-order-request
   :submit-unlocked-cancel-request order-actions/submit-unlocked-cancel-request
   :confirm-cancel-visible-open-orders order-actions/confirm-cancel-visible-open-orders
   :close-cancel-visible-open-orders-confirmation
   order-actions/close-cancel-visible-open-orders-confirmation
   :handle-cancel-visible-open-orders-confirmation-keydown
   order-actions/handle-cancel-visible-open-orders-confirmation-keydown
   :submit-cancel-visible-open-orders-confirmation
   order-actions/submit-cancel-visible-open-orders-confirmation
   :cancel-visible-open-orders order-actions/cancel-visible-open-orders
   :cancel-order order-actions/cancel-order
   :cancel-twap order-actions/cancel-twap
   :submit-funding-repay funding-repay/submit-funding-repay})
