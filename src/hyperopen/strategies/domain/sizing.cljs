(ns hyperopen.strategies.domain.sizing
  "Dollar targets to venue sizes (HO-SPEC-015 section 5).

  A sizing row is `{:coin :target-usd :mid :size :market {...}}` where
  `:target-usd` is signed (positive long, negative short), `:mid` is the entry
  mid, `:size` is the signed contract count and `:market` carries the
  normalized venue facts (`:sz-decimals`, `:max-leverage`). Sizes round toward
  zero at `:sz-decimals` with exact decimal arithmetic, so a target never
  becomes larger than asked. Pure."
  (:require [hyperopen.domain.trading.precision :as precision]))

(def min-order-value-usd
  "Hyperliquid's minimum order value in USDC."
  10)

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(defn- abs-num [x]
  (js/Math.abs x))

(defn contracts-for-target
  "Signed contract count for `target-usd` at `mid`, rounded toward zero at
  `sz-decimals` (so the magnitude is rounded down). 0 when `mid` is nil, zero
  or not finite, when `target-usd` is not finite, or when `sz-decimals` is not
  an integer 0..8."
  [target-usd mid sz-decimals]
  (let [target (precision/number->decimal target-usd)
        price (precision/number->decimal mid)]
    (if (and target price (precision/pos-dec? price)
             (number? sz-decimals) (js/Number.isInteger sz-decimals) (<= 0 sz-decimals 8))
      (js/parseFloat (precision/decimal->string (precision/divide target price sz-decimals :down)))
      0)))

(defn row-notional-usd
  "Absolute notional `|size * mid|` of a row, 0 when either is missing."
  [{:keys [size mid]}]
  (if (and (finite? size) (finite? mid))
    (abs-num (* size mid))
    0))

(defn drop-below-minimum
  "Marks every row whose notional `|size * mid|` is strictly below
  `min-notional-usd` (default `min-order-value-usd`) with
  `:dropped :below-minimum`; other rows are returned unchanged. A row at
  exactly the minimum is kept."
  ([rows]
   (drop-below-minimum rows min-order-value-usd))
  ([rows min-notional-usd]
   (mapv (fn [row]
           (if (< (row-notional-usd row) min-notional-usd)
             (assoc row :dropped :below-minimum)
             row))
         rows)))

(defn- row-leverage
  "Leverage that converts a row's notional into initial margin: the override
  for its coin when given (the account leverage set on an isolated market),
  else the market's `:max-leverage`, else 1 (the conservative bound)."
  [row leverage-overrides]
  (let [override (get leverage-overrides (:coin row))
        market-max (get-in row [:market :max-leverage])]
    (cond
      (and (finite? override) (pos? override)) override
      (and (finite? market-max) (pos? market-max)) market-max
      :else 1)))

(defn project-initial-margin
  "Projected initial margin in USD: the sum over rows not marked `:dropped`
  of `|target-usd| / leverage`, where leverage comes from
  `leverage-overrides` (`{coin leverage}`) when given, else the market's
  `:max-leverage`."
  ([rows]
   (project-initial-margin rows nil))
  ([rows leverage-overrides]
   (transduce (comp (remove :dropped)
                    (map (fn [row]
                           (/ (abs-num (or (:target-usd row) 0))
                              (row-leverage row leverage-overrides)))))
              +
              0
              rows)))

(defn- rescale-row [row factor]
  (let [target (* factor (or (:target-usd row) 0))
        sz-decimals (get-in row [:market :sz-decimals])]
    (cond-> (assoc row :target-usd target)
      (contains? row :size) (assoc :size (contracts-for-target target (:mid row) sz-decimals)))))

(defn scale-to-margin-ceiling
  "When projected initial margin exceeds `ceiling-fraction * equity`, scales
  every target by `ceiling * equity / projected` (and re-derives `:size` on
  rows that carry one). Returns
  `{:rows :scaled? :factor :projected-margin-usd :ceiling-usd}`; `:factor` is
  1 when nothing was scaled. Margin exactly at the ceiling is not scaled."
  ([rows equity ceiling-fraction]
   (scale-to-margin-ceiling rows equity ceiling-fraction nil))
  ([rows equity ceiling-fraction leverage-overrides]
   (let [projected (project-initial-margin rows leverage-overrides)
         ceiling (* (or equity 0) (or ceiling-fraction 0))]
     (if (and (pos? projected) (> projected ceiling))
       (let [factor (/ (max ceiling 0) projected)]
         {:rows (mapv #(rescale-row % factor) rows)
          :scaled? true
          :factor factor
          :projected-margin-usd projected
          :ceiling-usd ceiling})
       {:rows (vec rows)
        :scaled? false
        :factor 1
        :projected-margin-usd projected
        :ceiling-usd ceiling}))))
