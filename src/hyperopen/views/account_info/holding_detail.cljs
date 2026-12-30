(ns hyperopen.views.account-info.holding-detail
  (:require [clojure.string :as str]
            [hyperopen.config :as config]
            [hyperopen.position-risk.spot :as spot]
            [hyperopen.views.account-info.risk-chart :as chart]
            [hyperopen.views.account-info.risk-detail :as detail]
            [hyperopen.views.account-info.risk-format :as f]
            [hyperopen.views.account-info.shared :as shared]))

(defn eligible? [{:keys [key location selection-coin total-balance]}]
  (and config/POSITION_RISK (not= :hyperevm location)
       (str/starts-with? (str key) "spot-")
       (spot/eligible? selection-coin total-balance)))

(defn button [{:keys [selection-coin] :as row} mobile?]
  (when (eligible? row)
    [:button {:type "button" :data-role "spot-analytics-trigger"
              :aria-label (str selection-coin " holding analytics") :title "Holding analytics"
              :class ["inline-flex" "items-center" "shrink-0" "gap-1.5" "rounded" "text-xs"
                      "hover:bg-ho-accent/10" "hover:text-ho-accent"
                      (if mobile? "py-2" "p-1")
                      (if mobile? "text-ho-accent" "text-trading-text-secondary")]
              :on {:click [[:actions/position-risk :holding selection-coin]]}}
     [:svg {:viewBox "0 0 16 16" :aria-hidden true :class ["w-4" "h-4"] :fill "none" :stroke "currentColor"
            :stroke-linecap "round" :stroke-linejoin "round" :stroke-width 1.4}
      [:path {:d "M1.5 2v11.5h13M4 10l3-4 3 2.5 4-6"}]]
     (when mobile? "Holding analytics")]))

(defn- coverage [data]
  (cond
    (or (:loading? data) (:pricing? data)) nil
    (:failed? data) "Your transactions couldn’t be loaded. Trying again automatically."
    (:reason data) (:reason data)
    (nil? data) "Showing the balance snapshot until a matching spot market is available."
    (not (:key data)) "A continuous transaction history is needed to verify the first purchase."
    (= :partial (:coverage data))
    (if-let [from (:coverage-start data)]
      (str "Observed since " (f/utc from) ". Price gaps limit lifetime figures.")
      "Price history is incomplete. Only observed results are shown.")))

(defn- metrics [{:keys [reported-basis total-balance usdc-value pnl-value]} data ui]
  (let [{:keys [key age opened-at entry realized unrealized coverage underwater-ms observed-ms
                fee-totals annual risk quote forecast-reason]} data
        {:keys [mae mfe]} (or (:observed data) data)
        money (f/formatter quote)
        dollar-risk (if (= quote "USDC") risk
                        (when (and risk (pos? usdc-value) (pos? (:hourly-variance data)))
                          (* usdc-value (js/Math.sqrt (:hourly-variance data)))))
        after-prices #(if (:pricing? data) (f/placeholder "w-14") %)
        partial? (= :partial coverage)]
    [:div {:class ["min-w-0" "lg:border-l" "lg:border-base-300" "lg:pl-4"]}
     [:div {:title (f/utc opened-at)} (detail/line "Holding time" (f/duration age))]
     (if key
       [:div
        (detail/line "Cost basis" (money (* entry total-balance) false))
        (detail/line "Average cost" (f/price quote entry))
        (detail/line "Realized" (money realized))]
       (detail/line "Reported cost basis" (f/money reported-basis false)))
     (detail/line "Unrealized" (if (or key unrealized) (money unrealized) (f/money pnl-value)))
     (when key
       [:div {:class ["mt-1" "pt-1" "border-t" "border-base-300"]}
        (detail/line (if partial? "Worst observed · MAE" "MAE") (after-prices (money mae)))
        (detail/line (if partial? "Best observed · MFE" "MFE") (after-prices (money mfe)))
        (detail/line "Time underwater" (after-prices (f/duration (when (pos? observed-ms) underwater-ms))))
        (when partial? (detail/line "Time observed" (f/duration observed-ms)))
        (for [[token amount] (sort-by first fee-totals)]
          (detail/line "Fees / rebates included" ((f/formatter token) (- amount))))])
     (when config/MARKET_VOLATILITY
       [:div {:class ["border-t" "border-base-300" "my-1" "py-1"]}
        (detail/line "1h Risk" (cond (:forecasting? data) (f/placeholder "w-14")
                                      dollar-risk (f/money dollar-risk false)
                                      :else (money risk false)))
        (when annual (detail/line "EWMA · annualized" (f/percent annual)))
        (when (and (not risk) forecast-reason)
          [:p {:class ["text-trading-text-secondary"]} forecast-reason])])
     (detail/review data ui)]))

(defn panel [{:keys [selection-coin total-balance amount-decimals pnl-value] :as row} ui]
  (let [holding (get-in ui [:analytics :holding])
        data (when (and (= selection-coin (:base holding))
                        (< (abs (- total-balance (:q holding))) 1e-9)) holding)
        {:keys [key gross mark quote observed]} data
        {:keys [giveback giveback-pct]} (or observed data)
        money (f/formatter quote)
        reported? (and (not key) (number? pnl-value) (nil? (:unrealized data)))
        value (if key gross (if reported? pnl-value (:unrealized data)))]
    [:div {:class ["h-full" "min-h-0" "max-lg:fixed" "max-lg:inset-0" "max-lg:z-[150]"
                   "max-lg:bg-black/55" "max-lg:flex" "max-lg:items-end"
                   "max-lg:pb-[calc(3rem+env(safe-area-inset-bottom))]"]}
     [:button {:type "button" :aria-label "Dismiss holding details"
               :class ["lg:hidden" "absolute" "inset-0"]
               :on {:click [[:actions/position-risk :holding nil]]}}]
     [:section {:data-role "spot-analytics" :aria-label (str selection-coin " holding analytics")
                :class ["relative" "w-full" "bg-base-200" "lg:h-full" "max-lg:max-h-[82dvh]"
                        "max-lg:rounded-t-2xl" "max-lg:border-t" "border-base-300" "min-h-0"
                        "overflow-auto" "scrollbar-hide" "text-xs" "text-trading-text" "px-3" "pb-4" "lg:px-4"]}
      [:div {:class ["sticky" "top-0" "z-10" "bg-base-200" "flex" "items-center" "justify-between" "gap-2" "py-2"]}
       [:button {:type "button" :aria-label "Back to balances" :class ["text-ho-accent" "py-1" "hover:underline"]
                 :on {:click [[:actions/position-risk :holding nil]]}} "‹  Balances"]
       [:span {:class ["text-trading-text-secondary"]}
        (cond key (f/quality data) (:loading? data) "Checking history…" :else "Current balance")]]
      [:div {:class ["grid" "gap-4" "lg:grid-cols-[minmax(0,1fr)_18rem]"]}
       [:div {:class ["min-w-0" "space-y-1.5"]}
        [:h3 {:class ["text-sm" "font-semibold"]}
         (str selection-coin (if key " · Holding P&L" " · Unrealized P&L"))]
        [:div {:class ["flex" "items-baseline" "gap-3" "flex-wrap"]}
         [:strong {:class ["text-xl" "num" (f/tone value)]} ((if reported? f/money money) value)]
         (when giveback
           [:span {:class ["text-trading-text-secondary"]}
            (str (money giveback false) (if observed " back from observed peak" " back from peak")
                 (when giveback-pct (str " (" (f/percent giveback-pct) ")")))])]
        (when-let [note (coverage data)]
          [:p {:class ["leading-5" "text-trading-text-secondary"]} note])
        (when (:stale? data)
          [:p {:class ["text-amber-300"]} "Waiting for a fresh mark."
           (when reported? " Showing the balance snapshot.")])
        (if (or (:loading? data) (:pricing? data))
          (detail/loading-chart data)
          (when key (chart/chart data (:inspected-risk ui))))
        [:p {:class ["border-t" "border-base-300" "pt-2" "num"]}
         (str (shared/format-balance-amount total-balance amount-decimals) " " selection-coin
              (when mark (str " · Mark " (f/price quote mark))))]
        [:details {:class ["leading-5" "text-trading-text-secondary"]}
         [:summary {:class ["cursor-pointer" "text-ho-accent"]} "How to read these numbers"]
         (when key (detail/explanation data))
         [:p "Cost basis uses the weighted average of purchases since the last zero balance, including trading fees. Sales realize P&L. Outgoing transfers remove their share of cost without counting as sales."]
         [:p "Holding P&L combines realized and unrealized results. MAE and MFE show the worst and best results. Giveback measures the decline from the peak."]
         (when config/MARKET_VOLATILITY
           [:p "1h Risk estimates a one-standard-deviation move at the current holding size. Larger moves are possible."])]]
       (metrics row data ui)]]]))
