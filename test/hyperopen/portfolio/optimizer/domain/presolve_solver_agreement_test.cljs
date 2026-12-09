(ns hyperopen.portfolio.optimizer.domain.presolve-solver-agreement-test
  "The presolve and the rows a plan hands the solver describe the same request:
  net-range codes bind only objectives that read net, a finite net target
  replaces the stored net range, the Equal Risk gross target stays inside a
  band typed with more than 4 decimals, a cent-rounded gross floor clears the
  capacity check it was derived from, and the display frontier tops out at the
  true maximum return."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.domain.encoded-rows :as rows]
            [hyperopen.portfolio.optimizer.domain.equal-risk-presolve :as er-presolve]
            [hyperopen.portfolio.optimizer.domain.objectives :as objectives]
            [hyperopen.portfolio.optimizer.domain.signed-gross-return :as signed-gross-return]))

(defn- perp [coin side]
  {:instrument-id (str "perp:" coin) :market-type :perp :coin coin
   :shortable? true :position-side side})

(defn- covariance [n]
  (vec (for [i (range n)] (vec (for [j (range n)] (if (= i j) 0.04 0.01))))))

(defn- encode [universe constraint-map]
  (constraints/encode-constraints {:universe universe :current-weights {}
                                   :constraints constraint-map}))

(defn- plan-for [kind encoded]
  (let [n (count (:instrument-ids encoded))]
    (objectives/build-solver-plan {:objective {:kind kind}
                                   :instrument-ids (:instrument-ids encoded)
                                   :expected-returns (vec (repeat n 0.1))
                                   :covariance (covariance n)
                                   :encoded-constraints encoded})))

(deftest net-range-codes-do-not-reject-objectives-that-ignore-net-test
  (testing "an all-short book under the default net pin 1/1"
    (let [encoded (encode [(perp "BTC" :short) (perp "ETH" :short)]
                          {:long-only? false :gross-leverage 1.0
                           :net-exposure {:min 1.0 :max 1.0} :net-band-pct 0
                           :max-asset-weight 0.5})]
      (is (= [:sum-upper-below-net-min] (mapv :code (:violations encoded))))
      (doseq [kind [:equal-risk :inverse-volatility]]
        (is (= :ok (:status (plan-for kind encoded))) (name kind)))
      (doseq [kind [:minimum-variance :max-sharpe]]
        (is (= [:sum-upper-below-net-min]
               (mapv :code (get-in (plan-for kind encoded) [:details :violations])))
            (name kind)))))
  (testing "a gross max below the net pin, without Long only"
    (let [encoded (encode [(perp "BTC" :long) (perp "ETH" :long)]
                          {:long-only? false :gross-leverage 0.5
                           :net-exposure {:min 1.0 :max 1.0} :net-band-pct 0
                           :max-asset-weight 0.5})]
      (doseq [kind [:equal-risk :inverse-volatility]]
        (is (= :ok (:status (plan-for kind encoded))) (name kind)))
      (is (= :infeasible (:status (plan-for :minimum-variance encoded))))))
  (testing "under Long only the net target binds every objective"
    (let [encoded (encode [(perp "BTC" :long) (perp "ETH" :long)]
                          {:long-only? true :gross-leverage 0.5 :max-asset-weight 0.5})]
      (doseq [kind [:equal-risk :inverse-volatility :minimum-variance]]
        (is (some #(= :gross-below-required-net (:code %))
                  (get-in (plan-for kind encoded) [:details :violations]))
            (name kind)))))
  (testing "a code outside the net range still rejects every objective"
    (let [encoded (encode [(perp "BTC" :short) (perp "ETH" :short)]
                          {:long-only? false :gross-leverage -1.0
                           :net-exposure {:min 1.0 :max 1.0} :max-asset-weight 0.5})]
      (let [codes (set (map :code (get-in (plan-for :equal-risk encoded) [:details :violations])))]
        (is (contains? codes :gross-max-negative))
        (is (not-any? codes objectives/net-range-violation-codes))))))

(deftest a-net-target-replaces-the-stored-net-range-in-the-rows-test
  (let [encoded (encode [(perp "BTC" :long) (perp "ETH" :long)]
                        {:long-only? true :gross-leverage 1.0 :net-band-pct 0
                         :net-exposure {:min 0.5 :max 0.8} :max-asset-weight 0.9})
        problem (get-in (plan-for :minimum-variance encoded) [:problems 0])]
    (is (= :ok (:status encoded)))
    (is (= [] (rows/net-inequalities encoded 2)))
    (is (nil? (rows/net-row-bounds encoded)))
    (is (= [1] (mapv :target (:equalities problem))))
    (is (not-any? #(= :net-exposure (:code %)) (:inequalities problem)))))

(def ^:private gross-target-codes
  #{:equal-risk-gross-target-above-max :equal-risk-gross-target-below-floor})

(defn- equal-risk-presolve [gross-max gross-floor]
  (let [encoded (encode [(perp "BTC" :long) (perp "ETH" :long)]
                        (cond-> {:long-only? false :gross-leverage gross-max
                                 :net-exposure {:min 1.0 :max 1.0} :net-band-pct 0
                                 :max-asset-weight 2.0}
                          gross-floor (assoc :gross-floor gross-floor)))]
    (er-presolve/presolve encoded (covariance 2))))

(deftest equal-risk-gross-target-stays-inside-a-finely-typed-band-test
  (doseq [[gross-max gross-floor] [[1.23456 nil] [1.00004 1.00004] [1.23456 1.23451]]]
    (let [result (equal-risk-presolve gross-max gross-floor)
          gross (get-in result [:targets :gross])]
      (is (= :ok (:status result)) (pr-str [gross-max gross-floor (:violations result)]))
      (is (empty? (filter (comp gross-target-codes :code) (:violations result))))
      (is (<= (or gross-floor 0) gross gross-max) (pr-str gross)))))

(defn- snap-down-to-cent [value]
  (/ (js/Math.floor (+ (* value 100) 1e-9)) 100))

(deftest a-cent-rounded-floor-clears-the-capacity-check-test
  (let [coins (mapv #(str "C" %) (range 10))
        universe (mapv #(perp % :long) coins)
        base {:long-only? false :gross-leverage 2.0 :net-exposure {:min 0.0 :max 1.0}
              :net-band-pct 0 :max-asset-weight 0.1}
        capacity (:gross-capacity (encode universe base))
        floor (snap-down-to-cent capacity)
        encoded (encode universe (assoc base :gross-floor floor))]
    (is (< capacity floor))
    (is (= [] (:violations encoded)))
    (is (= :ok (:status encoded)))
    (is (some #(= :gross-floor-exceeds-capacity (:code %))
              (:violations (encode universe (assoc base :gross-floor (+ capacity 1e-6))))))
    (is (some #(= :gross-floor-above-gross-max (:code %))
              (:violations (encode universe (assoc base :gross-floor 0.5 :gross-leverage 0.4999)))))))

(def ^:private short-a-long-b
  [(perp "A" :short) (perp "B" :long)])

(defn- two-asset-encoded [gross net-exposure]
  (encode short-a-long-b {:long-only? false :gross-leverage gross :net-exposure net-exposure
                          :max-long-weight 1 :max-short-weight 1}))

(defn- grid-lp-max [mus gross {net-min :min net-max :max}]
  (let [steps 200
        values (for [i (range (inc steps)) j (range (inc steps))
                     :let [wa (- (/ i steps)) wb (/ j steps) net (+ wa wb)]
                     :when (and (<= (+ (- wa) wb) (+ gross 1e-12))
                                (or (nil? net-min) (>= net (- net-min 1e-12)))
                                (or (nil? net-max) (<= net (+ net-max 1e-12))))]
                 (+ (* (first mus) wa) (* (second mus) wb)))]
    (when (seq values) (reduce max values))))

(deftest frontier-max-return-is-the-lp-maximum-test
  (testing "net rows that make the greedy stop short"
    (doseq [[mus net expected] [[[-0.10 0.05] {:min 0.5 :max 1} 0.0625]
                                [[-0.01 0.05] {:max 0} 0.03]]]
      (let [encoded (two-asset-encoded 1 net)
            observed (signed-gross-return/max-return {:expected-returns mus
                                                      :encoded-constraints encoded})
            plan (objectives/build-display-frontier-plan
                  {:objective {:kind :max-sharpe :frontier-points 10}
                   :instrument-ids (:instrument-ids encoded)
                   :expected-returns mus
                   :covariance [[0.04 0] [0 0.04]]
                   :encoded-constraints encoded})
            top-floor (->> (:problems plan)
                           (mapcat :inequalities)
                           (keep #(when (= :target-return (:code %)) (:lower %)))
                           (reduce max js/Number.NEGATIVE_INFINITY))]
        (is (< (js/Math.abs (- expected observed)) 1e-12) (pr-str [mus net observed]))
        (is (< (js/Math.abs (- expected top-floor)) 1e-12) (pr-str [mus net top-floor])))))
  (testing "nil when the net rows cannot be met"
    (is (nil? (signed-gross-return/max-return
               {:expected-returns [0.1 0.1]
                :encoded-constraints (two-asset-encoded 1 {:min 1.5})}))))
  (testing "matches a brute-force LP over random returns and net windows"
    (let [cents (gen/fmap #(/ % 100) (gen/choose -100 100))
          result (tc/quick-check
                  60
                  (prop/for-all [mu-a cents mu-b cents gross (gen/fmap #(/ % 100) (gen/choose 10 200))
                                 lo cents width (gen/fmap #(/ % 100) (gen/choose 0 100))]
                    (let [net {:min lo :max (+ lo width)}
                          expected (grid-lp-max [mu-a mu-b] gross net)
                          observed (signed-gross-return/max-return
                                    {:expected-returns [mu-a mu-b]
                                     :encoded-constraints (two-asset-encoded gross net)})]
                      (if (nil? expected)
                        (nil? observed)
                        (and (some? observed)
                             (< (js/Math.abs (- expected observed)) 1e-9))))))]
      (is (true? (:pass? result)) (pr-str (select-keys result [:shrunk :fail]))))))
