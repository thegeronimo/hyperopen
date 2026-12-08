(ns hyperopen.portfolio.optimizer.domain.exposure-reachability-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.domain.exposure-reachability :as reachability]
            [hyperopen.portfolio.optimizer.domain.objectives :as objectives]
            [hyperopen.portfolio.optimizer.infrastructure.wire :as wire]))

(defn- cents
  [lo hi]
  (gen/fmap #(/ % 100) (gen/choose lo hi)))

(def ^:private long-asset-gen
  (gen/let [inner (gen/one-of [(gen/return 0) (cents 0 20)])
            width (cents 1 100)]
    {:side :long :lower inner :upper (+ inner width)}))

(def ^:private short-asset-gen
  (gen/let [inner (gen/one-of [(gen/return 0) (cents -20 0)])
            width (cents 1 100)]
    {:side :short :lower (- inner width) :upper inner}))

(def ^:private straddling-asset-gen
  (gen/let [lower (cents -100 -1)
            upper (cents 1 100)]
    {:side :straddle :lower lower :upper upper}))

(def ^:private single-signed-box-gen
  (gen/vector (gen/frequency [[3 long-asset-gen] [2 short-asset-gen]]) 1 8))

(def ^:private any-box-gen
  (gen/vector (gen/frequency [[3 long-asset-gen] [2 short-asset-gen] [1 straddling-asset-gen]]) 1 8))

(defn- presolve
  [box {:keys [net-min net-max q gross-floor gross-max]}]
  (reachability/violations
   {:instrument-ids (mapv #(str "asset-" %) (range (count box)))
    :lower-bounds (mapv :lower box)
    :upper-bounds (mapv :upper box)
    :net-limits (cond-> {}
                  (some? net-min) (assoc :min net-min)
                  (some? net-max) (assoc :max net-max))
    :net-band-pct q
    :gross-floor gross-floor
    :gross-max gross-max
    :long-only? false
    :net-band-encodable? (every? #(not= :straddle (:side %)) box)}))

(def ^:private witness-scenario-gen
  (gen/let [box any-box-gen
            fractions (gen/vector (gen/choose 0 100) 8)
            floor-fraction (gen/choose 0 100)
            ceiling-slack (cents 0 200)
            q (gen/one-of [(gen/return 0) (cents 0 100)])
            min-slack (gen/one-of [(gen/return nil) (cents 0 100)])
            max-slack (gen/one-of [(gen/return nil) (cents 0 100)])]
    (let [weights (mapv (fn [{:keys [lower upper]} f]
                          (+ lower (* (/ f 100) (- upper lower))))
                        box
                        fractions)
          gross (reduce + (map js/Math.abs weights))
          net (reduce + weights)]
      {:box box
       :limits {:gross-floor (* gross (/ floor-fraction 100))
                :gross-max (+ gross ceiling-slack)
                :q q
                :net-min (when min-slack (- (+ net (* q gross)) min-slack))
                :net-max (when max-slack (+ (- net (* q gross)) max-slack))}})))

(deftest presolve-never-rejects-a-request-with-a-feasible-witness-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [box limits]} witness-scenario-gen]
                  (= [] (presolve box limits))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- side-capacity
  [box side]
  (let [members (filter #(= side (:side %)) box)]
    (if (= :long side)
      [(reduce + 0 (map :lower members)) (reduce + 0 (map :upper members))]
      [(reduce + 0 (map #(- (:upper %)) members)) (reduce + 0 (map #(- (:lower %)) members))])))

(defn- solve-2x2
  [[a1 b1 c1] [a2 b2 c2]]
  (let [det (- (* a1 b2) (* a2 b1))]
    (when (> (js/Math.abs det) 1e-12)
      [(/ (- (* c1 b2) (* c2 b1)) det)
       (/ (- (* a1 c2) (* a2 c1)) det)])))

(defn- polygon-vertices
  [half-planes]
  (let [lines (mapcat (fn [{:keys [a b lo hi]}]
                        (cond-> []
                          (some? lo) (conj [a b lo])
                          (some? hi) (conj [a b hi])))
                      half-planes)
        inside? (fn [[l s]]
                  (every? (fn [{:keys [a b lo hi]}]
                            (let [v (+ (* a l) (* b s))]
                              (and (or (nil? lo) (>= v (- lo 1e-9)))
                                   (or (nil? hi) (<= v (+ hi 1e-9))))))
                          half-planes))]
    (->> (for [p lines q lines] (solve-2x2 p q))
         (remove nil?)
         (filter inside?))))

(defn- reachable-net-range
  [box glo ghi]
  (let [[l-min l-max] (side-capacity box :long)
        [s-min s-max] (side-capacity box :short)
        vertices (polygon-vertices [{:a 1 :b 0 :lo l-min :hi l-max}
                                    {:a 0 :b 1 :lo s-min :hi s-max}
                                    {:a 1 :b 1 :lo glo :hi ghi}])
        nets (map (fn [[l s]] (- l s)) vertices)]
    (when (seq nets)
      [(apply min nets) (apply max nets)])))

(def ^:private detection-scenario-gen
  (gen/let [box single-signed-box-gen
            glo (cents 0 400)
            ceiling-gap (cents 0 400)
            net-a (cents -300 300)
            net-width (cents 0 200)
            sides (gen/elements [:both :min-only :max-only])]
    {:box box
     :limits {:gross-floor glo
              :gross-max (+ glo ceiling-gap)
              :q 0
              :net-min (when (not= :max-only sides) net-a)
              :net-max (when (not= :min-only sides) (+ net-a net-width))}}))

(def ^:private separation
  1e-6)

(defn- expected-direction
  [box {:keys [gross-floor gross-max net-min net-max]}]
  (when-let [[lo hi] (reachable-net-range box gross-floor gross-max)]
    (cond
      (and (some? net-max) (> lo (+ net-max separation))) :net-above-band
      (and (some? net-min) (< hi (- net-min separation))) :net-below-band
      (and (or (nil? net-max) (<= lo net-max))
           (or (nil? net-min) (>= hi net-min))) :reachable
      :else :borderline)))

(deftest presolve-rejects-exactly-the-unreachable-single-signed-requests-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [box limits]} detection-scenario-gen]
                  (let [violations (presolve box limits)
                        expected (expected-direction box limits)]
                    (case expected
                      nil (= [] violations)
                      :reachable (= [] violations)
                      :borderline true
                      (and (= 1 (count violations))
                           (= expected (:direction (first violations)))
                           (= :net-unreachable-given-sides (:code (first violations))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private remediation-scenario-gen
  (gen/let [{:keys [box limits]} detection-scenario-gen
            q (gen/one-of [(gen/return 0) (cents 0 50)])]
    {:box box :limits (assoc limits :q q)}))

(deftest suggested-remediation-values-clear-the-presolve-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [box limits]} remediation-scenario-gen]
                  (let [violation (first (presolve box limits))
                        floor-fix (:max-feasible-gross-floor violation)
                        band-fix (:min-feasible-net-band-pct violation)]
                    (and (or (not (number? floor-fix))
                             (= [] (presolve box (assoc limits :gross-floor floor-fix))))
                         (or (not (number? band-fix))
                             (= [] (presolve box (assoc limits :q band-fix))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest presolve-verdicts-keep-their-enum-values-across-the-worker-boundary-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [box limits]} detection-scenario-gen]
                  (let [violations (presolve box limits)
                        payload {:status :infeasible
                                 :reason :constraint-presolve
                                 :details {:violations violations}}
                        delivered (wire/normalize-worker-boundary
                                   (js->clj (wire/clj->worker-boundary payload)
                                            :keywordize-keys true))
                        enum-fields (juxt :code :direction :driver :constraint-code)]
                    (= (mapv enum-fields violations)
                       (mapv enum-fields (get-in delivered [:details :violations]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private thin-opposite-side-request-gen
  (gen/let [dominant-caps (gen/vector (cents 20 100) 2 6)
            thin-caps (gen/vector (cents 0 5) 1 2)
            floor-share (gen/choose 60 99)
            ceiling-slack (cents 0 100)
            band-gap-share (gen/choose 5 90)
            band-width (gen/one-of [(gen/return nil) (cents 0 100)])
            dominant-side (gen/elements [:long :short])]
    (let [thin-side (if (= :long dominant-side) :short :long)
          dominant-capacity (reduce + dominant-caps)
          thin-capacity (reduce + thin-caps)
          gross-floor (+ (* dominant-capacity (/ floor-share 100)) thin-capacity)
          forced-net (- gross-floor (* 2 thin-capacity))
          band-edge (* forced-net (- 1 (/ band-gap-share 100)))
          caps (concat (map vector (repeat dominant-side) dominant-caps)
                       (map vector (repeat thin-side) thin-caps))
          universe (vec (map-indexed (fn [idx [side cap]]
                                       {:instrument-id (str "perp:A" idx)
                                        :market-type :perp
                                        :position-side side
                                        :cap cap})
                                     caps))
          net-exposure (if (= :long dominant-side)
                         (cond-> {:max band-edge}
                           band-width (assoc :min (- band-edge band-width)))
                         (cond-> {:min (- band-edge)}
                           band-width (assoc :max (+ (- band-edge) band-width))))]
      {:universe universe
       :dominant-side dominant-side
       :constraints {:long-only? false
                     :gross-leverage (+ gross-floor ceiling-slack)
                     :gross-floor gross-floor
                     :net-exposure net-exposure
                     :per-asset-overrides (into {}
                                                (map (fn [{:keys [instrument-id cap]}]
                                                       [instrument-id {:max-weight cap}]))
                                                universe)}})))

(defn- request-box
  [universe]
  (mapv (fn [{:keys [position-side cap]}]
          (if (= :long position-side)
            {:side :long :lower 0 :upper cap}
            {:side :short :lower (- cap) :upper 0}))
        universe))

(deftest net-row-objectives-reject-an-unreachable-net-band-through-encoded-constraints-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [universe dominant-side] request-constraints :constraints}
                               thin-opposite-side-request-gen
                               kind (gen/elements (vec objectives/net-row-objective-kinds))]
                  (let [ids (mapv :instrument-id universe)
                        n (count ids)
                        encoded (constraints/encode-constraints
                                 {:universe (mapv #(dissoc % :cap) universe)
                                  :current-weights (zipmap ids (repeat 0))
                                  :constraints request-constraints})
                        oracle (expected-direction (request-box universe)
                                                   {:gross-floor (:gross-floor request-constraints)
                                                    :gross-max (:gross-leverage request-constraints)
                                                    :net-min (get-in request-constraints [:net-exposure :min])
                                                    :net-max (get-in request-constraints [:net-exposure :max])})
                        plan (objectives/build-solver-plan
                              {:objective {:kind kind :target-return 0.01 :target-volatility 0.2}
                               :instrument-ids (:instrument-ids encoded)
                               :expected-returns (mapv #(* 0.05 (inc %)) (range n))
                               :covariance (mapv (fn [i] (mapv #(if (= i %) (* 0.04 (inc i)) 0) (range n)))
                                                 (range n))
                               :encoded-constraints encoded})
                        violations (get-in plan [:details :violations])]
                    (and (= (if (= :long dominant-side) :net-above-band :net-below-band) oracle)
                         (= :ok (:status encoded))
                         (= :infeasible (:status plan))
                         (= :constraint-presolve (:reason plan))
                         (some #(and (= :net-unreachable-given-sides (:code %))
                                     (= oracle (:direction %)))
                               violations)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
