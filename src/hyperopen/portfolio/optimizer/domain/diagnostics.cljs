(ns hyperopen.portfolio.optimizer.domain.diagnostics
  (:require [hyperopen.portfolio.optimizer.domain.math :as math]
            [hyperopen.portfolio.optimizer.domain.risk :as risk]))

(defn- abs-num
  [value]
  (js/Math.abs value))

(defn exposure-summary
  [weights]
  (reduce (fn [acc weight]
            (let [weight* (or weight 0)]
              (cond
                (pos? weight*)
                (-> acc
                    (update :long-exposure + weight*)
                    (update :gross-exposure + weight*)
                    (update :net-exposure + weight*))

                (neg? weight*)
                (-> acc
                    (update :short-exposure + (- weight*))
                    (update :gross-exposure + (- weight*))
                    (update :net-exposure + weight*))

                :else acc)))
          {:long-exposure 0
           :short-exposure 0
           :gross-exposure 0
           :net-exposure 0}
          weights))

(defn- gross
  [weights]
  (reduce + 0 (map abs-num weights)))

(defn- effective-n
  "Effective number of positions, (Σ|w|)² / Σw². Reads the same for a book
  and for any levered or signed copy of it, and is 1/Σw² for a long-only book
  summing to one."
  [weights]
  (let [denom (reduce + 0 (map #(* % %) weights))]
    (when (pos? denom)
      (let [gross* (gross weights)]
        (/ (* gross* gross*) denom)))))

(defn- turnover
  [current target]
  (* 0.5
     (reduce + 0
             (map (fn [a b]
                    (abs-num (- b a)))
                  current
                  target))))

(def ^:private binding-tolerance
  1e-6)

(defn- binding-constraints
  [{:keys [instrument-ids target-weights lower-bounds upper-bounds]}]
  (->> (map vector instrument-ids target-weights lower-bounds upper-bounds)
       (mapcat (fn [[id weight lower upper]]
                 (concat
                  (when (and (number? lower)
                             (<= (abs-num (- weight lower)) binding-tolerance))
                    [{:instrument-id id
                      :constraint :lower-bound
                      :weight weight
                      :bound lower}])
                  (when (and (number? upper)
                             (<= (abs-num (- weight upper)) binding-tolerance))
                    [{:instrument-id id
                      :constraint :upper-bound
                      :weight weight
                      :bound upper}]))))
       vec))

(defn- rescale-to-gross
  [weights target-gross]
  (let [gross* (gross weights)]
    (if (zero? gross*)
      weights
      (mapv #(/ (* % target-gross) gross*) weights))))

(defn- perturb
  "Moves the size of position `idx` by `delta` (a fraction of equity) on its
  own side, never through zero, then rescales the book back to its original
  gross exposure. A long-only book summing to one is perturbed and
  renormalized exactly as before; a short leg grows or shrinks as a short,
  and a levered or near-zero-net book keeps its own scale."
  [weights idx delta]
  (rescale-to-gross
   (mapv (fn [i weight]
           (if (= i idx)
             (let [side (if (neg? weight) -1 1)]
               (* side (max 0 (+ (abs-num weight) delta))))
             weight))
         (range)
         weights)
   (gross weights)))

(defn weight-sensitivity
  [{:keys [instrument-ids weights expected-returns shock top-n]}]
  (let [shock* (or shock 0.01)
        base-return (math/portfolio-return weights expected-returns)
        top-indexes (->> (map-indexed vector weights)
                         (sort-by (fn [[_ weight]] (- (abs-num weight))))
                         (take (or top-n 5))
                         (map first))]
    (mapv (fn [idx]
            (let [down (perturb weights idx (- shock*))
                  up (perturb weights idx shock*)]
              {:instrument-id (nth instrument-ids idx)
               :base-expected-return base-return
               :down-expected-return (math/portfolio-return down expected-returns)
               :up-expected-return (math/portfolio-return up expected-returns)
               :shock shock*}))
          top-indexes)))

(defn- weight-sensitivity-by-instrument
  [opts]
  (into {}
        (map (fn [{:keys [instrument-id] :as row}]
               [instrument-id (dissoc row :instrument-id)]))
        (weight-sensitivity opts)))

(defn portfolio-diagnostics
  [{:keys [target-weights current-weights covariance expected-returns] :as opts}]
  (let [exposure (exposure-summary target-weights)]
    (cond-> (merge exposure
                   {:effective-n (effective-n target-weights)
                    :max-weight (apply max (map abs-num target-weights))
                    :turnover (turnover current-weights target-weights)
                    :binding-constraints (binding-constraints opts)
                    :covariance-conditioning (risk/covariance-conditioning covariance)
                    :covariance-plausibility (risk/covariance-plausibility
                                              covariance
                                              (:instrument-ids opts))})
      (seq expected-returns)
      (assoc :weight-sensitivity-by-instrument
             (weight-sensitivity-by-instrument
              {:instrument-ids (:instrument-ids opts)
               :weights target-weights
               :expected-returns expected-returns
               :shock 0.01
               :top-n 5})))))
