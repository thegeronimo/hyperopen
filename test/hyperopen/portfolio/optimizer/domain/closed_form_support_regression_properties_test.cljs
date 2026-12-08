(ns hyperopen.portfolio.optimizer.domain.closed-form-support-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.domain.closed-form-support :as support]
            [hyperopen.portfolio.optimizer.instrument-keyed-codec :as codec]))

(def ^:private grid-value-gen
  (gen/fmap #(/ % 10) (gen/choose -20 20)))

(def ^:private bound-entry-gen
  (gen/frequency [[1 (gen/return nil)]
                  [3 grid-value-gen]]))

(defn- bound-vector-gen
  [n]
  (gen/one-of [(gen/return nil)
               (gen/vector bound-entry-gen 0 (+ n 2))]))

(def ^:private weights-and-bounds-gen
  (gen/bind (gen/choose 1 6)
            (fn [n]
              (gen/tuple (gen/vector grid-value-gen n)
                         (bound-vector-gen n)
                         (bound-vector-gen n)))))

(defn- diagonal-covariance
  [n]
  (mapv (fn [i] (mapv (fn [j] (if (= i j) 0.04 0)) (range n))) (range n)))

(defn- validate
  [weights lower-bounds upper-bounds]
  (support/validate-solution
   {:weights weights
    :net-target (reduce + 0 weights)
    :objective {:kind :minimum-variance}
    :expected-returns (vec (repeat (count weights) 0.1))
    :covariance (diagonal-covariance (count weights))
    :encoded-constraints {:lower-bounds lower-bounds
                          :upper-bounds upper-bounds}}))

(defn- bound-at
  [bounds index]
  (when (< index (count bounds))
    (nth bounds index)))

(defn- reference-bound-violated?
  [weights lower-bounds upper-bounds]
  (boolean
   (some (fn [index]
           (let [weight (nth weights index)
                 lower (bound-at lower-bounds index)
                 upper (bound-at upper-bounds index)]
             (or (and (number? lower) (< weight lower))
                 (and (number? upper) (> weight upper)))))
         (range (count weights)))))

(defn- reported-bound-violated?
  [result]
  (boolean (some #(= :bound-violated (:code %)) (:violations result))))

(deftest bound-violation-is-reported-iff-some-indexed-bound-is-crossed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[weights lower-bounds upper-bounds] weights-and-bounds-gen]
                  (= (reference-bound-violated? weights lower-bounds upper-bounds)
                     (reported-bound-violated? (validate weights lower-bounds upper-bounds)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest truncating-the-other-bound-vector-never-masks-a-violation-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[weights lower-bounds upper-bounds] weights-and-bounds-gen
                               keep-lower gen/nat
                               keep-upper gen/nat]
                  (let [short-lower (vec (take keep-lower lower-bounds))
                        short-upper (vec (take keep-upper upper-bounds))]
                    (and (or (not (reference-bound-violated? weights nil upper-bounds))
                             (reported-bound-violated? (validate weights short-lower upper-bounds)))
                         (or (not (reference-bound-violated? weights lower-bounds nil))
                             (reported-bound-violated? (validate weights lower-bounds short-upper)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private non-sequential-views-gen
  (gen/one-of [gen/small-integer
               (gen/double* {:infinite? false :NaN? false})
               gen/string-alphanumeric
               gen/boolean
               (gen/elements [:views :abc :perp:BTC])
               (gen/map (gen/elements [:note :label :count])
                        gen/string-alphanumeric
                        {:max-elements 3})]))

(deftest worker-boundary-passes-non-sequential-views-through-unchanged-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [views non-sequential-views-gen]
                  (let [message {:return-model {:views views}}]
                    (= message (codec/normalize-worker-boundary message)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private instrument-id-gen
  (gen/fmap #(str "perp:" %) (gen/elements ["BTC" "ETH" "SOL" "HYPE" "xyz:ORCL"])))

(def ^:private view-weights-gen
  (gen/map instrument-id-gen grid-value-gen {:max-elements 4}))

(deftest worker-boundary-stringifies-weights-of-sequential-views-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [string-keyed (gen/vector view-weights-gen 0 3)]
                  (let [keyword-keyed (mapv (fn [weights]
                                              {:weights (into {}
                                                              (map (fn [[id w]] [(keyword id) w]))
                                                              weights)})
                                            string-keyed)
                        normalized (codec/normalize-worker-boundary
                                    {:return-model {:views keyword-keyed}})]
                    (= (mapv (fn [weights] {:weights weights}) string-keyed)
                       (get-in normalized [:return-model :views])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
