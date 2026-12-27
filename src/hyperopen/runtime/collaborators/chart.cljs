(ns hyperopen.runtime.collaborators.chart
  (:require [hyperopen.chart.actions :as chart-actions]
            [hyperopen.chart.outcome-answers :as outcome-answers]
            [hyperopen.chart.settings :as chart-settings]
            [hyperopen.orderbook.actions :as orderbook-actions]
            [hyperopen.portfolio.account-activity-actions :as account-activity-actions]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.portfolio.montecarlo.actions :as montecarlo-actions]
            [hyperopen.trade.layout-actions :as trade-layout-actions]))

(defn action-deps []
  {:toggle-timeframes-dropdown chart-actions/toggle-timeframes-dropdown
   :select-chart-timeframe chart-actions/select-chart-timeframe
   :request-chart-candle-backfill chart-actions/request-chart-candle-backfill
   :request-older-chart-fills chart-actions/request-older-chart-fills
   :toggle-chart-type-dropdown chart-actions/toggle-chart-type-dropdown
   :select-chart-type chart-actions/select-chart-type
   :toggle-indicators-dropdown chart-actions/toggle-indicators-dropdown
   :update-indicators-search chart-actions/update-indicators-search
   :set-outcome-chart-unit chart-settings/set-outcome-chart-unit
   :set-outcome-chart-mode outcome-answers/set-outcome-chart-mode
   :sync-outcome-answer-chart outcome-answers/sync-outcome-answer-chart
   :toggle-portfolio-summary-scope-dropdown portfolio-actions/toggle-portfolio-summary-scope-dropdown
   :select-portfolio-summary-scope portfolio-actions/select-portfolio-summary-scope
   :toggle-portfolio-summary-time-range-dropdown portfolio-actions/toggle-portfolio-summary-time-range-dropdown
   :toggle-portfolio-performance-metrics-time-range-dropdown
   portfolio-actions/toggle-portfolio-performance-metrics-time-range-dropdown
   :open-portfolio-fee-schedule portfolio-actions/open-portfolio-fee-schedule
   :close-portfolio-fee-schedule portfolio-actions/close-portfolio-fee-schedule
   :toggle-portfolio-fee-schedule-referral-dropdown
   portfolio-actions/toggle-portfolio-fee-schedule-referral-dropdown
   :toggle-portfolio-fee-schedule-staking-dropdown
   portfolio-actions/toggle-portfolio-fee-schedule-staking-dropdown
   :toggle-portfolio-fee-schedule-maker-rebate-dropdown
   portfolio-actions/toggle-portfolio-fee-schedule-maker-rebate-dropdown
   :toggle-portfolio-fee-schedule-market-dropdown
   portfolio-actions/toggle-portfolio-fee-schedule-market-dropdown
   :select-portfolio-fee-schedule-referral-discount
   portfolio-actions/select-portfolio-fee-schedule-referral-discount
   :select-portfolio-fee-schedule-staking-tier
   portfolio-actions/select-portfolio-fee-schedule-staking-tier
   :select-portfolio-fee-schedule-maker-rebate-tier
   portfolio-actions/select-portfolio-fee-schedule-maker-rebate-tier
   :select-portfolio-fee-schedule-market-type
   portfolio-actions/select-portfolio-fee-schedule-market-type
   :handle-portfolio-fee-schedule-keydown
   portfolio-actions/handle-portfolio-fee-schedule-keydown
   :select-portfolio-summary-time-range portfolio-actions/select-portfolio-summary-time-range
   :open-portfolio-summary-custom-range portfolio-actions/open-portfolio-summary-custom-range
   :close-portfolio-summary-custom-range portfolio-actions/close-portfolio-summary-custom-range
   :start-portfolio-summary-custom-range-drag
   portfolio-actions/start-portfolio-summary-custom-range-drag
   :update-portfolio-summary-custom-range-drag
   portfolio-actions/update-portfolio-summary-custom-range-drag
   :end-portfolio-summary-custom-range-drag
   portfolio-actions/end-portfolio-summary-custom-range-drag
   :select-portfolio-chart-tab portfolio-actions/select-portfolio-chart-tab
   :set-portfolio-account-info-tab portfolio-actions/set-portfolio-account-info-tab
   :set-portfolio-account-activity-sub-tab
   account-activity-actions/set-portfolio-account-activity-sub-tab
   :sort-portfolio-account-activity
   account-activity-actions/sort-portfolio-account-activity
   :set-portfolio-account-activity-page-size
   account-activity-actions/set-portfolio-account-activity-page-size
   :next-portfolio-account-activity-page
   account-activity-actions/next-portfolio-account-activity-page
   :prev-portfolio-account-activity-page
   account-activity-actions/prev-portfolio-account-activity-page
   :set-portfolio-account-activity-page-input
   account-activity-actions/set-portfolio-account-activity-page-input
   :apply-portfolio-account-activity-page-input
   account-activity-actions/apply-portfolio-account-activity-page-input
   :handle-portfolio-account-activity-page-input-keydown
   account-activity-actions/handle-portfolio-account-activity-page-input-keydown
   :set-portfolio-monte-carlo-control montecarlo-actions/set-portfolio-monte-carlo-control
   :rerun-portfolio-monte-carlo montecarlo-actions/rerun-portfolio-monte-carlo
   :set-portfolio-returns-benchmark-search portfolio-actions/set-portfolio-returns-benchmark-search
   :set-portfolio-returns-benchmark-suggestions-open
   portfolio-actions/set-portfolio-returns-benchmark-suggestions-open
   :select-portfolio-returns-benchmark portfolio-actions/select-portfolio-returns-benchmark
   :remove-portfolio-returns-benchmark portfolio-actions/remove-portfolio-returns-benchmark
   :handle-portfolio-returns-benchmark-search-keydown
   portfolio-actions/handle-portfolio-returns-benchmark-search-keydown
   :clear-portfolio-returns-benchmark portfolio-actions/clear-portfolio-returns-benchmark
   :open-portfolio-volume-history portfolio-actions/open-portfolio-volume-history
   :close-portfolio-volume-history portfolio-actions/close-portfolio-volume-history
   :handle-portfolio-volume-history-keydown portfolio-actions/handle-portfolio-volume-history-keydown
   :toggle-orderbook-size-unit-dropdown orderbook-actions/toggle-orderbook-size-unit-dropdown
   :select-orderbook-size-unit orderbook-actions/select-orderbook-size-unit
   :toggle-orderbook-price-aggregation-dropdown
   orderbook-actions/toggle-orderbook-price-aggregation-dropdown
   :select-orderbook-price-aggregation orderbook-actions/select-orderbook-price-aggregation
   :select-orderbook-tab orderbook-actions/select-orderbook-tab
   :set-orderbook-hover-level orderbook-actions/set-orderbook-hover-level
   :toggle-orderbook-net-size orderbook-actions/toggle-net-size
   :select-orderbook-net-size-window orderbook-actions/select-net-size-window
   :clear-orderbook-hover-level orderbook-actions/clear-orderbook-hover-level
   :select-trade-mobile-surface trade-layout-actions/select-trade-mobile-surface
   :toggle-trade-mobile-asset-details trade-layout-actions/toggle-trade-mobile-asset-details
   :toggle-market-info-panel trade-layout-actions/toggle-market-info-panel
   :close-market-info-panel trade-layout-actions/close-market-info-panel
   :set-trade-panes trade-layout-actions/set-trade-panes
   :reset-trade-panes trade-layout-actions/reset-trade-panes
   :toggle-trade-account-panel trade-layout-actions/toggle-trade-account-panel
   :show-trade-account-panel trade-layout-actions/show-trade-account-panel
   :open-trade-pane-menu trade-layout-actions/open-trade-pane-menu
   :close-trade-pane-menu trade-layout-actions/close-trade-pane-menu
   :preview-trade-panes trade-layout-actions/preview-trade-panes
   :measure-trade-panes trade-layout-actions/measure-trade-panes
   :add-indicator chart-settings/add-indicator
   :remove-indicator chart-settings/remove-indicator
   :update-indicator-period chart-settings/update-indicator-period
   :show-volume-indicator chart-settings/show-volume-indicator
   :hide-volume-indicator chart-settings/hide-volume-indicator})
