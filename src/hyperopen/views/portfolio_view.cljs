(ns hyperopen.views.portfolio-view
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.portfolio.fee-schedule :as fee-schedule]
            [hyperopen.ui.viewport :as viewport]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.chart.d3.hover-state :as chart-hover-state]
            [hyperopen.views.portfolio.account-tabs :as account-tabs]
            [hyperopen.views.portfolio.chart-view :as chart-view]
            [hyperopen.views.portfolio.fee-schedule :as fee-schedule-view]
            [hyperopen.views.portfolio.funds-locations :as funds-locations]
            [hyperopen.views.portfolio.header :as portfolio-header]
            [hyperopen.views.portfolio.page-inputs :as page-inputs]
            [hyperopen.views.portfolio.summary-cards :as summary-cards]
            [hyperopen.views.portfolio.volume-history-popover :as volume-history-popover]
            [hyperopen.views.portfolio.vm :as portfolio-vm]))

(defonce ^:private portfolio-view-cache
  (atom nil))

(defn- build-portfolio-view-sections
  [state fee-schedule-model]
  (let [view-model (portfolio-vm/portfolio-vm state)
        view-model* (assoc view-model :fee-schedule {:open? (:open? fee-schedule-model)})
        trader-portfolio-route? (account-context/trader-portfolio-route-active? state)]
    {:header (if trader-portfolio-route?
               (portfolio-header/portfolio-inspection-header state)
               (portfolio-header/header-actions state))
     :background-status (portfolio-header/background-status-banner (:background-status view-model*))
     :funds-locations (funds-locations/funds-locations-strip
                       (funds-locations/funds-locations-model state (:summary view-model*)))
     :summary-grid
     [:div {:class ["grid"
                    "grid-cols-1"
                    "gap-3"
                    "lg:grid-cols-[240px_minmax(260px,0.85fr)_minmax(0,1.55fr)]"
                    "xl:grid-cols-[320px_minmax(280px,0.8fr)_minmax(520px,1.8fr)]"]}
      (summary-cards/metric-cards view-model*)
      (summary-cards/summary-card view-model*)
      (chart-view/chart-card view-model*)]
     :account-table
     [:div {:class ["rounded-xl" "border" "border-base-300" "bg-base-100/95" "overflow-hidden"]
            :data-role "portfolio-account-table"}
      (account-info-view/account-info-view
       state
       (account-tabs/account-info-options state view-model trader-portfolio-route?))]
     :volume-history-popover
     (volume-history-popover/volume-history-popover (:volume-history view-model))}))

(defn portfolio-view [state]
  (let [route (get-in state [:router :path])
        fee-schedule-model (fee-schedule/fee-schedule-model state)
        fee-schedule-cache-key (:open? fee-schedule-model)
        hover-active? (chart-hover-state/surface-hover-active? :portfolio)
        volume-history-open? (true? (get-in state [:portfolio-ui :volume-history-open?]))
        account-tab-modules (:account-tab-modules state)
        custom-range-cache-key [(get-in state portfolio-actions/summary-custom-range-path)
                                (get-in state portfolio-actions/summary-range-strip-path)
                                (get-in state portfolio-actions/summary-range-drag-path)
                                (get-in state [:vol-range :report])
                                (get-in state [:strategies])]
        vault-attribution (get-in state [:portfolio :vault-attribution])
        layout-size (viewport/layout-size)
        cached-entry @portfolio-view-cache
        sections (if (and hover-active?
                          (not volume-history-open?)
                          (false? (:volume-history-open? cached-entry))
                          (= route (:route cached-entry))
                          (= layout-size (:layout-size cached-entry))
                          (= fee-schedule-cache-key (:fee-schedule-cache-key cached-entry))
                          (= account-tab-modules (:account-tab-modules cached-entry))
                          (= custom-range-cache-key (:custom-range-cache-key cached-entry))
                          (identical? vault-attribution (:vault-attribution cached-entry))
                          (map? (:sections cached-entry)))
                   (:sections cached-entry)
                   (let [next-sections (build-portfolio-view-sections state fee-schedule-model)]
                     (reset! portfolio-view-cache {:route route
                                                  :layout-size layout-size
                                                  :volume-history-open? volume-history-open?
                                                  :fee-schedule-cache-key fee-schedule-cache-key
                                                  :account-tab-modules account-tab-modules
                                                  :custom-range-cache-key custom-range-cache-key
                                                  :vault-attribution vault-attribution
                                                  :sections next-sections})
                     next-sections))]
    (into
     [:div {:class ["w-full"
                    "app-shell-gutter"
                    "py-4"
                    "space-y-4"
                    "md:py-5"]
            :style {:background-image "radial-gradient(circle at 15% 0%, rgba(0, 212, 170, 0.10), transparent 35%), radial-gradient(circle at 85% 100%, rgba(0, 212, 170, 0.08), transparent 40%)"
                    :padding-bottom "3.5rem"}
            :data-parity-id "portfolio-root"}]
     [(:header sections)
      (:background-status sections)
      (:funds-locations sections)
      (:summary-grid sections)
      (:account-table sections)
      (:volume-history-popover sections)
      (fee-schedule-view/fee-schedule-popover fee-schedule-model)])))

(def ^:private max-route-view-age-ms
  1500)

(def ^:private max-running-clock-age-ms
  250)

(defonce ^:private route-view-cache
  (atom nil))

(defn reset-route-view-cache!
  "Tests only."
  []
  (reset! route-view-cache nil))

(defn- inputs-outside-state
  [state]
  {:hover-active? (chart-hover-state/surface-hover-active? :portfolio)
   :viewport-size [(.-innerWidth js/globalThis) (.-innerHeight js/globalThis)]
   :popover-anchors [(volume-history-popover/page-anchor state)
                     (fee-schedule-view/page-anchor state)]})

(defn ^:export route-view
  "The page as last built while nothing it shows has changed, rebuilt after at
  most `max-route-view-age-ms` for the times and countdowns on it, and sooner
  while one of them counts seconds."
  [state]
  (let [now-ms (platform/now-ms)
        outside (inputs-outside-state state)
        cached @route-view-cache
        max-age-ms (if (page-inputs/running-clock-shown? state)
                     max-running-clock-age-ms
                     max-route-view-age-ms)]
    (if (and (some? cached)
             (= outside (:outside cached))
             (<= 0 (- now-ms (:built-at-ms cached)) max-age-ms)
             (page-inputs/unchanged? (:state cached) state))
      (:view cached)
      (let [view (portfolio-view state)]
        (reset! route-view-cache {:state state
                                  :outside outside
                                  :built-at-ms now-ms
                                  :view view})
        view))))

(goog/exportSymbol "hyperopen.views.portfolio_view.route_view" route-view)
