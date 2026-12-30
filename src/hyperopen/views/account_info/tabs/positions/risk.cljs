(ns hyperopen.views.account-info.tabs.positions.risk
  (:require [hyperopen.config :as config]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.hip3 :as hip3]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.views.account-info.risk-detail :as detail]
            [hyperopen.views.account-info.risk-format :as f]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.tabs.positions.desktop :as desktop]
            [hyperopen.views.account-info.tabs.positions.layout :as layout]
            [hyperopen.views.account-info.tabs.positions.mobile :as mobile]
            [hyperopen.views.ui.hint-tooltip :as hint]))

(defn join-row [ui {:keys [position dex-label row-key size-num] :as row}]
  (let [coin (:coin position)
        native? (and (nil? dex-label) (trade/native? coin))
        named (when (not native?)
                (hip3/position-coin coin dex-label))
        data (get-in ui [:analytics :rows (or named coin)])
        verified (when (and (or native? named)
                            (= (trade/decimal (:entryPx position)) (:reported-entry data))
                            (or (nil? (:q data))
                                (and size-num (< (abs (- size-num (:q data))) 1e-9)))) data)
        expanded (:expanded-risk ui)
        id (or named coin (str row-key "|" (:side row)))
        key (or (:key verified)
                (when (and (vector? expanded) (= id (get expanded 3))) expanded)
                id)
        opening? (= expanded key)
        supported? (boolean (or native? named))
        loading? (and opening? supported?)]
    (assoc row :analytics (or (when (and verified (not (and opening? (:cached? verified))))
                                (cond-> verified
                                  (and opening? (:watching? verified))
                                  (assoc :pricing? true :forecasting? (nil? (:annual verified)))))
                              {:unsupported? (not supported?)
                               :quote (when named (or (:quote position) "quote units"))
                               :idle? (not opening?) :loading? loading? :forecasting? loading?})
           :analytics-key key)))

(defn- columns []
  (cond-> [[:coin "Coin"] [:age "Age"] [:gross "Trade P&L"] [:mae "MAE"] [:mfe "MFE"] [:giveback "Giveback"]]
    config/MARKET_VOLATILITY (conj [:risk "1h Risk"])))

(def ^:private hints
  {:gross ["Trade P&L" "Profit or loss since the position opened, including any partial closes. Fees and funding are not included."]
   :mae ["Maximum adverse excursion" "The worst Trade P&L in the price history available. $0.00 means it never went below breakeven in that time."]
   :mfe ["Maximum favorable excursion" "The best Trade P&L in the price history available. $0.00 means it never reached a profit in that time."]
   :giveback ["Giveback" "How far Trade P&L has dropped from its best point. The percentage is the share of that peak given back, so above 100% means a profit has turned into a loss."]
   :risk ["1-hour risk" "How much this position could typically gain or lose in an hour at its current size. It is one standard deviation, based on recent hourly prices, so larger moves do happen."]})

(defn- column-hint [id [title body]]
  [:span {:class ["absolute" "right-0" "top-0"]}
   [:span {:id id :class ["fixed" "hidden" "lg:group-hover/hint:block" "lg:group-focus-visible/hint:block"]}
    (update-in (hint/hint-span [:span [:span {:class ["block" "font-semibold"]} title] body] :top-end)
               [1 :class] conj "group-focus-visible/hint:opacity-100")]])

(def grid
  (if config/MARKET_VOLATILITY
    "lg:grid-cols-[minmax(190px,1.6fr)_0.8fr_1fr_1fr_1fr_1.5fr_0.9fr]"
    "lg:grid-cols-[minmax(190px,1.6fr)_0.8fr_1fr_1fr_1fr_1.5fr]"))

(defn- header [sort-state]
  [:div {:class ["flex" "lg:grid" grid "gap-3" "px-3" "lg:pl-1.5" "py-0.5" "text-xs" "text-trading-text-secondary"
                 "lg:min-w-[910px]" "sticky" "top-0" "bg-base-200" "z-10" "lg:hover:z-[70]" "lg:focus-within:z-[70]"
                 "max-lg:overflow-x-auto" "scrollbar-hide"]}
   [:span {:class ["lg:hidden" "py-1.5" "font-semibold" "text-trading-text"]} "Sort"]
   (for [[k label] (columns)]
     (let [active? (= k (:column sort-state :giveback))
           hint-id (when (hints k) (str "risk-column-" (name k)))]
       [:button {:type "button" :aria-describedby hint-id
                 :class [(if (= k :coin) "text-left" "text-right") "whitespace-nowrap" "group/hint" "relative"
                         "min-w-6" "py-1.5" (when (= k :coin) "lg:pl-1.5")
                         (when (#{:coin :mae :mfe} k) "max-lg:hidden")
                         "hover:text-ho-accent" (when active? "text-trading-text")]
                 :aria-label (str "Sort by " label)
                 :on {:click [[:actions/position-risk :sort k]]}}
        [:span {:class [(when hint-id "lg:border-b") "border-dashed" "border-gray-600"]} label]
        (when active? (if (= :asc (:direction sort-state)) " ↑" " ↓"))
        (when hint-id (column-hint hint-id (hints k)))]))])

(defn- identity-cell [{:keys [position coin-label dex-label side analytics size-display]} expanded? toggle ui]
  [:div {:class ["flex" "items-center" "gap-1" "min-w-0"]}
   [:button {:class ["p-1.5" "text-trading-text-secondary" "hover:text-ho-accent"]
             :type "button" :aria-expanded expanded? :aria-label (str coin-label " position details")
             :on {:click toggle}}
    [:svg {:viewBox "0 0 16 16" :class ["h-4" "w-4" "transition-transform" (when expanded? "rotate-90")]
           :fill "none" :stroke "currentColor" :stroke-width 1.6}
     [:path {:d "M6 3l5 5-5 5" :stroke-linecap "round" :stroke-linejoin "round"}]]]
   [:div {:class ["min-w-0"]}
    [:div {:class ["flex" "items-baseline" "gap-1.5" "whitespace-nowrap"]}
     (shared/coin-select-control (:coin position) coin-label
                                 {:click-actions (desktop/position-coin-click-actions (:coin position) ui)
                                  :extra-classes ["font-semibold" "hover:text-ho-accent"]})
     [:span {:class ["text-xs" (shared/position-side-tone-class side)]}
      (str (if (= side :long) "Long" "Short")
           (when-let [v (get-in position [:leverage :value])] (str " " v "×")))]
     (when dex-label [:span dex-label])]
    [:div {:class ["text-xs" "mt-0.5" "text-trading-text-secondary" "leading-4"]
           :title (f/quality analytics)}
     (if (:idle? analytics) size-display (f/quality analytics))]]])

(defn- amount [money value]
  [:span {:class ["num" "font-medium" "whitespace-nowrap" (f/tone value)]} (money value)])

(defn- actions [{:keys [row-data margin-editable?]}]
  [:div {:class ["px-4" "py-2" "flex" "items-center" "gap-5" "border-t" "border-base-300" "text-xs"]}
   (for [[label action] (cond-> [["Reduce" :actions/open-position-reduce-popover]
                                 ["TP/SL" :actions/open-position-tpsl-modal]]
                          margin-editable? (conj ["Margin" :actions/open-position-margin-modal]))]
     [:button {:type "button" :class ["text-ho-accent" "py-1" "hover:underline"]
               :on {:click [[action row-data (if (layout/phone-overlay-trigger?)
                                               (layout/mobile-position-overlay-anchor)
                                               :event.currentTarget/bounds)]]}}
      label])])

(defn- book-row [{:keys [analytics analytics-key] :as row} ui]
  (let [{:keys [age opened-at gross risk origin observed loading? pricing? forecasting?]} analytics
        {:keys [mae mfe giveback giveback-pct]} (or observed analytics)
        prices? (or loading? pricing?)
        excursion #(if prices? (f/placeholder "w-16") %)
        money (f/formatter (:quote analytics))
        expanded? (= analytics-key (:expanded-risk ui))
        toggle [[:actions/position-risk :expand analytics-key]]]
    [:div {:class ["grid" grid "grid-cols-[minmax(0,1fr)_auto_auto]" "items-center" "gap-3" "pr-3" "pl-1.5"
                   "lg:min-w-[910px]" "py-2" "text-sm" "border-b" "border-base-300/60" "transition-colors"
                   (if expanded? "bg-ho-accent/10" "hover:bg-base-200")]
           :data-role "position-risk-row" :replicant/key (:row-key row)}
     (identity-cell row expanded? toggle ui)
     (if (:idle? analytics)
       [:span]
       [:button {:type "button" :on {:click toggle} :class ["text-right" "num" "text-xs" "whitespace-nowrap"]
                 :title (f/utc opened-at)} (if loading? (f/placeholder "w-12") (f/duration age))])
     [:button {:type "button" :on {:click toggle} :class ["text-right"]}
      (if (:idle? analytics)
        [:span {:class ["inline-flex" "flex-col" "items-end"]}
         [:span {:class ["text-xs" "text-trading-text-secondary"]} "Open P&L"]
         (amount money (:pnl-num row))]
        [:span
         [:span {:class ["block" "lg:hidden" "text-xs" "text-trading-text-secondary"]} "Trade P&L"]
         (if loading? (f/placeholder "w-16") (amount money gross))])]
     (if (:idle? analytics)
       [:button {:type "button" :on {:click toggle}
                 :class ["hidden" "lg:block" "col-start-4" "col-end-[-1]" "text-right" "text-xs"
                         "py-2" "text-ho-accent" "hover:underline"]
                 :aria-label (str "View risk for " (:coin-label row))}
        "View risk"]
       [:div {:class ["contents"]
              :title (when observed (str "Observed since " (f/utc (:coverage-start analytics)) " · excludes missing prices"))}
        [:div {:class ["hidden" "lg:block" "text-right"]} (excursion (amount money mae))]
        [:div {:class ["hidden" "lg:block" "text-right"]} (excursion (amount money mfe))]
        [:div {:class ["hidden" "lg:block" "text-right" "num" "whitespace-nowrap"]}
         (excursion (money giveback false))
         (when giveback
           [:span {:class ["text-trading-text-secondary" "ml-1.5" "text-xs"]
                   :title "Percentage requires a peak above 0.05% of exposure at that peak."}
            (f/percent giveback-pct)])]
        (when config/MARKET_VOLATILITY
          [:div {:class ["hidden" "lg:block" "text-right" "num"]
                 :title (when origin (str "EWMA from " (f/clock origin)))}
           (if forecasting? (f/placeholder "w-14") (money risk false))])])]))

(defn book [rows ui tpsl reduce-popover margin visible-keys]
  (let [selected (some #(when (= (:analytics-key %) (:expanded-risk ui)) %) rows)
        data (get-in ui [:analytics :detail])
        visible (controls/sort-rows rows (:risk-sort ui))]
    [:div {:class ["h-full" "min-h-0" "overflow-auto" "scrollbar-hide" "pb-24" "lg:pb-2"]
           :data-role "position-risk-book"}
     (header (:risk-sort ui))
     (when selected (book-row selected ui))
     (when selected
       [:div {:replicant/key [:details (:row-key selected)]
              :replicant/on-render (fn [{:keys [replicant/node replicant/life-cycle]}]
                                     (when (and (= life-cycle :replicant.life-cycle/mount) node)
                                       (set! (.-scrollTop (.-parentElement node)) 0)))
              :class ["lg:sticky" "lg:left-0" "min-w-0" "w-full" "max-lg:fixed" "max-lg:inset-0"
                      "max-lg:z-[150]" "max-lg:flex" "max-lg:items-end" "max-lg:bg-black/55"
                      "max-lg:pb-[calc(3rem+env(safe-area-inset-bottom))]"]}
        [:button {:type "button" :class ["lg:hidden" "absolute" "inset-0"]
                  :aria-label "Dismiss position details"
                  :on {:click [[:actions/position-risk :expand nil]]}}]
        [:div {:class ["relative" "w-full" "bg-base-100" "max-lg:max-h-[82dvh]" "max-lg:overflow-auto"
                       "max-lg:rounded-t-2xl" "scrollbar-hide" "max-lg:border-t" "border-base-300"]}
        (detail/panel (if (and data (= (:key data) (:analytics-key selected)))
                        (assoc selected :analytics data) selected) ui)
        (when-not (:read-only? ui) (actions selected))]])
     [:div (for [row visible :when (not= (:row-key selected) (:row-key row))]
             (book-row row ui))]
     (mobile/position-overlay-outlet visible-keys tpsl reduce-popover margin (:read-only? ui) (:margin-rec ui))]))
