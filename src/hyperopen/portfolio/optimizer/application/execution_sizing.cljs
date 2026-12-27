(ns hyperopen.portfolio.optimizer.application.execution-sizing
  "Position-aware sizing for staged execution legs.

  The rebalance preview sizes every leg as |delta notional| / price, where the weight
  comes from the clearinghouse position value and the price from a separate mark
  source. When the two diverge, a leg meant to shrink or close a perp position can
  trade more than is held and open the opposite side. This namespace classifies how a
  leg changes the held position and caps a shrinking leg at the held size, so the plan
  can mark it reduce-only and size a full exit from the position itself.")

(def min-order-notional-usd
  "Smallest order notional the venue accepts, in USD."
  10)

(defn- sign-of
  [x]
  (when (and (number? x) (not (js/isNaN x)))
    (cond
      (pos? x) 1
      (neg? x) -1
      :else 0)))

(defn- side-sign
  [side]
  (case side
    :buy 1
    :sell -1
    nil))

(defn position-effect
  "How a perp leg changes the held position, from the held size (or current weight)
  and the target weight: :increase adds on the held side or opens from flat, :reduce
  shrinks toward zero without crossing it, :flip crosses zero. nil for spot legs and
  whenever the side or either weight is unknown."
  [row]
  (let [held (sign-of (if (number? (:current-signed-size row))
                        (:current-signed-size row)
                        (:current-weight row)))
        target (sign-of (:target-weight row))
        side (side-sign (:side row))]
    (when (and (= :perp (:instrument-type row)) held target side)
      (cond
        (zero? held) :increase
        (= side held) :increase
        (or (zero? target) (= target held)) :reduce
        :else :flip))))

(defn reduce-only-leg?
  "True when a leg provably only shrinks a held perp position, so the venue can enforce
  that it never opens the opposite side."
  [row]
  (= :reduce (position-effect row)))

(defn- non-negative-number?
  [x]
  (and (number? x) (not (js/isNaN x)) (not (neg? x))))

(defn- capped-quantity
  [quantity cap close?]
  (cond
    close? cap
    (number? quantity) (min quantity cap)
    :else quantity))

(declare scale-cost)

(defn- with-quantity
  "The row at `quantity`, its notional and cost scaled with it, so a capped leg
  shows what it will actually trade."
  [row quantity]
  (let [before (:quantity row)
        factor (when (and (number? before) (pos? before) (number? quantity)) (/ quantity before))]
    (cond-> (assoc row :quantity quantity)
      (and factor (not= 1 factor) (number? (:delta-notional-usd row))) (update :delta-notional-usd * factor)
      (and factor (not= 1 factor) (map? (:cost row))) (update :cost scale-cost factor))))

(defn sized-row
  "Caps a shrinking leg at what is held. A perp leg that reduces a position whose
  signed size is known never trades more than |size|, and a full exit (target weight
  0) trades exactly |size|. A spot sell never sells more than the available
  (unheld) balance, and a full spot exit sells exactly that balance. A capped leg's
  notional and cost follow its quantity. Other legs pass through unchanged."
  [row]
  (let [held (when (number? (:current-signed-size row))
               (js/Math.abs (:current-signed-size row)))
        available (:current-available-size row)
        close? (and (number? (:target-weight row))
                    (zero? (:target-weight row)))]
    (cond
      (and (reduce-only-leg? row) (non-negative-number? held) (pos? held))
      (with-quantity row (capped-quantity (:quantity row) held close?))

      (and (= :spot (:instrument-type row))
           (= :sell (:side row))
           (non-negative-number? available))
      (with-quantity row (capped-quantity (:quantity row) available close?))

      :else row)))

(def ^:private scaled-cost-keys
  [:notional-usd :estimated-slippage-usd :estimated-fee-usd :maker-fee-usd :spread-usd :impact-usd])

(defn scale-cost
  "A row cost estimate for `factor` times the notional: every dollar figure
   scales, the bps and price figures do not."
  [cost factor]
  (reduce (fn [acc k]
            (if (number? (get acc k))
              (update acc k * factor)
              acc))
          cost
          scaled-cost-keys))

(defn cost-total
  "Sum of the dollar cost `k` across `rows`, missing values counted as zero."
  [rows k]
  (reduce + 0 (map #(or (get-in % [:cost k]) 0) rows)))
