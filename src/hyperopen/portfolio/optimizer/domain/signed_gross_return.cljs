(ns hyperopen.portfolio.optimizer.domain.signed-gross-return
  "The exact maximum of mu'w over the encoded box, the gross cap and the net
  rows, for plans without a finite net target.

  Each asset splits into a long leg and a short leg off its forced base weight.
  With a units spent on long legs and b on short legs, the best return is
  fL(a) + fS(b), where each f fills its legs in descending marginal return: a
  concave piecewise-linear curve. The feasible (a, b) set is the polygon cut by
  the leg capacities, a + b <= gross room and the net window on a - b. A
  concave piecewise-linear function peaks at a vertex of the cells its
  breakpoints cut that polygon into, so evaluating every such vertex is exact.
  A greedy over legs is not: it can stop below the optimum when the net rows
  bind."
  (:require [hyperopen.portfolio.optimizer.coercion :as coercion]))

(def ^:private finite-number? coercion/finite-number?)

(def ^:private feasibility-slack 1e-10)

(defn- base-weight
  [lower upper]
  (cond
    (and (finite-number? lower) (pos? lower)) lower
    (and (finite-number? upper) (neg? upper)) upper
    :else 0))

(defn- legs
  [expected-returns lower-bounds upper-bounds sign]
  (->> (map (fn [expected-return lower upper]
              (let [base (base-weight lower upper)]
                (if (pos? sign)
                  {:capacity (max 0 (- upper base)) :marginal-return expected-return}
                  {:capacity (max 0 (- base lower)) :marginal-return (- expected-return)})))
            expected-returns
            lower-bounds
            upper-bounds)
       (filter #(pos? (:capacity %)))
       (sort-by :marginal-return >)))

(defn- fill-curve
  [legs]
  (reduce (fn [curve {:keys [capacity marginal-return]}]
            (let [{:keys [units value]} (peek curve)]
              (conj curve {:units (+ units capacity)
                           :value (+ value (* capacity marginal-return))})))
          [{:units 0 :value 0}]
          legs))

(defn- curve-capacity
  [curve]
  (:units (peek curve)))

(defn- curve-value
  [curve units]
  (let [units* (min (max units 0) (curve-capacity curve))]
    (reduce (fn [_ [{x0 :units y0 :value} {x1 :units y1 :value}]]
              (when (<= units* x1)
                (reduced (if (> x1 x0)
                           (+ y0 (* (- y1 y0) (/ (- units* x0) (- x1 x0))))
                           y0))))
            0
            (partition 2 1 curve))))

(defn- candidate-points
  [long-units short-units gross-room net-lines]
  (concat
   (for [a long-units b short-units] [a b])
   (for [a long-units
         b (cond-> (map #(- a %) net-lines)
             (finite-number? gross-room) (conj (- gross-room a)))]
     [a b])
   (for [b short-units
         a (cond-> (map #(+ b %) net-lines)
             (finite-number? gross-room) (conj (- gross-room b)))]
     [a b])
   (when (finite-number? gross-room)
     (for [n net-lines]
       [(/ (+ gross-room n) 2) (/ (- gross-room n) 2)]))))

(defn- feasible-point?
  [[a b] long-capacity short-capacity gross-room net-lower net-upper]
  (and (<= (- feasibility-slack) a (+ long-capacity feasibility-slack))
       (<= (- feasibility-slack) b (+ short-capacity feasibility-slack))
       (<= (+ a b) (+ gross-room feasibility-slack))
       (<= (- net-lower feasibility-slack) (- a b) (+ net-upper feasibility-slack))))

(defn- net-window
  [encoded-constraints]
  (let [target (:net-target encoded-constraints)
        {:keys [min max]} (:net-exposure encoded-constraints)]
    (if (finite-number? target)
      [target target]
      [(if (finite-number? min) min js/Number.NEGATIVE_INFINITY)
       (if (finite-number? max) max js/Number.POSITIVE_INFINITY)])))

(defn- gross-limit
  [encoded-constraints]
  (or (get-in encoded-constraints [:gross-exposure :max])
      (reduce + 0 (map (fn [lower upper]
                         (max (js/Math.abs lower) (js/Math.abs upper)))
                       (:lower-bounds encoded-constraints)
                       (:upper-bounds encoded-constraints)))))

(defn max-return
  "The LP maximum of mu'w subject to the encoded box, sum|w| <= gross max and
  net min <= sum w <= net max. nil when no weights satisfy them."
  [{:keys [expected-returns encoded-constraints]}]
  (let [lower-bounds (:lower-bounds encoded-constraints)
        upper-bounds (:upper-bounds encoded-constraints)
        base-weights (mapv base-weight lower-bounds upper-bounds)
        gross-room (- (gross-limit encoded-constraints)
                      (reduce + 0 (map js/Math.abs base-weights)))
        base-net (reduce + 0 base-weights)
        [net-min net-max] (net-window encoded-constraints)
        net-lower (- net-min base-net)
        net-upper (- net-max base-net)
        long-curve (fill-curve (legs expected-returns lower-bounds upper-bounds 1))
        short-curve (fill-curve (legs expected-returns lower-bounds upper-bounds -1))
        long-capacity (curve-capacity long-curve)
        short-capacity (curve-capacity short-curve)
        net-lines (filter finite-number? [net-lower net-upper])]
    (when (and (seq expected-returns)
               (finite-number? gross-room))
      (let [values (->> (candidate-points (map :units long-curve)
                                          (map :units short-curve)
                                          gross-room
                                          net-lines)
                        (filter #(feasible-point? % long-capacity short-capacity
                                                  gross-room net-lower net-upper))
                        (map (fn [[a b]]
                               (+ (curve-value long-curve a)
                                  (curve-value short-curve b)))))]
        (when (seq values)
          (+ (reduce + 0 (map * expected-returns base-weights))
             (reduce max values)))))))
