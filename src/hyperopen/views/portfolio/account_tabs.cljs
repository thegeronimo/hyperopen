(ns hyperopen.views.portfolio.account-tabs
  (:require [hyperopen.platform :as platform]
            [hyperopen.portfolio.vault-attribution-selector :as selector]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.vol-range.application.report-model :as vol-range-report-model]
            [hyperopen.vol-range.contracts :as vol-range-contracts]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.portfolio.account-activity :as account-activity-view]
            [hyperopen.views.portfolio.montecarlo.panel :as montecarlo-panel]
            [hyperopen.views.portfolio.performance-metrics-view :as performance-metrics-view]
            [hyperopen.views.portfolio.strategies-tab :as strategies-tab]
            [hyperopen.strategies.application.evaluation-model :as strategies-evaluation-model]
            [hyperopen.views.portfolio.vaults-tab :as vaults-tab]
            [hyperopen.views.portfolio.vm.montecarlo :as montecarlo-vm]
            [hyperopen.views.portfolio.vm.vaults-tab :as vaults-tab-vm]
            [hyperopen.views.portfolio.vol-range-report :as vol-range-report]))

(def ^:private performance-metrics-panel-height
  "min(44rem, calc(100dvh - 24rem))")

(def ^:private portfolio-account-panel-style
  {:height performance-metrics-panel-height
   :max-height performance-metrics-panel-height})

(def ^:private portfolio-account-tab-click-actions-by-tab
  (into
   {:deposits-withdrawals [[:actions/set-portfolio-account-info-tab :deposits-withdrawals]]
    :performance-metrics [[:actions/set-portfolio-account-info-tab :performance-metrics]]
    :vaults [[:actions/set-portfolio-account-info-tab :vaults]
             [:actions/load-portfolio-vault-attribution]]
    :monte-carlo [[:actions/set-portfolio-account-info-tab :monte-carlo]]
    :vol-range [[:actions/set-portfolio-account-info-tab :vol-range]]
    :strategies [[:actions/set-portfolio-account-info-tab :strategies]
                 [:actions/strategies-ensure-loaded]]}
   (map (fn [tab]
          [tab
           [[:actions/set-portfolio-account-info-tab tab]
            [:actions/select-account-info-tab tab]]])
        account-info-view/available-tabs)))

(def ^:private portfolio-account-tab-order
  [:performance-metrics
   :vaults
   :monte-carlo
   :vol-range
   :strategies
   :balances
   :positions
   :open-orders
   :funding-history
   :deposits-withdrawals
   :trade-history
   :order-history
   :twap
   :outcomes])

(def ^:private portfolio-account-tab-label-overrides
  {:funding-history "Interest"})

(defn- vaults-tab-label
  "`Vaults (3)` once the open-vault count is known, else plain `Vaults`."
  [state]
  (if-let [n (vaults-tab-vm/open-count (selector/model state))]
    (str "Vaults (" n ")")
    "Vaults"))

(defn account-info-options [state view-model trader-portfolio-route?]
  (let [extra-tabs (-> (cond-> [{:id :performance-metrics
                                 :label "Performance Metrics"
                                 :panel-classes ["min-h-0"]
                                 :panel-style portfolio-account-panel-style
                                 :render (fn [_]
                                           (performance-metrics-view/performance-metrics-card
                                            (assoc (:performance-metrics view-model)
                                                   :time-range-selector (get-in view-model [:selectors :performance-metrics-time-range])
                                                   :scope-selector (get-in view-model [:selectors :summary-scope])
                                                   :range-strip (:metrics-range-strip view-model))))}]
                         true
                         (conj {:id :vaults
                                :label (vaults-tab-label state)
                                :panel-classes ["min-h-0"]
                                :panel-style portfolio-account-panel-style
                                :render (fn [_] (vaults-tab/vaults-tab state))})
                         (not trader-portfolio-route?)
                         (into [{:id :deposits-withdrawals
                                 :label "Account Activity"
                                 :panel-classes ["min-h-0"]
                                 :panel-style portfolio-account-panel-style
                                 :render (fn [_]
                                           (account-activity-view/account-activity-table state))}]))
                       (conj {:id :monte-carlo
                              :label "Monte Carlo"
                              :panel-classes ["min-h-0"]
                              :panel-style {}
                              :render (fn [_]
                                        (montecarlo-panel/monte-carlo-card
                                         (montecarlo-vm/montecarlo-model
                                          state
                                          (:monte-carlo view-model))))})
                       (cond-> (and (vol-range-contracts/reporting-enabled?) (not trader-portfolio-route?))
                         (conj {:id :vol-range
                                :label "Vol Range"
                                :panel-classes ["min-h-0"]
                                :panel-style portfolio-account-panel-style
                                :render (fn [_]
                                          (vol-range-report/vol-range-report
                                           (vol-range-report-model/report-view-model state (platform/now-ms))))}))
                       (cond-> (not trader-portfolio-route?)
                         (conj {:id :strategies
                                :label "Strategies"
                                :panel-classes ["min-h-0"]
                                :panel-style portfolio-account-panel-style
                                :render (fn [_]
                                          (strategies-tab/strategies-tab
                                           (strategies-evaluation-model/tab-model state)))})))]
    {:extra-tabs extra-tabs
     :default-panel-classes ["min-h-0"]
     :default-panel-style portfolio-account-panel-style
     :selected-tab-override (get-in state [:portfolio-ui :account-info-tab] portfolio-actions/default-account-info-tab)
     :default-selected-tab portfolio-actions/default-account-info-tab
     :tab-click-actions-by-tab portfolio-account-tab-click-actions-by-tab
     :tab-label-overrides portfolio-account-tab-label-overrides
     :tab-order portfolio-account-tab-order}))
