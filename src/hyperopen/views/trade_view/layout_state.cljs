(ns hyperopen.views.trade-view.layout-state
  (:require [hyperopen.position-risk.controls :as risk]
            [hyperopen.trade.layout-actions :as trade-layout-actions]
            [hyperopen.trade.pane-layout :as pane-layout]))

(def ^:private desktop-breakpoint-px
  1024)

(def ^:private desktop-account-panel-height
  "clamp(12rem, 30vh, 23rem)")

(def ^:private risk-detail-account-panel-height
  "clamp(20rem, calc(100dvh - 29rem), 36rem)")

(def ^:private desktop-chart-canvas-min-height
  "12rem")

(def ^:private desktop-chart-toolbar-height
  "2.8125rem")

(def ^:private desktop-chart-market-strip-height
  "5.5rem")

(def ^:private desktop-chart-row-min-height
  "calc(var(--trade-chart-market-strip-height) + var(--trade-chart-toolbar-height) + var(--trade-chart-canvas-min-height))")

(def ^:private desktop-grid-min-height
  "calc(var(--trade-chart-row-min-height) + var(--trade-account-panel-height))")

(defn desktop-layout?
  [viewport-width]
  (>= (if (number? viewport-width)
        viewport-width
        desktop-breakpoint-px)
      desktop-breakpoint-px))

(defn desktop-trade-grid-style
  [desktop-layout?]
  (when desktop-layout?
    {:--trade-chart-canvas-min-height desktop-chart-canvas-min-height
     :--trade-chart-toolbar-height desktop-chart-toolbar-height
     :--trade-chart-market-strip-height desktop-chart-market-strip-height
     :--trade-chart-row-min-height desktop-chart-row-min-height
     :--trade-account-panel-height desktop-account-panel-height
     :grid-template-rows "minmax(var(--trade-chart-row-min-height), 1fr) var(--trade-account-panel-height)"
     :min-height desktop-grid-min-height}))

(defn normalize-mobile-surface
  [state]
  (trade-layout-actions/normalize-trade-mobile-surface
   (get-in state [:trade-ui :mobile-surface])))

(defn- mobile-active-asset-strip-classes
  [funding-tooltip-open? mobile-account-surface?]
  (into ["lg:hidden" "border-b" "border-base-300" "bg-base-200"]
        (concat
         (when funding-tooltip-open?
           ["relative" "z-[200]" "overflow-visible"])
         (when mobile-account-surface?
           ["hidden"]))))

(defn- mobile-surface-tabs-classes
  [mobile-account-surface?]
  (into ["lg:hidden" "border-b" "border-base-300" "bg-base-200/70" "px-3"]
        (when mobile-account-surface?
          ["hidden"])))

(defn- desktop-active-asset-shell-classes
  [overlay-open?]
  (into ["hidden" "min-w-0" "lg:block" "lg:sticky" "lg:top-0" "lg:self-start"
         "lg:col-start-1" "lg:row-start-1" "xl:col-start-1" "xl:col-span-2"]
        (if overlay-open?
          ["lg:z-[160]" "overflow-visible"]
          ["lg:z-[130]"])))

(defn- chart-panel-classes
  [mobile-surface overlay-open?]
  (into [(if (= mobile-surface :chart) "flex" "hidden")
         "group/chart-panel"
         "bg-base-100"
         "flex-col"
         "min-h-0"
         "min-w-0"
         "trade-below-market-bar"]
        (concat
         (if overlay-open?
           ["relative" "z-[159]" "overflow-visible"]
           ["overflow-hidden" "lg:overflow-clip"])
         ["lg:flex"
          "lg:row-start-1"
          "lg:col-start-1"
          "lg:border-r"
          "lg:border-base-300"])))

(defn- orderbook-panel-classes
  [mobile-orderbook-surface?]
  (into [(if mobile-orderbook-surface? "block" "hidden")
         "bg-base-100"
         "w-full"
         "h-[320px]"
         "min-h-[320px]"
         "overflow-hidden"]
        ["sm:h-[360px]"
         "sm:min-h-[360px]"
         "lg:block"
         "lg:h-full"
         "lg:min-h-0"
         "trade-book-below-market-bar"
         "lg:col-start-2"
         "lg:row-start-2"
         "lg:border-l"
         "lg:border-t"
         "lg:border-base-300"
         "xl:col-start-2"
         "xl:row-start-1"
         "xl:border-l-0"
         "xl:border-t-0"]))

(defn- order-entry-panel-classes
  [mobile-surface]
  (into [(if (= mobile-surface :ticket) "flex" "hidden")
         "bg-base-100"
         "overflow-visible"
         "flex-col"
         "min-h-0"]
        ["lg:flex"
         "lg:overflow-x-hidden"
         "lg:overflow-y-auto"
         "lg:[scrollbar-width:thin]"
         "lg:col-start-2"
         "lg:row-start-1"
         "lg:border-l"
         "lg:border-base-300"
         "xl:col-start-3"
         "xl:row-start-1"
         "xl:row-span-2"]))

(def ^:private outcome-sheet-classes
  "Outcome markets on a phone open the ticket as a bottom sheet over the chart:
   a full-screen layer whose backdrop and sheet the shell renders."
  ["fixed" "inset-0" "z-[300]" "flex" "flex-col" "justify-end" "lg:hidden"])

(defn- account-panel-classes
  [mobile-surface mobile-market-surface?]
  (into [(if (= mobile-surface :account)
           "hidden"
           (if mobile-market-surface? "flex" "hidden"))
         "bg-base-100"
         "border-t"
         "border-base-300"
         "flex-col"
         "min-h-0"
         "overflow-hidden"]
        ["lg:flex"
         "lg:col-start-1"
         "lg:row-start-2"
         "lg:h-full"
         "xl:col-start-1"
         "xl:col-span-2"]))

(defn- mobile-account-summary-classes
  []
  ["absolute"
   "inset-0"
   "z-20"
   "bg-base-100"
   "border-t"
   "border-base-300"
   "flex"
   "flex-col"
   "min-h-0"
   "lg:hidden"])

(defn trade-layout
  ([desktop-layout? mobile-surface funding-tooltip-open?]
   (trade-layout desktop-layout? mobile-surface funding-tooltip-open? nil))
  ([desktop-layout? mobile-surface funding-tooltip-open? {:keys [outcome-market? asset-selector-open? chart-menu-open? movable-panes risk-detail?]}]
   (let [
         outcome-sheet? (and (not desktop-layout?) (true? outcome-market?) (= :ticket mobile-surface))
         base-surface (if outcome-sheet? :chart mobile-surface)
         mobile-market-surface? (contains? trade-layout-actions/market-mobile-surfaces
                                           base-surface)
         mobile-account-surface? (= mobile-surface :account)
         mobile-orderbook-surface? (contains? #{:orderbook :trades} base-surface)]
     {:desktop-layout? desktop-layout?
      :mobile-market-surface? mobile-market-surface?
      :mobile-account-surface? mobile-account-surface?
      :mobile-orderbook-surface? mobile-orderbook-surface?
      :outcome-market? (boolean outcome-market?)
      :outcome-sheet? outcome-sheet?
      :outcome-bar? (and (not desktop-layout?) (true? outcome-market?) mobile-market-surface?
                         (not outcome-sheet?))
      :chart-panel-visible? (or desktop-layout? (= base-surface :chart))
      :orderbook-panel-visible? (or desktop-layout? mobile-orderbook-surface?)
      :order-entry-panel-visible? (or desktop-layout? (= mobile-surface :ticket))
      :account-panel-visible? (or desktop-layout? mobile-market-surface?)
      :mobile-account-summary-visible? (and (not desktop-layout?)
                                            mobile-account-surface?)
      :show-mobile-active-asset? (and (not desktop-layout?)
                                      (not mobile-account-surface?))
      :show-equity-surface? (or desktop-layout?
                                mobile-account-surface?)
      :movable-panes (when desktop-layout? movable-panes)
      :grid-style (merge (desktop-trade-grid-style desktop-layout?)
                         (when (and desktop-layout? risk-detail?)
                           {:--trade-account-default-height risk-detail-account-panel-height
                            :--trade-account-panel-height risk-detail-account-panel-height})
                         (when desktop-layout?
                           (pane-layout/grid-style (:geometry movable-panes) (:panes movable-panes))))
      :mobile-active-asset-strip-classes (mobile-active-asset-strip-classes funding-tooltip-open?
                                                                            mobile-account-surface?)
      :mobile-surface-tabs-classes (mobile-surface-tabs-classes mobile-account-surface?)
      :desktop-active-asset-shell-classes (desktop-active-asset-shell-classes
                                           (or funding-tooltip-open?
                                               (and desktop-layout?
                                                    (or (true? asset-selector-open?)
                                                        (true? chart-menu-open?)))))
      :chart-menu-open? (and desktop-layout? (true? chart-menu-open?))
      :chart-panel-classes (chart-panel-classes base-surface
                                                (if desktop-layout?
                                                  (true? chart-menu-open?)
                                                  funding-tooltip-open?))
      :orderbook-panel-classes (orderbook-panel-classes mobile-orderbook-surface?)
      :order-entry-panel-classes (if outcome-sheet?
                                   outcome-sheet-classes
                                   (order-entry-panel-classes mobile-surface))
      :account-panel-classes (account-panel-classes base-surface mobile-market-surface?)
      :mobile-account-summary-classes (mobile-account-summary-classes)})))

(defn- chart-menu-open?
  [{:keys [chart-options]}]
  (boolean (some #(true? (get chart-options %))
                 [:timeframes-dropdown-visible
                  :chart-type-dropdown-visible
                  :indicators-dropdown-visible])))

(defn- movable-panes
  [state viewport-width]
  (let [{:keys [panes pane-menu pane-preview]} (:trade-ui state)
        geometry (pane-layout/window-geometry state viewport-width)]
    {:geometry geometry
     :wide? (pane-layout/wide? geometry)
     :panes panes
     :menu pane-menu
     :modes (merge (pane-layout/modes geometry panes) pane-preview)}))

(defn trade-layout-state
  [state viewport-width funding-tooltip-open?]
  (let [desktop-layout* (desktop-layout? viewport-width)
        mobile-surface (normalize-mobile-surface state)]
    (assoc (trade-layout desktop-layout* mobile-surface funding-tooltip-open?
                         {:outcome-market? (= :outcome (get-in state [:active-market :market-type]))
                          :asset-selector-open? (= :asset-selector
                                                   (get-in state [:asset-selector :visible-dropdown]))
                          :chart-menu-open? (chart-menu-open? state)
                          :movable-panes (movable-panes state viewport-width)
                          :risk-detail? (risk/detail-open? state)})
           :mobile-surface mobile-surface)))
