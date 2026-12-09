(ns hyperopen.views.trade-confirmation-toasts
  (:require [clojure.string :as str]
            [hyperopen.utils.formatting :as fmt]))

(defn- non-empty-string?
  [value]
  (and (string? value)
       (seq value)))

(defn trade-props?
  [trade]
  (and (map? trade)
       (some? (:id trade))
       (contains? #{:buy :sell} (:side trade))
       (non-empty-string? (:symbol trade))
       (number? (:price trade))
       (number? (:qty trade))
       (non-empty-string? (:orderType trade))
       (number? (:ts trade))
       (or (not (contains? trade :slippagePct))
           (nil? (:slippagePct trade))
           (number? (:slippagePct trade)))))

(defn fills-props?
  [fills]
  (and (vector? fills)
       (seq fills)
       (every? trade-props? fills)))

(defn- finite-number
  [value]
  (when (and (number? value)
             (js/isFinite value))
    value))

(defn- side-text
  [side]
  (if (= :sell side) "Sold" "Bought"))

(defn- side-class
  [side]
  (when (= :sell side) "sell"))

(defn- qty-text
  [qty]
  (or (fmt/format-intl-number qty {:minimumFractionDigits 0
                                   :maximumFractionDigits 8})
      (fmt/safe-to-fixed qty 2)))

(defn- price-text
  [price]
  (or (fmt/format-currency-with-digits price 0 5)
      (str "$" (fmt/safe-to-fixed price 3))))

(defn- compact-price-text
  [price]
  (or (fmt/format-currency-with-digits price 0 3)
      (str "$" (fmt/safe-to-fixed price 3))))

(defn- notional-text
  [notional]
  (or (fmt/format-currency-with-digits notional 0 2)
      (str "$" (fmt/safe-to-fixed notional 2))))

(defn- compact-notional-text
  [notional]
  (if (and (number? notional)
           (>= (js/Math.abs notional) 1000))
    (str "$" (fmt/safe-to-fixed (/ notional 1000) 1) "k")
    (notional-text notional)))

(defn- signed-compact-notional-text
  [notional]
  (let [amount (or (finite-number notional) 0)
        amount* (if (zero? amount) 0 amount)
        sign (if (neg? amount*) "-" "+")
        magnitude (js/Math.abs amount*)]
    (str sign
         (if (>= magnitude 1000)
           (str "$" (fmt/safe-to-fixed (/ magnitude 1000) 1) "k")
           (notional-text magnitude)))))

(defn- slippage-text
  [trade]
  (or (some-> (:slippagePct trade)
              finite-number
              (fmt/format-signed-percent {:decimals 2
                                          :signed? true}))
      "-0.02%"))

(defn- time-hh-mm
  [ts]
  (if-let [time (fmt/format-local-time-hh-mm-ss ts)]
    (subs time 0 5)
    "--:--"))

(defn- time-hh-mm-ss
  [ts]
  (or (fmt/format-local-time-hh-mm-ss ts)
      "--:--:--"))

(defn- icon-check
  []
  [:svg {:width 12
         :height 12
         :viewBox "0 0 12 12"
         :fill "none"
         :aria-hidden true}
   [:path {:d "M2.5 6.5 L5 9 L9.5 3.5"
           :stroke "currentColor"
           :stroke-width "1.6"
           :stroke-linecap "round"
           :stroke-linejoin "round"}]])

(defn- icon-close
  []
  [:svg {:width 10
         :height 10
         :viewBox "0 0 10 10"
         :fill "none"
         :aria-hidden true}
   [:path {:d "M2 2 L8 8 M8 2 L2 8"
           :stroke "currentColor"
           :stroke-width "1.2"
           :stroke-linecap "round"}]])

(defn- icon-chev
  []
  [:svg {:width 10
         :height 10
         :viewBox "0 0 10 10"
         :fill "none"
         :aria-hidden true}
   [:path {:d "M3 2 L7 5 L3 8"
           :stroke "currentColor"
           :stroke-width "1.2"
           :stroke-linecap "round"
           :stroke-linejoin "round"}]])

(defn- dismiss-button
  [on-dismiss]
  [:button {:type "button"
            :class ["close"]
            :aria-label "Dismiss fill notification"
            :on {:click on-dismiss}
            :data-role "trade-toast-dismiss"}
   (icon-close)])

(defn StatusToast
  ([{:keys [headline subline]}]
   (StatusToast {:headline headline
                 :subline subline}
                {}))
  ([{:keys [headline subline]} {:keys [on-dismiss dismiss-label data-role]}]
   (when (seq headline)
     [:div {:class ["o-toast" "pointer-events-auto"]
            :role "status"
            :aria-live "polite"
            :data-role (or data-role "StatusToast")}
      [:div {:class ["check"]}
       (icon-check)]
      [:div {:class ["msg"]}
       [:div {:class ["line1"]}
        headline]
       (when (seq subline)
         [:div {:class ["line2"]}
          subline])]
      [:button {:type "button"
                :class ["close"]
                :aria-label (or dismiss-label "Dismiss notification")
                :on {:click on-dismiss}
                :data-role "global-toast-dismiss"}
       (icon-close)]])))

(defn PillToast
  ([trade]
   (PillToast trade {}))
  ([trade {:keys [on-dismiss]}]
   (when (trade-props? trade)
     [:div {:class (cond-> ["o-toast" "pointer-events-auto"]
                     (side-class (:side trade)) (conj (side-class (:side trade))))
            :data-role "PillToast"}
      [:div {:class ["check"]}
       (icon-check)]
      [:div {:class ["msg"]}
       [:div {:class ["line1"]}
        (side-text (:side trade)) " " (qty-text (:qty trade)) " " (:symbol trade)]
       [:div {:class ["line2"]}
        "At average price of " (price-text (:price trade))]]
      (dismiss-button on-dismiss)])))

(defn DetailedToast
  ([trade]
   (DetailedToast trade {}))
  ([trade {:keys [on-dismiss]}]
   (when (trade-props? trade)
     (let [notional (* (:qty trade) (:price trade))]
       [:div {:class (cond-> ["o-toast" "detailed" "pointer-events-auto"]
                       (side-class (:side trade)) (conj (side-class (:side trade))))
              :data-role "DetailedToast"}
        [:div {:class ["d-head"]}
         [:div {:class ["check"]}
          (icon-check)]
         [:div {:class ["msg"]}
          [:div {:class ["line1"]}
           (side-text (:side trade)) " " (qty-text (:qty trade)) " " (:symbol trade)]
          [:div {:class ["line2"]}
           (str/upper-case (:orderType trade)) " · filled · " (time-hh-mm-ss (:ts trade))]]
         (dismiss-button on-dismiss)]
        [:div {:class ["d-body"]}
         [:div {:class ["d-kv"]}
          [:span {:class ["k"]} "Avg Price"]
          [:span {:class ["v"]} (price-text (:price trade))]]
         [:div {:class ["d-kv"]}
          [:span {:class ["k"]} "Notional"]
          [:span {:class ["v"]} (notional-text notional)]]
         [:div {:class ["d-kv"]}
          [:span {:class ["k"]} "Slippage"]
          [:span {:class ["v"]} (slippage-text trade)]]]]))))

(defn ToastStack
  ([fills]
   (ToastStack fills {}))
  ([fills {:keys [on-expand on-dismiss]}]
   (when (fills-props? fills)
     (let [visible (subvec fills 0 (min 3 (count fills)))
           more (- (count fills) (count visible))]
       (into [:div {:class ["o-stack" "pointer-events-auto"]
                    :data-role "ToastStack"}]
             (concat
              (when (pos? more)
                [[:button {:type "button"
                           :class ["o-more"]
                           :aria-label (str "Expand " (count fills) " fill activity blotter")
                           :on {:click on-expand}
                           :data-role "trade-toast-expand"}
                  [:span {:class ["pulse"]
                          :aria-hidden true}]
                  (str "+" more " more fills · collapse into blotter")]])
              (map (fn [fill]
                     ^{:key (str "stack-fill-" (:id fill))}
                     (PillToast fill {:on-dismiss on-dismiss}))
                   visible)))))))

(defn- average-price
  [fills]
  (let [{:keys [notional qty]}
        (reduce (fn [acc fill]
                  (-> acc
                      (update :notional + (* (:price fill) (:qty fill)))
                      (update :qty + (:qty fill))))
                {:notional 0
                 :qty 0}
                fills)]
    (when (pos? qty)
      (/ notional qty))))

(defn- collapsed-burst-card
  [data-role fills l1-text l2-text {:keys [on-expand on-dismiss]}]
  [:div {:class ["o-consol" "pointer-events-auto"]
         :data-role data-role}
   [:div {:class ["stk"]
          :aria-hidden true}
    [:span {:class ["dot"]}]
    [:span {:class ["dot"]}]
    [:span {:class ["dot"]}]]
   [:div {:class ["body"]}
    [:div {:class ["l1"]}
     [:span {:class ["count"]} (str (count fills))]
     " fills · " l1-text]
    [:div {:class ["l2"]} l2-text]]
   [:button {:type "button"
             :class ["chev"]
             :aria-label (str "Expand " (count fills) " fill activity blotter")
             :on {:click on-expand}
             :data-role "trade-toast-expand"}
    (icon-chev)]
   (dismiss-button on-dismiss)])

(defn ConsolidatedToast
  ([fills]
   (ConsolidatedToast fills {}))
  ([fills options]
   (when (fills-props? fills)
     (let [first-fill (first fills)
           same-side? (every? #(= (:side %) (:side first-fill)) fills)
           same-symbol? (every? #(= (:symbol %) (:symbol first-fill)) fills)
           total-qty (reduce + 0 (map :qty fills))
           avg-px (average-price fills)
           verb (if same-side?
                  (side-text (:side first-fill))
                  "Filled")
           symbols (if same-symbol?
                     (:symbol first-fill)
                     (str (count (set (map :symbol fills))) " markets"))
           body-text (if same-symbol?
                       (str verb " " (qty-text total-qty) " " symbols)
                       (str verb " " symbols))]
       (collapsed-burst-card "ConsolidatedToast"
                             fills
                             body-text
                             (str (when same-symbol?
                                    (str "Avg " (compact-price-text avg-px) " · "))
                                  "last " (time-hh-mm (:ts first-fill)))
                             options)))))

(defn BasketToast
  "A burst of same-side fills across several markets: how many markets and
  the total notional, with no size or average price, which would mix
  instruments."
  ([fills]
   (BasketToast fills {}))
  ([fills options]
   (when (fills-props? fills)
     (let [first-fill (first fills)
           notional (when (every? #(and (finite-number (:qty %)) (finite-number (:price %))) fills)
                      (reduce + 0 (map #(* (:qty %) (:price %)) fills)))]
       (collapsed-burst-card "BasketToast"
                             fills
                             (str (side-text (:side first-fill)) " "
                                  (count (set (map :symbol fills))) " markets")
                             (str (when (number? notional)
                                    (str (compact-notional-text notional) " total · "))
                                  "last " (time-hh-mm (:ts first-fill)))
                             options)))))

(defn- group-fills
  [fills]
  (->> fills
       (reduce (fn [acc fill]
                 (let [k [(:symbol fill) (:side fill)]]
                   (if (contains? (:groups acc) k)
                     (update-in acc [:groups k :fills] conj fill)
                     (-> acc
                         (update :order conj k)
                         (assoc-in [:groups k] {:symbol (:symbol fill)
                                                :side (:side fill)
                                                :fills [fill]})))))
               {:order []
                :groups {}})
       ((fn [{:keys [order groups]}]
          (mapv groups order)))))

(defn- group-summary
  [{:keys [fills]}]
  (let [total-qty (reduce + 0 (map :qty fills))
        avg (average-price fills)]
    {:total-qty total-qty
     :avg avg}))

(defn- blotter-fill-row
  [idx fill]
  ^{:key (str "blotter-fill-" (:id fill))}
  [:div {:class (cond-> ["o-bg-fill"]
                  (zero? idx) (conj "latest"))}
   [:span {:class ["time"]} (time-hh-mm (:ts fill))]
   [:span {:class ["qty"]} (qty-text (:qty fill))]
   [:span {:class ["px"]} (compact-price-text (:price fill))]])

(defn- blotter-fill-rows
  [group]
  (let [fills (:fills group)
        overflow-count (- (count fills) 4)]
    (concat
     (map-indexed blotter-fill-row (take 4 fills))
     (when (pos? overflow-count)
       [[:div {:class ["o-bg-fill" "o-bg-fill-more"]}
         [:span]
         [:span (str "+ " overflow-count " more")]
         [:span]]]))))

(defn- twap-fill?
  [fill]
  (boolean
   (some-> (:orderType fill)
           str
           str/trim
           str/lower-case
           (str/includes? "twap"))))

(defn- blotter-execution-label
  [fills]
  (let [twap-count (count (filter twap-fill? fills))
        fill-count (count fills)]
    (cond
      (and (pos? fill-count)
           (= fill-count twap-count)) "TWAP"
      (pos? twap-count) "Mixed execution"
      :else "Grouped fills")))

(defn- fill-rate-per-second
  [fills]
  (let [times (->> fills
                   (map :ts)
                   (keep finite-number)
                   sort
                   vec)
        elapsed-ms (when (>= (count times) 2)
                     (- (peek times) (first times)))]
    (when (and (number? elapsed-ms)
               (pos? elapsed-ms))
      (/ (dec (count times))
         (/ elapsed-ms 1000)))))

(defn- fill-rate-text
  [fills]
  (if-let [rate (fill-rate-per-second fills)]
    (str "avg "
         (or (fmt/format-intl-number rate {:minimumFractionDigits 1
                                           :maximumFractionDigits 1})
             (fmt/safe-to-fixed rate 1))
         " fills/sec")
    "timing unavailable"))

(defn- blotter-footer-text
  [fills]
  (str (blotter-execution-label fills)
       " · "
       (fill-rate-text fills)))

(defn BlotterCard
  ([fills]
   (BlotterCard fills {}))
  ([fills {:keys [on-collapse history-href]}]
   (when (fills-props? fills)
     (let [groups (group-fills fills)
           total-notional (reduce + 0 (map #(* (:qty %) (:price %)) fills))
           net-flow-usd (reduce (fn [sum fill]
                                  (+ sum (* (:qty fill)
                                            (:price fill)
                                            (if (= :buy (:side fill)) 1 -1))))
                                0
                                fills)]
       [:div {:class ["o-blotter" "pointer-events-auto"]
              :data-trade-blotter-surface "true"
              :data-role "BlotterCard"}
        [:div {:class ["o-blotter-head"]}
         [:div {:class ["o-blotter-title"]}
          [:span {:class ["pulse"]
                  :aria-hidden true}]
          [:span (str "Activity · " (count fills) " fills")]]
         [:button {:type "button"
                   :class ["ctl"]
                   :on {:click on-collapse}
                   :data-role "trade-toast-collapse"}
          "collapse"]]
        [:div {:class ["o-blotter-summary"]}
         [:div
          [:div {:class ["k"]} "Fills"]
          [:div {:class ["v"]} (str (count fills))]]
         [:div
          [:div {:class ["k"]} "Net Flow"]
          [:div {:class (cond-> ["v"]
                          (not (neg? net-flow-usd)) (conj "pos")
                          (neg? net-flow-usd) (conj "neg"))
                 :title "Signed USD value of buys minus sells."}
           (signed-compact-notional-text net-flow-usd)]]
         [:div
          [:div {:class ["k"]} "Notional"]
          [:div {:class ["v"]
                 :title "Gross USD value of all fills."}
           (compact-notional-text total-notional)]]]
        (for [group groups
              :let [{:keys [total-qty avg]} (group-summary group)]]
          ^{:key (str "blotter-group-" (:symbol group) "-" (name (:side group)))}
          [:div {:class ["o-blotter-group"]}
           [:div {:class ["o-bg-head"]}
            [:span {:class (cond-> ["sym-chip"]
                             (= :sell (:side group)) (conj "sell"))}
             [:span {:class ["side-dot"]
                     :aria-hidden true}]
             (side-text (:side group)) " " (qty-text total-qty) " " (:symbol group)]
            [:span {:class ["meta"]}
             "avg " (compact-price-text avg) " · " (count (:fills group)) " fills"]]
           (into [:div {:class ["o-bg-fills"]}]
                 (blotter-fill-rows group))])
        [:div {:class ["o-blotter-foot"]}
         [:span (blotter-footer-text fills)]
         [:a {:href (or history-href "/portfolio?tab=order-history")
              :class ["link"]
              :data-role "trade-toast-view-full-history"}
          "view full history →"]]]))))
