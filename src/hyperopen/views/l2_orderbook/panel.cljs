(ns hyperopen.views.l2-orderbook.panel
  (:require [hyperopen.orderbook.price-aggregation :as price-agg]
            [hyperopen.views.l2-orderbook.depth :refer [column-headers
                                                         mobile-split-column-headers
                                                         mobile-split-order-row
                                                         order-row
                                                         spread-row]]
            [hyperopen.views.l2-orderbook.model :refer [desktop-orderbook-layout?
                                                         infer-market-type
                                                         normalize-size-unit
                                                         render-snapshot
                                                         resolve-base-symbol
                                                         resolve-quote-symbol
                                                         resolve-reference-price]]
            [hyperopen.views.l2-orderbook.net-size :as net]
            [hyperopen.views.l2-orderbook.outcome-cents :as outcome-cents]
            [hyperopen.views.l2-orderbook.own-orders :as own-orders]
            [hyperopen.views.l2-orderbook.readout :as readout]
            [hyperopen.views.l2-orderbook.tabs :refer [orderbook-header]]
            [hyperopen.websocket.orderbook-policy :as orderbook-policy]
            [hyperopen.views.websocket-freshness :as ws-freshness]))

(defn- precision-controls
  [coin market orderbook-ui best-bid best-ask]
  (let [selected-mode (get (:price-aggregation-by-coin orderbook-ui) coin :full)
        dollar-options (price-agg/build-options
                        {:market-type (infer-market-type coin market)
                         :sz-decimals (:szDecimals market)
                         :reference-price (resolve-reference-price best-bid best-ask market)})
        dollar-selected-option (price-agg/option-for-mode dollar-options selected-mode)
        cents (outcome-cents/context coin market dollar-selected-option)]
    {:selected-mode selected-mode
     :cents cents
     :price-options (outcome-cents/relabel-options cents dollar-options)
     :selected-option (cond-> dollar-selected-option
                        cents outcome-cents/relabel-option)}))

(defn l2-orderbook-panel
  ([coin market orderbook-data orderbook-ui]
   (l2-orderbook-panel coin market orderbook-data orderbook-ui nil))
  ([coin market orderbook-data orderbook-ui websocket-health]
   (l2-orderbook-panel coin market orderbook-data orderbook-ui websocket-health true))
  ([coin market orderbook-data orderbook-ui websocket-health show-freshness-cue?]
   (l2-orderbook-panel coin market orderbook-data orderbook-ui websocket-health show-freshness-cue? nil))
  ([coin market orderbook-data orderbook-ui websocket-health show-freshness-cue? layout]
   (l2-orderbook-panel coin market orderbook-data orderbook-ui websocket-health show-freshness-cue? layout true))
  ([coin market orderbook-data orderbook-ui websocket-health show-freshness-cue? layout animate-orderbook?]
   (l2-orderbook-panel coin market orderbook-data orderbook-ui websocket-health show-freshness-cue? layout animate-orderbook? nil))
  ([coin market orderbook-data orderbook-ui websocket-health show-freshness-cue? layout animate-orderbook? extras]
   (let [{:keys [open-orders impact]} extras
         size-unit (normalize-size-unit (:size-unit orderbook-ui))
         size-unit-dropdown-visible? (boolean (:size-unit-dropdown-visible? orderbook-ui))
         price-dropdown-visible? (boolean (:price-aggregation-dropdown-visible? orderbook-ui))
         base-symbol (resolve-base-symbol coin market)
         quote-symbol (resolve-quote-symbol coin market)
         selected-size-symbol (if (= size-unit :quote) quote-symbol base-symbol)
         desktop-layout? (desktop-orderbook-layout? layout)
         visible-branch (if desktop-layout? :desktop :mobile)
         snapshot (render-snapshot orderbook-data visible-branch)
         {:keys [selected-mode cents price-options selected-option]}
         (precision-controls coin market orderbook-ui (:best-bid snapshot) (:best-ask snapshot))
         desktop-asks (outcome-cents/relabel-rows cents (:desktop-asks snapshot))
         desktop-bids (outcome-cents/relabel-rows cents (:desktop-bids snapshot))
         mobile-pairs (outcome-cents/relabel-pairs cents (:mobile-pairs snapshot))
         spread (outcome-cents/relabel-spread cents (:spread snapshot))
         freshness-cue (when (or show-freshness-cue? (:net-size? orderbook-ui))
                         (ws-freshness/surface-cue websocket-health
                                                   {:topic "l2Book"
                                                    :selector {:coin coin}
                                                    :live-prefix "Updated"}))
         depth-dimmed? (boolean (and freshness-cue (:delayed? freshness-cue)))
         net-ctx (net/context orderbook-ui coin selected-mode snapshot size-unit
                              (#{:delayed :reconnecting :offline :rejected} (:status freshness-cue)))
         own-sizes (when (seq open-orders)
                     (own-orders/own-order-sizes open-orders
                                                 (or desktop-bids (keep :bid mobile-pairs))
                                                 (or desktop-asks (keep :ask mobile-pairs))
                                                 (not= :full selected-mode)))
         level-own-size (fn [side level]
                          (when-let [size (and level (get-in own-sizes [side (:px level)]))]
                            (str (orderbook-policy/format-total size :decimals 8) " " base-symbol)))
         hover-level (when desktop-layout? (:hover-level orderbook-ui))
         best-first {:ask (some-> desktop-asks rseq vec) :bid desktop-bids}
         hovered-row (when-let [depth (:depth hover-level)]
                       (get (get best-first (:side hover-level)) depth))
         readout-data (readout/readout orderbook-data hovered-row)
         in-readout? (fn [row depth]
                       (and readout-data
                            (= (:side row) (:side hover-level))
                            (<= depth (:depth hover-level))))
         impact-side (case (:side impact) :buy :ask :sell :bid nil)
         row-opts (fn [side-key row depth]
                    (let [hovered? (and readout-data
                                        (= (:side row) (:side hover-level))
                                        (= depth (:depth hover-level)))]
                      {:depth depth
                       :net-size (net/level net-ctx row)
                       :own-size (level-own-size side-key row)
                       :sweep-fill (when (= impact-side (:side row))
                                     (get-in impact [:fill-fraction-by-px (:px row)]))
                       :in-readout? (in-readout? row depth)
                       :readout (when hovered?
                                  (readout/readout-card readout-data
                                                        (:side row)
                                                        (cond-> (or (get-in row [:display :price]) (:px row))
                                                          cents (str "¢"))
                                                        (or (:price-decimals snapshot) 2)
                                                        base-symbol
                                                        {:net-detail (net/details net-ctx row selected-size-symbol)
                                                         :format-avg-price (when cents
                                                                             #(outcome-cents/avg-price-text cents %))}))}))]
     [:div {:class ["bg-base-100" "border" "border-base-300" "rounded-none" "overflow-hidden" "h-full" "flex" "flex-col" "num" "orderbook-panel-aligned"]}
      (orderbook-header selected-option
                        price-options
                        price-dropdown-visible?
                        base-symbol
                        quote-symbol
                        size-unit
                        size-unit-dropdown-visible?
                        show-freshness-cue?
                        freshness-cue orderbook-ui)

      (if desktop-layout?
        [:div {:class ["hidden" "flex-1" "min-h-0" "flex-col" "lg:flex"]
               :data-role "orderbook-desktop-panel"}
         (column-headers selected-size-symbol (when cents "Price ¢") net-ctx)
         [:div {:class (cond-> ["flex-1" "min-h-0" "flex" "flex-col"]
                         depth-dimmed? (conj "opacity-90"))
                :data-role "orderbook-depth-body"
                :on {:mouseleave [[:actions/clear-orderbook-hover-level]]}}
          [:div {:class ["flex-1" "min-h-0" "overflow-hidden" "flex" "flex-col" "gap-0.5" "justify-end"]
                 :data-role "orderbook-asks-pane"}
           (let [ask-count (count desktop-asks)]
             (map-indexed (fn [idx ask]
                            (order-row ask size-unit animate-orderbook?
                                       (row-opts :asks ask (- ask-count 1 idx))))
                          desktop-asks))]
          (when spread
            (spread-row spread))
          [:div {:class ["flex-1" "min-h-0" "overflow-hidden" "flex" "flex-col" "gap-0.5"]
                 :data-role "orderbook-bids-pane"}
           (map-indexed (fn [depth bid]
                          (order-row bid size-unit animate-orderbook? (row-opts :bids bid depth)))
                        desktop-bids)]]]
        [:div {:class (cond-> ["flex" "flex-1" "min-h-0" "flex-col" "lg:hidden"]
                        depth-dimmed? (conj "opacity-90"))
               :data-role "orderbook-mobile-split-panel"}
         (mobile-split-column-headers selected-size-symbol (when cents "¢"))
         [:div {:class ["flex-1" "min-h-0" "overflow-hidden" "bg-base-100"]
                :data-role "orderbook-mobile-split-body"}
          (for [split-row mobile-pairs]
            ^{:key (:row-key split-row)}
            (mobile-split-order-row split-row
                                    size-unit
                                    animate-orderbook?
                                    (net/level net-ctx (:bid split-row))
                                    (net/level net-ctx (:ask split-row))
                                    (level-own-size :bids (:bid split-row))
                                    (level-own-size :asks (:ask split-row))))]])])))

(defn empty-orderbook []
  [:div {:class ["flex" "flex-col" "items-center" "justify-center" "p-8" "text-center" "bg-base-100" "rounded-none" "border" "border-base-300" "h-full"]}
   [:div.text-gray-400.mb-4
    [:svg.w-12.h-12.mx-auto {:fill "none" :stroke "currentColor" :viewBox "0 0 24 24"}
     [:path {:stroke-linecap "round" :stroke-linejoin "round" :stroke-width 2 :d "M9 19v-6a2 2 0 00-2-2H5a2 2 0 00-2 2v6a2 2 0 002 2h2a2 2 0 002-2zm0 0V9a2 2 0 012-2h2a2 2 0 012 2v10m-6 0a2 2 0 002 2h2a2 2 0 002-2m0 0V5a2 2 0 012-2h2a2 2 0 012 2v14a2 2 0 01-2 2h-2a2 2 0 01-2-2z"}]]]
   [:h3.text-lg.font-medium.text-gray-300 "No Order Book Data"]
   [:p.text-sm.text-gray-500 "Subscribe to an asset to see its order book"]])

(def ^:private loading-spinner
  [:div.animate-spin.rounded-full.h-8.w-8.border-b-2.border-blue-500])

(defn loading-orderbook
  "The wait for the first book. With a market whose price is known it keeps the
   book's header, so a grouping that does not load can still be changed."
  ([]
   [:div {:class ["flex" "items-center" "justify-center" "p-8" "bg-base-100" "rounded-none" "border" "border-base-300" "h-full"]}
    loading-spinner])
  ([coin market orderbook-ui]
   (if-not (number? (orderbook-policy/parse-number (:mark market)))
     (loading-orderbook)
     (let [{:keys [selected-option price-options]} (precision-controls coin market orderbook-ui nil nil)]
       [:div {:class ["bg-base-100" "border" "border-base-300" "rounded-none" "overflow-hidden" "h-full" "flex" "flex-col" "num"]
              :data-role "orderbook-loading"}
        (orderbook-header selected-option
                          price-options
                          (boolean (:price-aggregation-dropdown-visible? orderbook-ui))
                          (resolve-base-symbol coin market)
                          (resolve-quote-symbol coin market)
                          (normalize-size-unit (:size-unit orderbook-ui))
                          (boolean (:size-unit-dropdown-visible? orderbook-ui))
                          false
                          nil
                          orderbook-ui)
        [:div {:class ["flex" "flex-1" "min-h-0" "items-center" "justify-center" "p-8"]}
         loading-spinner]]))))
