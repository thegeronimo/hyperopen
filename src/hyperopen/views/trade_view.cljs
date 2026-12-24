(ns hyperopen.views.trade-view
  (:require [clojure.string :as str]
            [hyperopen.hyperevm.panel-slice :as hyperevm-panel-slice]
            [hyperopen.outcomes.application.merge-submission :as merge-submission]
            [hyperopen.surface-modules :as surface-modules]
            [hyperopen.trade-modules :as trade-modules]
            [hyperopen.views.active-asset.outcome-header-vm :as outcome-header-vm]
            [hyperopen.views.active-asset.vm :as active-asset-vm]
            [hyperopen.views.active-asset-view :as active-asset-view]
            [hyperopen.ui.voice :as voice]
            [hyperopen.views.asset-selector-view :as asset-selector-view]
            [hyperopen.views.degen.widgets :as degen-widgets]
            [hyperopen.views.l2-orderbook-view :as l2-orderbook-view]
            [hyperopen.views.l2-orderbook.own-orders :as own-orders]
            [hyperopen.views.trade.book-impact :as book-impact]
            [hyperopen.views.trade.order-form-view :as order-form-view]
            [hyperopen.views.trade.vol-range.dock-shell :as vol-dock]
            [hyperopen.views.trade-view.layout-state :as layout-state]
            [hyperopen.views.trade-view.loading-shell :as loading-shell]
            [hyperopen.views.trade-view.market-lookup :as market-lookup]
            [hyperopen.views.trade-view.shell :as shell]
            [hyperopen.vol-range-modules :as vol-range-modules]))

(def ^:private trade-chart-view-base-state-keys
  [:active-asset
   :active-market
   :account
   :account-context
   :asset-contexts
   :candles
   :chart-options
   :chart-trades
   :orders
   :perp-dex-clearinghouse
   :positions-ui
   :router
   :spot
   :trading-settings
   :trade-modules
   :wallet
   :webdata2])

(def ^:private account-info-view-base-state-keys
  [:account
   :account-context
   :account-info
   :account-requests
   :account-tab-modules
   :borrow-lend
   :margin-rec
   :orders
   :perp-dex-clearinghouse
   :positions-ui
   :router
   :spot
   :staking
   :trading-settings
   :vol-range-module
   :wallet
   :webdata2])

(def ^:private account-equity-view-state-keys
  [:account
   :account-context :active-asset
   :borrow-lend
   :perp-dex-clearinghouse
   :router
   :spot
   :vaults
   :wallet
   :webdata2])

(def ^:private order-form-view-state-keys
  [:account
   :active-asset
   :active-assets
   :active-market
   :asset-contexts
   :margin-rec
   :order-form
   :order-form-runtime
   :order-form-ui
   :orderbooks
   :perp-dex-clearinghouse
   :spot
   :trading-settings
   :vol-range-module
   :wallet
   :webdata2])

(defn- memoize-last
  [f]
  (let [cache (atom nil)]
    (fn [& args]
      (let [cached @cache]
        (if (and (map? cached)
                 (= args (:args cached)))
          (:result cached)
          (let [result (apply f args)]
            (reset! cache {:args args
                           :result result})
            result))))))

(defn- select-view-state
  [state ks]
  (select-keys (or state {}) ks))

(defn- surface-freshness-cues-enabled?
  [state]
  (boolean (get-in state [:websocket-ui :show-surface-freshness-cues?] false)))

(defn- active-asset-view-state
  [state]
  (active-asset-vm/panel-dependency-state state))

(defn- asset-selector-market-lookup-state
  [state]
  {:asset-selector {:market-by-key (market-lookup/stable-market-by-key (get-in state [:asset-selector :market-by-key] {}))}})

(defn- ui-voice-state
  "The slice hyperopen.ui.voice reads; memoized panels that voice their
   copy must include it in their selected state or labels go stale when
   the theme switches."
  [state]
  {:ui {:theme (get-in state [:ui :theme])}})

(defn- trade-chart-view-state
  [state]
  (cond-> (merge (select-view-state state trade-chart-view-base-state-keys)
                 (asset-selector-market-lookup-state state)
                 {:active-market (market-lookup/stable-active-market (:active-market state))}
                 {:vol-range-chart (vol-range-modules/stable-chart-model state (.now js/Date))})
    (surface-freshness-cues-enabled? state)
    (assoc :websocket (:websocket state)
           :websocket-ui (:websocket-ui state))))

(defn- outcome-books-slice
  "Outcome share values are marked at the best bid, so the account tables get
   the outcome books (and the fee rates that price the exit), nothing else."
  [state]
  {:orderbooks (into {}
                     (filter (fn [[coin _]]
                               (and (string? coin) (str/starts-with? coin "#"))))
                     (:orderbooks state))
   :portfolio {:user-fees (get-in state [:portfolio :user-fees])}})

(defn- account-info-view-state
  [state]
  (cond-> (merge (select-view-state state account-info-view-base-state-keys)
                 (asset-selector-market-lookup-state state)
                 (ui-voice-state state)
                 (vol-dock/view-state state)
                 (hyperevm-panel-slice/balances-panel-slice state))
    (= :outcomes (get-in state [:account-info :selected-tab]))
    (merge (outcome-books-slice state))
    (= :trade-history (get-in state [:account-info :selected-tab]))
    (assoc :chart-trades (:chart-trades state))
    (surface-freshness-cues-enabled? state)
    (assoc :websocket (:websocket state)
           :websocket-ui (:websocket-ui state))))

(defn- outcome-underlying-slice
  "An outcome ladder's ticket draws its rungs against the underlying's live
   price; pass that one number rather than the whole market catalog."
  [state]
  (when-let [subject (get-in state [:active-market :outcome-subject])]
    {:outcome-underlying-price
     (or (get-in state [:active-assets :contexts subject :mark])
         (get-in state [:asset-selector :market-by-key (str "perp:" subject) :mark]))}))

(defn- outcome-ticket-slice
  "What only an outcome market's ticket reads: the merge ticket, the typed limit and the
   fee rates that say what an exit pays."
  [state]
  (when (= :outcome (get-in state [:active-market :market-type]))
    {:outcome-ticket (merge-submission/shown-ticket state)
     :portfolio {:user-fees (get-in state [:portfolio :user-fees])}}))

(defn- order-form-view-state
  [state]
  (merge (select-view-state state order-form-view-state-keys)
         (outcome-ticket-slice state)
         (outcome-underlying-slice state)
         (vol-dock/order-form-slice state)
         (ui-voice-state state)
         (vol-dock/ticket-input-slice state)))

(defn- account-surface-export
  [export-id]
  (surface-modules/resolved-surface-export :account-surfaces export-id))

(defn- account-equity-view-state
  [state]
  (assoc (merge (select-view-state state account-equity-view-state-keys)
                (asset-selector-market-lookup-state state))
         :account-equity/hyperevm-funds
         (when-let [funds-fn (account-surface-export :account-equity-hyperevm-funds)]
           (funds-fn state))
         :account-equity/outcome-shares
         (when-let [shares-fn (account-surface-export :account-equity-outcome-shares)]
           (shares-fn (merge-with merge state (asset-selector-market-lookup-state state))))))

(def ^:private memoized-active-asset-view
  (memoize-last (fn [render-fn state]
                  (render-fn state))))

(def ^:private memoized-trade-chart-panel-content
  (memoize-last (fn [render-fn state]
                  (or (render-fn state)
                      (loading-shell/trade-chart-loading-shell state)))))

(def ^:private memoized-account-info-view
  (memoize-last (fn [render-fn state opts]
                  (render-fn state opts))))

(def ^:private memoized-account-equity-view
  (memoize-last (fn [render-fn state opts]
                  (render-fn state opts))))

(def ^:private memoized-orderbook-view
  (memoize-last (fn [render-fn state]
                  (render-fn state))))

(def ^:private memoized-order-form-view
  (memoize-last (fn [render-fn state]
                  (render-fn state))))

(def ^:private memoized-account-equity-metrics
  (memoize-last (fn [metrics-fn state]
                  (metrics-fn state))))

(defonce ^:private frozen-trade-chart-view-state* (atom nil))

(defonce ^:private frozen-active-asset-view-state* (atom nil))

(defonce ^:private frozen-account-info-view-state* (atom nil))

(defonce ^:private frozen-account-equity-view-state* (atom nil))

(defonce ^:private frozen-hyperevm-line-model* (atom nil))

(defonce ^:private frozen-orderbook-view-state* (atom nil))

(defonce ^:private frozen-order-form-view-state* (atom nil))

(defn- viewport-width-px [] (some-> js/globalThis .-innerWidth))

(defn- mobile-orderbook-view-state
  [orderbook-view-state mobile-surface]
  (assoc orderbook-view-state
         :show-tabs? false
         :active-tab-override (if (= mobile-surface :trades)
                                :trades
                                :orderbook)))

(declare render-account-equity-metrics-state
         render-account-equity-panel-state
         render-account-info-panel-state
         render-active-asset-panel-state
         trade-chart-panel-content-state)

(defn- render-active-asset-panel
  [state]
  (render-active-asset-panel-state (active-asset-view-state state)))

(defn- render-active-asset-panel-state
  [view-state]
  (memoized-active-asset-view active-asset-view/active-asset-view
                              view-state))

(defn- render-account-info-panel
  ([state]
   (render-account-info-panel state {}))
  ([state opts]
   (render-account-info-panel-state (account-info-view-state state) opts)))

(defn- render-account-info-panel-state
  [view-state opts]
  (when-let [render-fn (account-surface-export :account-info-view)]
    (memoized-account-info-view render-fn
                                view-state
                                (vol-dock/with-tab opts view-state))))

(defn- render-account-equity-panel
  [state equity-metrics opts]
  (render-account-equity-panel-state (account-equity-view-state state)
                                     equity-metrics
                                     opts))

(defn- render-account-equity-panel-state
  [view-state equity-metrics opts]
  (when-let [render-fn (account-surface-export :account-equity-view)]
    (memoized-account-equity-view render-fn
                                  view-state
                                  (assoc opts :metrics equity-metrics))))

(defn- render-account-equity-metrics-state
  [view-state]
  (when-let [metrics-fn (account-surface-export :account-equity-metrics)]
    (memoized-account-equity-metrics metrics-fn
                                     view-state)))

(defn- hyperevm-line-model
  "The Account Equity panel's HyperEVM line, computed from the FULL state:
   the panel's reduced slice carries only the grouped total's HyperEVM
   summary, never raw holdings or gas inputs. The model holds only what the
   line shows, so it compares equal across polls that change nothing and the
   memoized panel does not repaint."
  [state]
  (when-let [model-fn (account-surface-export :hyperevm-line-model)]
    (model-fn state)))

(defn- trade-chart-panel-content-state
  [view-state]
  (memoized-trade-chart-panel-content trade-modules/render-trade-chart-view
                                      view-state))

(defn- render-orderbook-panel
  [state]
  (memoized-orderbook-view l2-orderbook-view/l2-orderbook-view
                           state))

(defn- render-order-form-panel
  [state]
  (memoized-order-form-view order-form-view/order-form-view
                            state))

(defn- freeze-heavy-trade-panels?
  [state desktop-layout?]
  (and desktop-layout?
       (= :asset-selector (get-in state [:asset-selector :visible-dropdown]))
       (asset-selector-view/asset-list-freeze-active?)))

(defn- selector-scroll-snapshot
  "Reuse the previously captured panel state while the asset-selector dropdown is
   being scrolled, so heavy panels do not re-render underneath it.

   `invalidate-on` is a value that bypasses the freeze whenever it changes. A
   lazily-loaded module that finishes downloading mid-scroll has to reach the
   panel, otherwise the panel stays on its pending state until the dropdown
   closes. Pass nil for panels with no lazy module of their own."
  ([snapshot* freeze? next-state-fn]
   (selector-scroll-snapshot snapshot* freeze? nil next-state-fn))
  ([snapshot* freeze? invalidate-on next-state-fn]
   (let [capture! (fn []
                    (let [next-state (next-state-fn)]
                      (reset! snapshot* {:invalidate-on invalidate-on
                                         :state next-state})
                      next-state))]
     (if freeze?
       (let [snapshot @snapshot*]
         (if (and (some? (:state snapshot))
                  (= invalidate-on (:invalidate-on snapshot)))
           (:state snapshot)
           (capture!)))
       (capture!)))))

(defn- orderbook-view-state
  [state active-asset orderbook-data show-surface-freshness-cues? websocket-health]
  (merge {:coin (or active-asset "No Asset Selected")
          :market (:active-market state)
          :orderbook orderbook-data
          :orderbook-ui (:orderbook-ui state)
          :own-orders (own-orders/active-asset-open-orders state)
          :impact (book-impact/market-impact state)
          :trading-settings (:trading-settings state)
          :show-surface-freshness-cues? show-surface-freshness-cues?
          :websocket-health (when (or show-surface-freshness-cues? (get-in state [:orderbook-ui :net-size?]))
                              websocket-health)
          :loading (and active-asset (nil? orderbook-data))}
         (ui-voice-state state)))

(defn- mobile-account-surface [state equity-metrics hyperevm-line-model]
  (let [account-equity-panel (render-account-equity-panel state
                                                          equity-metrics
                                                          {:fill-height? false
                                                           :show-funding-actions? false
                                                           :hyperevm-line hyperevm-line-model})
        funding-actions-view (account-surface-export :funding-actions-view)]
    (if (and account-equity-panel
             (fn? funding-actions-view))
      [:div {:class ["flex" "h-full" "min-h-0" "flex-col" "bg-base-100"]
             :data-parity-id "trade-mobile-account-surface"}
       account-equity-panel
       (funding-actions-view
        state
        {:container-classes ["mt-auto"
                             "border-t"
                             "border-base-300"
                             "bg-base-100"
                             "px-3"
                             "pt-2"
                             "pb-1.5"
                             "space-y-2"]
         :data-parity-id "trade-mobile-account-actions"})]
      (shell/desktop-secondary-panel-placeholder "Account"
                                                 "trade-mobile-account-surface-placeholder"
                                                 :fill-height? true))))

(defn- trade-view-layout-context
  [state]
  (let [funding-tooltip-open? (true? (active-asset-vm/active-asset-funding-tooltip-open? state))
        layout (layout-state/trade-layout-state state
                                               (viewport-width-px)
                                               funding-tooltip-open?)]
    {:desktop-layout? (:desktop-layout? layout)
     :funding-tooltip-open? funding-tooltip-open?
     :mobile-surface (:mobile-surface layout)
     :layout layout}))

(defn- desktop-secondary-panels-ready?
  [state desktop-layout?]
  (or (not desktop-layout?)
      (not= false (get-in state [:trade-ui :desktop-secondary-panels-ready?]))))

(defn- outcome-bar-model
  "Both chances for the phone's pinned Buy bar and the sheet's title."
  [state active-asset orderbook-data]
  (when-let [market (active-asset-vm/resolve-active-market state active-asset)]
    (when (= :outcome (:market-type market))
      (outcome-header-vm/bar-model market orderbook-data))))

(defn- trade-view-panel-context
  [state {:keys [desktop-layout? layout mobile-surface]}]
  (let [active-asset (:active-asset state)
        orderbook-data (when active-asset (get-in state [:orderbooks active-asset]))
        freeze-heavy-panels? (freeze-heavy-trade-panels? state desktop-layout?)
        desktop-secondary-panels-ready?* (desktop-secondary-panels-ready? state desktop-layout?)
        active-asset-panel-state (selector-scroll-snapshot
                                  frozen-active-asset-view-state*
                                  freeze-heavy-panels?
                                  #(active-asset-view-state state))
        trade-chart-panel-state (selector-scroll-snapshot
                                 frozen-trade-chart-view-state*
                                 freeze-heavy-panels?
                                 #(trade-chart-view-state state))
        account-info-panel-state (when desktop-secondary-panels-ready?*
                                  (selector-scroll-snapshot
                                   frozen-account-info-view-state*
                                   freeze-heavy-panels?
                                   (:account-tab-modules state)
                                   #(account-info-view-state state)))
        account-equity-panel-state (when (and (:show-equity-surface? layout)
                                              desktop-secondary-panels-ready?*)
                                    (selector-scroll-snapshot
                                     frozen-account-equity-view-state*
                                     freeze-heavy-panels?
                                     #(account-equity-view-state state)))
        show-surface-freshness-cues? (surface-freshness-cues-enabled? state)
        websocket-health (get-in state [:websocket :health])
        equity-metrics (when (and (:show-equity-surface? layout)
                                  desktop-secondary-panels-ready?*)
                         (render-account-equity-metrics-state account-equity-panel-state))
        hyperevm-line-model* (when (and (:show-equity-surface? layout)
                                        desktop-secondary-panels-ready?*)
                               (selector-scroll-snapshot
                                frozen-hyperevm-line-model*
                                freeze-heavy-panels?
                                #(hyperevm-line-model state)))
        orderbook-panel-state (selector-scroll-snapshot
                               frozen-orderbook-view-state*
                               freeze-heavy-panels?
                               #(orderbook-view-state state
                                                     active-asset
                                                     orderbook-data
                                                     show-surface-freshness-cues?
                                                     websocket-health))
        order-form-panel-state (selector-scroll-snapshot
                                frozen-order-form-view-state*
                                freeze-heavy-panels?
                                #(order-form-view-state state))]
    {:active-asset-panel-state active-asset-panel-state
     :trade-chart-panel-state trade-chart-panel-state
     :desktop-secondary-panels-ready? desktop-secondary-panels-ready?*
     :hide-account-equity? (voice/degen? state)
     :account-info-panel-state account-info-panel-state
     :account-equity-panel-state account-equity-panel-state
     :equity-metrics equity-metrics
     :hyperevm-line-model hyperevm-line-model*
     :orderbook-panel-state orderbook-panel-state
     :order-form-panel-state order-form-panel-state
     :outcome-bar-model (when (and (not desktop-layout?) (:outcome-market? layout))
                          (outcome-bar-model state active-asset orderbook-data))
     :mobile-orderbook-panel-state (when-not desktop-layout?
                                    (mobile-orderbook-view-state orderbook-panel-state mobile-surface))}))

(defn trade-view [state]
  (let [{:keys [mobile-surface] :as layout-context} (trade-view-layout-context state)
        panel-context (trade-view-panel-context state layout-context)
        renderers {:mobile-account-surface mobile-account-surface
                   :render-account-equity-panel-state render-account-equity-panel-state
                   :render-account-info-panel render-account-info-panel
                   :render-account-info-panel-state render-account-info-panel-state
                   :render-active-asset-panel render-active-asset-panel
                   :render-active-asset-panel-state render-active-asset-panel-state
                   :render-orderbook-panel render-orderbook-panel
                   :render-order-form-panel render-order-form-panel
                   :trade-chart-panel-content-state trade-chart-panel-content-state
                   :chart-doodles (degen-widgets/chart-doodles state)}]
    [:div {:class ["flex-1" "flex" "flex-col" "min-h-0" "overflow-hidden"]
           :data-parity-id "trade-root"}
     [:div {:class ["w-full"
                    "h-full"
                    "px-0"
                    "py-0"
                    "space-y-0"
                    "flex"
                    "flex-col"
                    "min-h-0"
                    "max-lg:scrollbar-hide"
                    "overflow-y-auto"]
            :data-role "trade-scroll-shell"}
      (when-let [notice (:risk-notice state)]
        [:div {:role "alert" :class ["fixed" "z-[260]" "top-16" "right-3" "p-4" "shadow-lg" "rounded-lg"
                                     "border" "border-base-300" "bg-base-200" "text-sm" "max-w-[90vw]"]}
         [:strong (if-let [base (:label notice)]
                    (str "Review " base " · Spot holding")
                    (str "Review " (:coin notice) " · Your position stays open."))]
         [:button {:type "button" :class ["text-ho-accent" "ml-3"]
                   :on {:click [[:actions/position-risk :dismiss nil]]}} "Dismiss"]])
      (degen-widgets/stats-strip state)
      (shell/render-mobile-active-asset-strip state layout-context renderers)
      (shell/render-mobile-surface-tabs mobile-surface
                                        layout-context
                                        {:chart (voice/label state :mobile-surface/chart)
                                         :orderbook (voice/label state :mobile-surface/orderbook)
                                         :trades (voice/label state :mobile-surface/trades)})
      (shell/render-trade-grid state layout-context panel-context renderers)
      (shell/render-outcome-mobile-bar layout-context (:outcome-bar-model panel-context))
      (degen-widgets/widgets-row state)]]))
