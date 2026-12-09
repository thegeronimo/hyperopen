(ns hyperopen.domain.trading.liquidation
  "Projected liquidation price of the position an order leaves behind.

  Hyperliquid liquidates a position when its margin falls to the maintenance
  requirement, which is half the initial margin at the asset's maximum
  leverage: a maintenance leverage of 2 x maxLeverage. With l = 1 / that, a
  position of size |s| on side d (+1 long, -1 short) priced at p, backed by
  margin_available above its maintenance requirement, liquidates at

    p - d * margin_available / |s| / (1 - l * d)

  margin_available depends on the margin mode:
  - isolated: the margin posted to the position, less its maintenance
    requirement. A new or flipped position posts |s| p / leverage; adding to
    an existing one adds the order's notional / leverage to the margin it
    already has; reducing one keeps the same share of its margin as of its
    size.
  - cross: the cross account value, less the maintenance requirement of every
    cross position after the fill.

  The projection prices everything at the order's reference price. Nil when an
  input is missing, when the order closes the position, or when the formula
  gives no positive price (the position cannot be liquidated by price alone)."
  (:require [hyperopen.domain.trading.core :as core]))

(defn- positive? [x] (and (number? x) (pos? x)))

(defn- sign [x] (cond (pos? x) 1 (neg? x) -1 :else 0))

(defn- position-margin-mode
  [position]
  (let [kind (some-> (get-in position [:leverage :type]) name)]
    (when kind
      (if (= "isolated" kind) :isolated :cross))))

(defn- isolated-margin
  "Margin posted to the position after the fill."
  [{:keys [size size* price leverage position-margin]}]
  (cond
    (or (zero? size) (not= (sign size) (sign size*)))
    (/ (* (js/Math.abs size*) price) leverage)

    (> (js/Math.abs size*) (js/Math.abs size))
    (when (number? position-margin)
      (+ position-margin (/ (* (- (js/Math.abs size*) (js/Math.abs size)) price) leverage)))

    :else
    (when (number? position-margin)
      (* position-margin (/ (js/Math.abs size*) (js/Math.abs size))))))

(defn- cross-margin-available
  [{:keys [account-value cross-maintenance size price l mode-before]}]
  (when (number? account-value)
    (let [own-before (if (= :cross mode-before) (* (js/Math.abs size) price l) 0)
          others (max 0 (- (or cross-maintenance 0) own-before))]
      (- account-value others))))

(defn liquidation-price
  "Inputs:
    :size              current signed position size (0 when flat)
    :order-size        signed size the order adds (buys positive)
    :price             reference price
    :max-leverage      the asset's maximum leverage
    :leverage          the order's leverage
    :margin-mode       :cross or :isolated, the mode the position will have
    :position-margin   margin posted to an isolated position (its marginUsed)
    :account-value     cross account value
    :cross-maintenance maintenance requirement of all cross positions now
    :mode-before       margin mode of the current position, if any"
  [{:keys [size order-size price max-leverage leverage margin-mode] :as inputs}]
  (let [size (or size 0)
        size* (+ size (or order-size 0))]
    (when (and (positive? price) (positive? max-leverage) (positive? leverage)
               (> (js/Math.abs size*) 1e-12))
      (let [l (/ 1 (* 2 max-leverage))
            d (sign size*)
            maintenance (* (js/Math.abs size*) price l)
            inputs* (assoc inputs :size size :size* size* :l l)
            available (if (= :isolated margin-mode)
                        (some-> (isolated-margin inputs*) (- maintenance))
                        (some-> (cross-margin-available inputs*) (- maintenance)))]
        (when (number? available)
          (let [liq (- price (/ (* d available) (js/Math.abs size*) (- 1 (* l d))))]
            (when (and (positive? liq) (pos? (* d (- price liq))))
              liq)))))))

(defn- repriced
  "`value`, marked at `mark`, moved to `price` by the current position's PnL."
  [value size price mark]
  (when (number? value)
    (if (positive? mark) (+ value (* size (- price mark))) value)))

(defn order-liquidation-price
  "The projected liquidation price for `form` in the trading `context`, given
  the order's reference price `ref-price`. Without an order size this is the
  current position's own liquidation price.

  Account value and isolated margin arrive marked at the mark price; both are
  moved to `ref-price` by the current position's PnL, so a limit order away
  from mark projects its own fill. `projectable?` false (portfolio-margin and
  unified accounts, whose collateral is not the perp clearinghouse's account
  value) leaves only the position's own price, and no price once an order
  would change the position."
  [context form ref-price position projectable?]
  (let [order-size (core/parse-num (:size form))
        current-size (or (core/parse-num (:szi position)) 0)
        clearinghouse (or (:clearinghouse context) {})
        summary (or (:crossMarginSummary clearinghouse) (:marginSummary clearinghouse) {})
        mark (core/parse-num (get-in context [:market :mark]))
        mode-before (when-not (zero? current-size) (position-margin-mode position))]
    (cond
      (not (positive? order-size))
      (let [liq (core/parse-num (:liquidationPx position))]
        (when (positive? liq) liq))

      (not projectable?)
      nil

      :else
      (liquidation-price
       {:size current-size
        :order-size (if (= :buy (:side form)) order-size (- order-size))
        :price ref-price
        :max-leverage (core/market-max-leverage context)
        :leverage (core/normalize-ui-leverage context (:ui-leverage form))
        :margin-mode (or mode-before (if (= :isolated (:margin-mode form)) :isolated :cross))
        :mode-before mode-before
        :position-margin (repriced (core/parse-num (:marginUsed position)) current-size ref-price mark)
        :account-value (repriced (core/parse-num (:accountValue summary)) current-size ref-price mark)
        :cross-maintenance (core/parse-num (:crossMaintenanceMarginUsed clearinghouse))}))))
