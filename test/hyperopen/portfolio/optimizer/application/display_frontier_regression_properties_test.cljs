(ns hyperopen.portfolio.optimizer.application.display-frontier-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.display-frontier :as display-frontier]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.infrastructure.osqp :as osqp]))

(def ^:private instrument-ids
  ["perp:BTC" "perp:ETH" "perp:SOL"])

(def ^:private positive-weight-gen
  (gen/fmap #(/ % 4) (gen/choose 1 40)))

(def ^:private signed-weight-gen
  (gen/fmap #(/ % 10) (gen/choose -20 20)))

(def ^:private instrument-id-gen
  (gen/elements instrument-ids))

(def ^:private id-subset-gen
  (gen/fmap (comp vec distinct) (gen/vector instrument-id-gen 0 3)))

(def ^:private override-gen
  (gen/map instrument-id-gen
           (gen/hash-map :max-long-weight positive-weight-gen
                         :max-short-weight positive-weight-gen)
           {:max-elements 3}))

(def ^:private net-exposure-gen
  (gen/fmap (fn [[a b]] {:min (min a b) :max (max a b)})
            (gen/tuple signed-weight-gen signed-weight-gen)))

(def ^:private constraint-entry-gens
  {:long-only? gen/boolean
   :gross-leverage positive-weight-gen
   :max-asset-weight positive-weight-gen
   :max-turnover positive-weight-gen
   :net-exposure net-exposure-gen
   :per-asset-overrides override-gen
   :per-perp-leverage-caps override-gen
   :rebalance-tolerance (gen/elements [0 0.001 0.01])
   :include-spot? gen/boolean
   :blocklist id-subset-gen
   :held-position-locks id-subset-gen})

(def ^:private constraints-map-gen
  (gen/bind (gen/vector gen/boolean (count constraint-entry-gens))
            (fn [present-flags]
              (let [chosen (keep (fn [[present? [k g]]]
                                   (when present? [k g]))
                                 (map vector present-flags constraint-entry-gens))]
                (gen/fmap #(zipmap (map first chosen) %)
                          (apply gen/tuple (map second chosen)))))))

(def ^:private constraints-gen
  (gen/one-of [(gen/return nil) constraints-map-gen]))

(deftest reference-frontier-constraints-relax-only-held-position-locks-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [constraints* constraints-gen]
                  (let [reference (display-frontier/reference-frontier-constraints constraints*)
                        source (or constraints* {})]
                    (and (map? reference)
                         (not (contains? reference :held-position-locks))
                         (= (set (remove #{:held-position-locks} (keys source)))
                            (set (keys reference)))
                         (every? (fn [k] (= (get source k) (get reference k)))
                                 (keys reference))
                         (= reference
                            (display-frontier/reference-frontier-constraints reference))
                         (if (contains? source :held-position-locks)
                           true
                           (= source reference))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private shortable-universe
  (mapv (fn [instrument-id]
          {:instrument-id instrument-id
           :market-type :perp
           :shortable? true})
        instrument-ids))

(def ^:private current-weights-gen
  (gen/fmap #(zipmap instrument-ids %)
            (gen/vector signed-weight-gen (count instrument-ids))))

(defn- encode
  [constraints* current-weights]
  (constraints/encode-constraints
   {:universe shortable-universe
    :current-weights current-weights
    :constraints constraints*}))

(deftest reference-frontier-keeps-every-unlocked-asset-opportunity-set-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [constraints* constraints-map-gen
                               current-weights current-weights-gen]
                  (let [locked (set (:held-position-locks constraints*))
                        constrained (encode constraints* current-weights)
                        reference (encode (display-frontier/reference-frontier-constraints
                                           constraints*)
                                          current-weights)
                        bounds-by-id (fn [encoded]
                                       (zipmap (:instrument-ids encoded)
                                               (map vector
                                                    (:lower-bounds encoded)
                                                    (:upper-bounds encoded))))
                        constrained-bounds (bounds-by-id constrained)
                        reference-bounds (bounds-by-id reference)]
                    (and (= (:long-only? constrained) (:long-only? reference))
                         (= (:gross-exposure constrained) (:gross-exposure reference))
                         (= (:max-turnover constrained) (:max-turnover reference))
                         (= (:net-exposure constrained) (:net-exposure reference))
                         (empty? (:locked-weights reference))
                         (every? (fn [instrument-id]
                                   (= (get constrained-bounds instrument-id)
                                      (get reference-bounds instrument-id)))
                                 (remove locked (keys constrained-bounds)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private solve-batch-gen
  (gen/vector (gen/hash-map :delay-ms (gen/elements [nil 0 1 2])
                            :reject? (gen/frequency [[5 (gen/return false)]
                                                     [1 (gen/return true)]]))
              1 8))

(defn- settle-after
  [delay-ms f]
  (if (nil? delay-ms)
    (.then (js/Promise.resolve nil) f)
    (js/Promise. (fn [resolve _]
                   (js/setTimeout #(resolve nil) delay-ms)))))

(defn- instrumented-shared-module-solve
  [tracker plan-by-id]
  (fn [problem]
    (let [{:keys [delay-ms reject?]} (get plan-by-id (:id problem))]
      (swap! tracker (fn [{:keys [in-flight max-in-flight] :as t}]
                       (assoc t
                              :in-flight (inc in-flight)
                              :max-in-flight (max max-in-flight (inc in-flight))
                              :started (conj (:started t) (:id problem)))))
      (-> (settle-after delay-ms (fn [_] nil))
          (.then (fn [_]
                   (swap! tracker update :in-flight dec)
                   (if reject?
                     (throw (ex-info "solve failed" {:id (:id problem)}))
                     {:status :solved :id (:id problem)})))))))

(defn- run-solve-batch
  [batch]
  (let [tracker (atom {:in-flight 0 :max-in-flight 0 :started []})
        plan-by-id (zipmap (range) batch)
        original-solve @#'osqp/solve-on-shared-module
        outcomes (atom [])]
    (set! osqp/solve-on-shared-module
          (instrumented-shared-module-solve tracker plan-by-id))
    (-> (js/Promise.all
         (clj->js
          (map-indexed (fn [idx _]
                         (-> (osqp/solve {:id idx})
                             (.then (fn [value] (swap! outcomes conj [idx :ok value]) nil)
                                    (fn [_] (swap! outcomes conj [idx :rejected]) nil))))
                       batch)))
        (.then (fn [_]
                 {:batch batch
                  :tracker @tracker
                  :outcomes (sort-by first @outcomes)}))
        (.finally (fn []
                    (set! osqp/solve-on-shared-module original-solve))))))

(defn- serialized-batch-outcome?
  [{:keys [batch tracker outcomes]}]
  (and (= 1 (:max-in-flight tracker))
       (zero? (:in-flight tracker))
       (= (vec (range (count batch))) (:started tracker))
       (= (count batch) (count outcomes))
       (every? (fn [[idx status value]]
                 (if (:reject? (nth batch idx))
                   (= :rejected status)
                   (and (= :ok status) (= idx (:id value)))))
               outcomes)))

(deftest osqp-solves-never-overlap-on-the-shared-module-property-test
  (async done
    (let [batches (gen/sample solve-batch-gen 40)]
      (-> (reduce (fn [chain batch]
                    (.then chain
                           (fn [failures]
                             (.then (run-solve-batch batch)
                                    (fn [outcome]
                                      (if (serialized-batch-outcome? outcome)
                                        failures
                                        (conj failures outcome)))))))
                  (js/Promise.resolve [])
                  batches)
          (.then (fn [failures]
                   (is (zero? (count failures)) (pr-str (first failures)))
                   (done))
                 (fn [err]
                   (is false (str "Unexpected error: " err))
                   (done)))))))
