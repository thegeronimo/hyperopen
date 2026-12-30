(ns hyperopen.views.account-info.risk-detail
  (:require [clojure.string :as str]
            [hyperopen.config :as config]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.views.account-info.risk-chart :as chart]
            [hyperopen.views.account-info.risk-format :as f]))

(def ^:private loading-curve
  "polygon(0 60%, 8% 66%, 17% 58%, 27% 74%, 38% 88%, 48% 80%, 57% 62%, 66% 40%, 76% 18%, 86% 10%, 94% 24%, 100% 32%, 100% 100%, 0 100%)")

(defn line [label value]
  [:div {:class ["flex" "items-baseline" "justify-between" "gap-3" "py-1"]}
   [:span {:class ["text-trading-text-secondary"]} label]
   [:span {:class ["num" "font-medium" "text-right"]} value]])

(defn review [{:keys [key coin reminder age now spot?]} {:keys [editing-risk analytics]}]
  (when key
    (let [remaining (when reminder (- (:deadline reminder) now))
          editing? (= key editing-risk)
          temporary? (:storage-error? analytics)
          save (fn [minutes] [[:actions/position-risk :reminder [coin key minutes]]])]
      [:div {:class ["py-2" "border-t" "border-base-300"]}
       [:div {:class ["flex" "items-center" "justify-between" "gap-2"]}
        [:span {:class [(if remaining "text-amber-300" "text-trading-text-secondary")]}
         (if remaining
           (str (if (pos? remaining) "Review in " "Overdue by ") (f/duration remaining))
           "Time to review")]
        [:button {:type "button" :aria-expanded editing? :data-role "risk-reminder"
                  :class ["px-2.5" "py-1.5" "rounded-md" "bg-ho-accent/10" "text-ho-accent" "hover:bg-ho-accent/20"]
                  :on {:click [[:actions/position-risk :edit key]]}}
         (cond editing? "Cancel" reminder "Edit reminder" :else "Set reminder")]]
       (when reminder
         [:div {:class ["h-1" "bg-base-300" "rounded-full" "mt-2" "overflow-hidden"]}
          [:div {:class ["bg-amber-300" "h-full" "rounded-full"]
                 :style {:width (str (min 100 (/ (* 100 age) (* (:duration reminder) 60000))) "%")}}]])
       (when editing?
         [:div {:class ["space-y-2" "mt-2"]}
          [:div {:class ["flex" "justify-between"]}
           (if spot? "Review after first purchase" "Review after entry")
           (when reminder [:button {:type "button" :class ["text-ho-accent"] :on {:click (save nil)}} "Clear"])]
          [:div {:class ["grid" "grid-cols-5" "gap-1"]}
           (for [minutes controls/durations]
             [:button {:type "button" :class ["rounded" "py-2" "bg-base-300" "hover:text-ho-accent"
                                               (when (= minutes (:duration reminder)) "text-ho-accent")]
                       :on {:click (save minutes)}}
              (cond (>= minutes 1440) (str (quot minutes 1440) "d")
                    (>= minutes 60) (str (quot minutes 60) "h")
                    :else (str minutes "m"))])]
          [:p {:class ["text-trading-text-secondary" "leading-5"]}
           (if temporary? "Storage unavailable. Only this tab can remind you."
               "Saved in this browser. If HyperOpen is closed, you’ll see the reminder when you return.")
           (when-not spot? " Your position stays open.")]])])))

(defn- forecast [{:keys [risk origin distance crossed? mode forecast-reason quote annual forecasting?]}]
  (when config/MARKET_VOLATILITY
    [:div {:class ["pt-2" "border-t" "border-base-300"]}
     (cond forecasting? (line "EWMA · annualized" (f/placeholder "w-10"))
           annual (line "EWMA · annualized" (f/percent annual)))
     (line "1h Risk" (if forecasting? (f/placeholder "w-14") ((f/formatter quote) risk false)))
     (line "Liquidation distance"
           (cond forecasting? (f/placeholder "w-12")
                 crossed? "At or beyond estimate"
                 distance (str (.toFixed distance 2) "σ")
                 (and risk mode) "No current estimate"
                 :else "—"))
     [:div {:class ["text-trading-text-secondary" "leading-5"]}
      (when origin (str "EWMA from " (f/clock origin) " · "))
      (case mode :cross "Cross · snapshot" :isolated "Isolated" "Margin mode unavailable")]
     (when (= mode :cross)
       [:p {:class ["text-trading-text-secondary"]} "Other positions, collateral and funding can move this estimate."])
     (when (and (not risk) forecast-reason) [:p forecast-reason])]))

(defn explanation [{:keys [coverage steps excluded-ms observed-ms coverage-start as-of stale?]}]
  [:div {:class ["text-xs" "text-trading-text-secondary" "leading-5" "mt-2"]}
   (when stale? [:p "Waiting for a fresh mark. Current values are paused."])
   (when (= coverage :partial)
     [:p (if coverage-start (str "Observed since " (f/utc coverage-start) ". Gaps exclude lifetime figures.")
             "No verified price history yet.")])
   (when (seq steps)
     [:p (str "Candle estimate · lower confidence · " (str/join ", " (map name steps))
              ". Dashed lines use trade prices. Isolated trades can differ from marks.")])
   (when (pos? (or excluded-ms 0))
     [:p (str "Boundary bars excluded · " (f/duration excluded-ms) " skipped.")])
   (when as-of [:p (str "Measured " (f/duration observed-ms) " · As of " (f/utc as-of))])])

(defn loading-chart [{:keys [loading? offline? spot?]}]
  [:div {:class ["min-w-0"] :data-role "risk-chart-loading"}
   [:div {:class ["ml-14" "sm:ml-16" "mr-3" "pt-7"]}
    [:div {:class ["relative" "h-28" "sm:h-36" "lg:h-40" "2xl:h-48" "border-y" "border-base-300/60"]}
     [:div {:class ["absolute" "inset-0" "ui-loading-shimmer" "opacity-40"]
            :style {:clip-path loading-curve}}]
     [:div {:role "status"
            :class ["absolute" "inset-0" "flex" "flex-col" "items-center" "justify-center" "gap-1" "text-center"]}
      [:span {:class ["flex" "items-center" "gap-2" "text-sm" "font-medium"]}
       [:span {:class ["h-2" "w-2" "rounded-full" "bg-ho-accent" "animate-pulse"] :aria-hidden true}]
       (cond offline? "Waiting for connection…"
             (not loading?) "Loading price history…"
             spot? "Finding your first purchase…"
             :else "Finding your opening trade…")]
      [:span {:class ["text-trading-text-secondary"]}
       (cond offline? "Loading continues once you’re back online."
             loading? "Step 1 of 2"
             :else "Step 2 of 2")]]]
    [:div {:class ["-mx-2" "pt-14"]}
     [:div {:class ["ui-loading-shimmer" "h-1" "rounded"]}]]]
   [:div {:class ["mt-3"]} (f/placeholder "w-64")]
   [:div {:class ["mt-2"]} (f/placeholder "w-48")]])

(defn panel [{:keys [coin-label dex-label size-display entry-price analytics]} ui]
  (let [{:keys [key coin opened-at age mark gross net coverage coverage-start observed steps
                realized unrealized fees fee-totals funding quote underwater-ms] :as data} analytics
        {:keys [mae mfe giveback giveback-pct]} (or observed data)
        fills? (:loading? data)
        prices? (or fills? (:pricing? data))
        after-fills #(if fills? (f/placeholder "w-14") %)
        after-prices #(if prices? (f/placeholder "w-14") %)
        money (f/formatter quote)]
    [:section {:data-role "position-risk-detail" :aria-label (str coin-label " position analytics")
               :class ["bg-base-100/40" "border-t" "border-base-300" "text-xs" "p-3" "lg:p-4"
                       "grid" "gap-4" "lg:grid-cols-[minmax(0,1fr)_17rem]" "text-trading-text"]}
     [:div {:class ["min-w-0"]}
      [:div {:class ["flex" "items-baseline" "justify-between" "gap-2" "flex-wrap"]}
       [:h3 {:class ["text-sm" "font-semibold"]} (str coin-label (when dex-label (str " · " dex-label)) " · Trade P&L")]
       [:span {:class ["ml-auto" "text-trading-text-secondary"]} (when-not prices? (f/quality data))]
       [:button {:type "button" :aria-label "Close position details"
                 :class ["text-lg" "px-1.5" "hover:text-ho-accent"]
                 :on {:click [[:actions/position-risk :expand nil]]}} "×"]]
      [:div {:class ["flex" "items-baseline" "gap-3" "flex-wrap" "mt-1"]}
       [:strong {:class ["text-xl" "num" (f/tone gross)]} (if fills? (f/placeholder "w-28") (money gross))]
       (cond prices? (f/placeholder "w-40")
             giveback
             [:span {:class ["text-trading-text-secondary"]}
              (str (money giveback false) (if observed " back from observed peak" " back from peak")
                   (when giveback-pct (str " (" (f/percent giveback-pct) ")")))])]
      (or (if prices? (loading-chart data) (when key (chart/chart data (:inspected-risk ui))))
          [:p {:class ["text-trading-text-secondary" "py-3"]}
           (cond key "Price history isn’t available right now. It will appear here once prices arrive."
                 (:failed? data) "Your fills couldn’t be loaded. Trying again automatically."
                 :else "The available fills don’t verify the opening trade. The chart, MAE, MFE and giveback need a continuous fill history.")])
      (when (:stale? data)
        [:p {:class ["text-amber-300"]} "Waiting for a fresh mark. Current values are paused."])
      (when observed
        [:p {:class ["text-amber-300" "mt-2" "leading-5"] :data-role "risk-coverage"}
         (str "Observed since " (f/utc coverage-start)
              ". MAE, MFE, giveback and time underwater cover only the available prices.")])
      (when (seq steps)
        [:p {:class ["text-trading-text-secondary" "mt-2"]}
         (str "Candle estimate · lower confidence · " (str/join ", " (map name steps)))])
      [:div {:class ["border-t" "border-base-300" "pt-2" "mt-2" "leading-5"]}
       (str size-display " · Entry " (f/price quote entry-price)
            " · Mark " (f/price quote mark))]
      [:details {:class ["mt-2" "leading-5" "text-trading-text-secondary"]}
       [:summary {:class ["cursor-pointer" "text-ho-accent"]} "How to read these numbers"]
       (explanation data)
       [:p "Trade P&L includes realized trims and open gains or losses. MAE is the worst result and MFE the best, both measured from zero. Five-second samples can miss brief moves."]
       [:p (if observed
             "Observed giveback is the drop from the best result during the measured period, even if that result was below zero."
             "Giveback is the drop from the best result.")
        " The percentage appears only above 0.05% of exposure at the peak."]
       (when config/MARKET_VOLATILITY
         [:p "1h Risk is one standard deviation in either direction. Larger moves are possible. Don’t add rows for portfolio risk. Liquidation distance is a snapshot. It gives no probability or loss limit."])
       [:button {:type "button" :class ["mt-2" "text-ho-accent"]
                 :on {:click [[:actions/position-risk :clear-history nil]]}} "Clear local history"]]]
     [:div {:class ["lg:border-l" "lg:border-base-300" "lg:pl-4" "min-w-0" "space-y-1"]}
      [:div {:title (f/utc opened-at)} (line "Holding time" (after-fills (f/duration age)))]
      (line "Time underwater"
            (after-prices (f/duration (when (or coverage-start (not= :partial coverage)) underwater-ms))))
      (when (= :partial coverage)
        (line "Time observed" (f/duration (:observed-ms data))))
      (if fills?
        [:div {:class ["py-2" "border-t" "border-base-300"]}
         [:div {:class ["flex" "h-7" "items-center" "justify-between" "gap-2"]}
          [:span {:class ["text-trading-text-secondary"]} "Time to review"] (f/placeholder "w-20")]]
        (review data ui))
      (when (or prices? (and coin (some? mae) (some? mfe)))
        [:div {:class ["border-t" "border-base-300" "py-1"] :data-role "risk-excursions"}
         (line (if observed "Observed MAE" "MAE") (after-prices (money mae)))
         (line (if observed "Observed MFE" "MFE") (after-prices (money mfe)))
         (line (if observed "Observed giveback" "Giveback") (after-prices (money giveback false)))])
      [:div {:class ["border-t" "border-base-300" "pt-1"]}
       (line "Realized" (after-fills (money realized)))
       (line "Unrealized" (money unrealized))
       (if (and (nil? fees) (seq fee-totals))
         (for [[token cost] (sort-by first fee-totals)]
           (line "Fees / rebates" ((f/formatter token) (- cost))))
         (line "Fees / rebates" (after-fills (money (when fees (- fees))))))
       (line "Funding" (after-fills (money funding)))
       (line "Net P&L" [:strong {:class [(f/tone net)]} (after-fills (money net))])
       (when (and gross (nil? net))
         [:p {:class ["text-trading-text-secondary"]} "Net P&L needs verified fees and funding."])]
      (forecast data)]]))
