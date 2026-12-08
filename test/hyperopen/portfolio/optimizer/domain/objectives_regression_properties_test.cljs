(ns hyperopen.portfolio.optimizer.domain.objectives-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.domain.objectives :as objectives]))

(defn- transpose-product
  [a]
  (let [n (count (first a))]
    (mapv (fn [i]
            (mapv (fn [j]
                    (reduce + 0 (map #(* (nth % i) (nth % j)) a)))
                  (range n)))
          (range n))))

(def ^:private frontier-instance-gen
  (gen/let [n (gen/choose 2 6)
            returns (gen/vector (gen/fmap #(/ % 1000) (gen/choose -1000 1500)) n)
            diagonal? gen/boolean
            factors (gen/vector (gen/vector (gen/fmap #(/ % 100) (gen/choose -100 100)) n) (inc n))
            variances (gen/vector (gen/fmap #(/ % 100) (gen/choose 5 150)) n)
            cap-step (gen/choose 0 10)
            frontier-points (gen/one-of [(gen/choose 2 80) (gen/choose -5 120) (gen/return nil)])]
    (let [ids (mapv #(str "asset-" %) (range n))
          floor-cap (/ 1 n)
          max-asset-weight (+ floor-cap (* (- 1 floor-cap) (/ cap-step 10)))
          covariance (if diagonal?
                       (mapv (fn [i] (mapv #(if (= i %) (nth variances i) 0) (range n))) (range n))
                       (let [gram (transpose-product factors)]
                         (mapv (fn [i] (update (nth gram i) i + 0.01)) (range n))))]
      {:instrument-ids ids
       :expected-returns returns
       :covariance covariance
       :frontier-points frontier-points
       :encoded-constraints (constraints/encode-constraints
                             {:universe (mapv (fn [id] {:instrument-id id}) ids)
                              :constraints {:long-only? true
                                            :max-asset-weight max-asset-weight}})})))

(defn- display-plan
  [instance kind]
  (objectives/build-display-frontier-plan
   (-> instance
       (dissoc :frontier-points)
       (assoc :objective (cond-> {:kind kind}
                           (some? (:frontier-points instance))
                           (assoc :frontier-points (:frontier-points instance)))))))

(defn- expected-point-count
  [frontier-points]
  (-> (or frontier-points objectives/default-frontier-point-count) (max 2) (min 80)))

(deftest every-return-seeking-objective-gets-the-minimum-risk-display-sweep-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [instance frontier-instance-gen
                               kind (gen/elements [:max-sharpe :target-volatility :target-return])]
                  (let [reference (display-plan instance :minimum-variance)
                        plan (display-plan instance kind)]
                    (and (some? plan)
                         (= :ok (:status plan))
                         (= :frontier-sweep (:strategy plan))
                         (= kind (get-in plan [:selection-objective :kind]))
                         (= (:problems reference) (:problems plan))
                         (seq (:problems plan))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest display-sweep-anchors-at-minimum-risk-then-raises-the-return-floor-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [instance frontier-instance-gen
                               kind (gen/elements [:max-sharpe :target-volatility])]
                  (let [problems (:problems (display-plan instance kind))
                        [anchor & floors] problems
                        floor-values (map #(get-in % [:inequalities 0 :lower]) floors)]
                    (and (= (expected-point-count (:frontier-points instance)) (count problems))
                         (= :return-tilted (:objective-kind anchor))
                         (every? #(= 0 (:return-tilt %)) problems)
                         (or (not-every? #(= :target-return (:objective-kind %)) floors)
                             (= 1 (count floors))
                             (apply <= floor-values))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
