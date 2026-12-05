(ns hyperopen.domain.liquidation-fills
  "Whose position a Hyperliquid liquidation fill closed.

  Hyperliquid attaches the same `liquidation` payload
  `{:liquidatedUser :markPx :method}` to both sides of a liquidation: the
  liquidated account's closing fills and the fills of every counterparty whose
  resting order absorbed that position. Only `liquidatedUser` says which side
  the viewed account was on, so a payload alone never means the viewed account
  was liquidated."
  (:require [clojure.string :as str]))

(defn- normalized-address
  [value]
  (some-> value str str/trim str/lower-case not-empty))

(defn liquidation-fill?
  "True when `fill` carries Hyperliquid's liquidation payload, on either side."
  [fill]
  (and (map? fill)
       (map? (:liquidation fill))))

(defn liquidated-user
  "The lower-cased address of the account the liquidation closed, or nil."
  [fill]
  (when (liquidation-fill? fill)
    (normalized-address (get-in fill [:liquidation :liquidatedUser]))))

(defn own-liquidation-fill?
  "True when `fill` closed `account-address`'s own position in a liquidation.

  Without a known account, a payload that names a liquidated user counts as
  the viewer's own only on the taking side: a market liquidation sends the
  liquidated position as the taker, so a maker fill is always a counterparty.
  A payload that names no liquidated user is taken as the viewer's own."
  [fill account-address]
  (boolean
   (when (liquidation-fill? fill)
     (let [liquidated (liquidated-user fill)
           account (normalized-address account-address)]
       (cond
         (and liquidated account) (= liquidated account)
         liquidated (not (false? (:crossed fill)))
         :else true)))))

(defn counterparty-liquidation-fill?
  "True when `fill` is `account-address`'s order absorbing another account's
  liquidation."
  [fill account-address]
  (and (liquidation-fill? fill)
       (not (own-liquidation-fill? fill account-address))))

(defn- finite-number
  [value]
  (let [n (cond
            (number? value) value
            (string? value) (js/parseFloat value)
            :else js/NaN)]
    (when (js/isFinite n)
      n)))

(defn- fill-side-sign
  [fill]
  (case (some-> (:side fill) str str/trim str/upper-case)
    "B" 1
    ("A" "S") -1
    nil))

(defn counterparty-liquidation
  "What another account's liquidation gave `account-address`'s order on
  `fill`, or nil when `fill` is not such a fill:
  `{:liquidated-user :mark-px :size :notional-at-mark :improvement-usd}`.
  `:improvement-usd` is the fill's edge over the liquidation mark price,
  positive when the fill was better than mark for its side."
  [fill account-address]
  (when (counterparty-liquidation-fill? fill account-address)
    (let [mark (finite-number (get-in fill [:liquidation :markPx]))
          price (finite-number (:px fill))
          size (some-> (finite-number (:sz fill)) js/Math.abs)
          sign (fill-side-sign fill)]
      (cond-> {:liquidated-user (liquidated-user fill)}
        mark (assoc :mark-px mark)
        (and mark price size sign (pos? size))
        (assoc :size size
               :notional-at-mark (* mark size)
               :improvement-usd (* sign (- mark price) size))))))

(defn summarize-counterparty-liquidations
  "One summary of several `counterparty-liquidation` entries, or nil for
  none: `{:count :liquidated-users :mark-px :improvement-usd
  :improvement-pct}`. The mark is size-weighted and the percentage is the
  improvement over the notional at mark."
  [entries]
  (when (seq entries)
    (let [priced (filter :notional-at-mark entries)
          size (reduce + 0 (map :size priced))
          notional (reduce + 0 (map :notional-at-mark priced))
          improvement (reduce + 0 (map :improvement-usd priced))
          lone-mark (when (= 1 (count entries)) (:mark-px (first entries)))]
      (cond-> {:count (count entries)
               :liquidated-users (vec (distinct (keep :liquidated-user entries)))}
        (pos? size) (assoc :mark-px (/ notional size)
                           :improvement-usd improvement
                           :improvement-pct (* 100 (/ improvement notional)))
        (and (zero? size) lone-mark) (assoc :mark-px lone-mark)))))

(defn own-liquidation-row?
  "True when a raw fill row liquidated `account-address`'s own position: a
  `Liquidated ...` dir, or a liquidation payload naming that account."
  [row account-address]
  (boolean
   (and (map? row)
        (or (own-liquidation-fill? row account-address)
            (some-> (:dir row) str str/lower-case (str/includes? "liquidat"))))))
