(ns hyperopen.views.trade.order-form-summary-display
  (:require [hyperopen.utils.formatting :as fmt]))

(defn format-usdc [value]
  (if (and (number? value) (not (js/isNaN value)))
    (str (fmt/format-fixed-number value 2)
         " USDC")
    "N/A"))

(defn format-position-label
  "`unit-label` overrides the position's wire coin (`xyz:HO`) with the market's
   display name (DIESEL) when there is one."
  ([position sz-decimals]
   (format-position-label position sz-decimals nil))
  ([position sz-decimals unit-label]
   (let [size (:abs-size position)
         coin (or (some-> unit-label str not-empty) (:coin position))]
     (if (and (number? size) (pos? size) (seq coin))
       (str (fmt/format-fixed-number size (or sz-decimals 4))
            " "
            coin)
       (str "0.0000 " (or coin "--"))))))

(defn format-percent
  ([value]
   (format-percent value 2))
  ([value decimals]
   (if (and (number? value) (not (js/isNaN value)))
     (str (fmt/safe-to-fixed value decimals) "%")
     "N/A")))

(defn format-currency-or-na [value]
  (if (number? value)
    (or (fmt/format-currency value) "N/A")
    "N/A"))

(defn format-trade-price-or-na [value]
  (if (number? value)
    (or (fmt/format-trade-price value) "N/A")
    "N/A"))

(defn- format-fee-line [fees]
  (when (and (map? fees)
             (number? (:taker fees))
             (number? (:maker fees)))
    (str (fmt/safe-to-fixed (:taker fees) 4)
         "% / "
         (fmt/safe-to-fixed (:maker fees) 4)
         "%")))

(defn format-fees [fees]
  (let [effective (or (format-fee-line (:effective fees))
                      (format-fee-line fees))]
    {:effective (or effective "N/A")
     :baseline (format-fee-line (:baseline fees))}))

(defn format-slippage [est max]
  (str "Est " (format-percent est 4)
       " / Max " (format-percent max 2)))

(defn format-slippage-warning
  "Copy for a market order whose slippage bound cuts its fill short, or nil."
  [fillable-size requested-size sz-decimals unit-label]
  (when (and (number? fillable-size) (number? requested-size))
    (let [decimals (or sz-decimals 4)
          unit (some-> unit-label str not-empty)]
      (str "Only " (fmt/format-fixed-number fillable-size decimals)
           " of " (fmt/format-fixed-number requested-size decimals)
           (when unit (str " " unit))
           " fills within max slippage. The rest is cancelled."))))

(defn summary-display
  ([summary sz-decimals]
   (summary-display summary sz-decimals nil))
  ([summary sz-decimals position-label]
   {:available-to-trade (format-usdc (:available-to-trade summary))
    :current-position (format-position-label (:current-position summary) sz-decimals position-label)
    :liquidation-price (format-trade-price-or-na (:liquidation-price summary))
    :liquidation-unprojected? (boolean (:liquidation-unprojected? summary))
    :order-value (format-currency-or-na (:order-value summary))
    :margin-required (format-currency-or-na (:margin-required summary))
    :slippage (format-slippage (:slippage-est summary) (:slippage-max summary))
    :slippage-warning (format-slippage-warning (:slippage-max-fillable-size summary)
                                               (:requested-size summary)
                                               sz-decimals
                                               (or position-label
                                                   (get-in summary [:current-position :coin])))
    :fees (format-fees (:fees summary))}))
