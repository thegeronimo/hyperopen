(ns hyperopen.portfolio.optimizer.domain.black-litterman-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.black-litterman-preview :as preview]
            [hyperopen.portfolio.optimizer.application.engine.context :as engine-context]
            [hyperopen.portfolio.optimizer.domain.black-litterman :as black-litterman]))

(defn- close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1.0e-7 (max 1 (js/Math.abs expected))))))

(defn- ratio-gen
  [low high scale]
  (gen/fmap #(/ % scale) (gen/choose (* low scale) (* high scale))))

(def ^:private return-gen
  (ratio-gen -1 1 1000))

(def ^:private confidence-gen
  (ratio-gen 0.01 0.99 1000))

(def ^:private variance-gen
  (ratio-gen 0.001 1 1000))

(defn- asset-ids
  [n]
  (mapv #(str "perp:A" %) (range n)))

(defn- spd-covariance-gen
  [n]
  (gen/fmap (fn [entries]
              (let [a (partition n entries)]
                (mapv (fn [i]
                        (mapv (fn [j]
                                (+ (reduce + (map * (nth a i) (nth a j)))
                                   (if (= i j) 0.01 0)))
                              (range n)))
                      (range n))))
            (gen/vector (ratio-gen -0.5 0.5 1000) (* n n))))

(def ^:private no-view-case-gen
  (gen/bind (gen/choose 1 4)
            (fn [n]
              (gen/tuple (gen/return (asset-ids n))
                         (spd-covariance-gen n)
                         (gen/vector return-gen n)
                         (gen/vector (ratio-gen 0 1 100) n)
                         (gen/elements [nil []])))))

(deftest posterior-without-views-is-exactly-the-provided-prior-returns-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[ids covariance prior-returns prior-weights views] no-view-case-gen]
                  (= prior-returns
                     (:expected-returns
                      (black-litterman/posterior-returns
                       {:instrument-ids ids
                        :covariance covariance
                        :prior-weights prior-weights
                        :prior-returns prior-returns
                        :views views})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- clamp-confidence
  [c]
  (-> c (max 0.000001) (min 0.999999)))

(def ^:private confidence-spec-gen
  (gen/one-of
   [(gen/fmap (fn [c] {:fields {:confidence c} :effective c}) confidence-gen)
    (gen/fmap (fn [v] {:fields {:confidence-variance v} :effective (- 1 v)}) confidence-gen)
    (gen/return {:fields {} :effective 0.5})
    (gen/fmap (fn [c] {:fields {:confidence c} :effective (clamp-confidence c)})
              (gen/elements [0 1 -0.5 1.5 2]))]))

(def ^:private single-view-case-gen
  (gen/bind (gen/choose 1 4)
            (fn [n]
              (gen/tuple (gen/return (asset-ids n))
                         (gen/vector variance-gen n)
                         (gen/vector return-gen n)
                         (gen/choose 0 (dec n))
                         return-gen
                         confidence-spec-gen
                         (gen/elements [nil 0.025 0.05 0.25])))))

(deftest absolute-view-on-diagonal-covariance-blends-prior-and-view-by-confidence-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[ids variances prior-returns view-index q {:keys [fields effective]} tau] single-view-case-gen]
                  (let [n (count ids)
                        covariance (mapv (fn [i]
                                           (mapv (fn [j] (if (= i j) (nth variances i) 0))
                                                 (range n)))
                                         (range n))
                        viewed-id (nth ids view-index)
                        posterior (:expected-returns
                                   (black-litterman/posterior-returns
                                    {:instrument-ids ids
                                     :covariance covariance
                                     :prior-weights (vec (repeat n (/ 1 n)))
                                     :prior-returns prior-returns
                                     :tau tau
                                     :views [(merge {:id "view"
                                                    :kind :absolute
                                                    :instrument-id viewed-id
                                                    :weights {viewed-id 1}
                                                    :return q}
                                                   fields)]}))]
                    (every? (fn [i]
                              (close? (if (= i view-index)
                                        (+ (* (- 1 effective) (nth prior-returns i))
                                           (* effective q))
                                        (nth prior-returns i))
                                      (nth posterior i)))
                            (range n)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private general-view-case-gen
  (gen/bind (gen/choose 2 4)
            (fn [n]
              (gen/tuple (gen/return (asset-ids n))
                         (spd-covariance-gen n)
                         (gen/vector return-gen n)
                         (gen/vector (gen/elements [-1 0 0 1 0.5]) n)
                         return-gen
                         confidence-spec-gen
                         (gen/elements [nil 0.05 0.25])))))

(deftest single-view-portfolio-return-blends-prior-and-view-by-confidence-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[ids covariance prior-returns row q {:keys [fields effective]} tau] general-view-case-gen]
                  (let [row* (if (every? zero? row) (assoc row 0 1) row)
                        view-weights (into {} (keep (fn [[id w]] (when-not (zero? w) [id w])))
                                           (map vector ids row*))
                        posterior (:expected-returns
                                   (black-litterman/posterior-returns
                                    {:instrument-ids ids
                                     :covariance covariance
                                     :prior-weights (vec (repeat (count ids) 0))
                                     :prior-returns prior-returns
                                     :tau tau
                                     :views [(merge {:id "view"
                                                     :kind :relative
                                                     :weights view-weights
                                                     :return q}
                                                    fields)]}))
                        view-return (fn [returns] (reduce + (map * row* returns)))]
                    (close? (+ (* (- 1 effective) (view-return prior-returns))
                               (* effective q))
                            (view-return posterior)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private one-year-interval
  {:dt-days 365.2425
   :dt-years 1})

(defn- series-gen
  [length]
  (gen/fmap #(into [-0.05 0.05] %)
            (gen/vector (ratio-gen -0.1 0.1 1000) length)))

(defn- bl-request
  [ids series-by-id expected-by-id prior-weights views]
  (let [length (count (first (vals series-by-id)))]
    {:scenario-id "bl-regression-property"
     :universe (mapv (fn [id]
                       {:instrument-id id
                        :market-type :perp
                        :coin (subs id 5)
                        :shortable? true})
                     ids)
     :return-model {:kind :black-litterman
                    :views views}
     :risk-model {:kind :sample-covariance}
     :history {:calendar (vec (range (inc length)))
               :return-calendar (vec (range 1 (inc length)))
               :return-series-by-instrument series-by-id
               :expected-return-series-by-instrument
               (into {} (map (fn [[id r]] [id [r]])) expected-by-id)
               :expected-return-intervals-by-instrument
               (zipmap ids (repeat [one-year-interval]))
               :funding-by-instrument
               (zipmap ids (repeat {:source :missing-market-funding-history
                                    :annualized-carry 0}))}
     :black-litterman-prior {:source :fallback-equal-weight
                             :weights-by-instrument (zipmap ids prior-weights)}}))

(def ^:private engine-request-gen
  (gen/bind (gen/tuple (gen/choose 1 3) (gen/choose 3 6))
            (fn [[n length]]
              (let [ids (asset-ids n)]
                (gen/tuple (gen/return ids)
                           (gen/fmap #(zipmap ids %) (gen/vector (series-gen length) n))
                           (gen/fmap #(zipmap ids %) (gen/vector (ratio-gen -0.5 0.5 1000) n))
                           (gen/vector (ratio-gen 0 1 100) n)
                           return-gen
                           confidence-gen)))))

(deftest engine-posterior-without-views-equals-baseline-expected-returns-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[ids series-by-id expected-by-id prior-weights] engine-request-gen
                               views (gen/elements [nil []])]
                  (let [request (bl-request ids series-by-id expected-by-id prior-weights views)
                        baseline (engine-context/baseline-expected-return-inputs-by-instrument request)
                        effective (engine-context/expected-return-inputs-by-instrument request)]
                    (and (= (set ids) (set (keys baseline)))
                         (every? #(close? (get baseline %) (get effective %)) ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest single-asset-engine-and-preview-blend-baseline-toward-view-by-confidence-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[ids series-by-id expected-by-id prior-weights q confidence] engine-request-gen]
                  (let [id (first ids)
                        ids* [id]
                        request (bl-request ids*
                                            (select-keys series-by-id ids*)
                                            (select-keys expected-by-id ids*)
                                            (take 1 prior-weights)
                                            [{:id "view"
                                              :kind :absolute
                                              :instrument-id id
                                              :weights {id 1}
                                              :return q
                                              :confidence confidence}])
                        baseline (get (engine-context/baseline-expected-return-inputs-by-instrument request) id)
                        expected (+ (* (- 1 confidence) baseline) (* confidence q))
                        effective (get (engine-context/expected-return-inputs-by-instrument request) id)
                        row (first (:rows (preview/build-preview {:status :ready :request request})))]
                    (and (close? expected effective)
                         (close? baseline (:prior-return row))
                         (close? expected (:posterior-return row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private prior-returns-shape-gen
  (gen/elements [:valid :absent :too-short :too-long :not-a-number :infinite]))

(defn- shaped-prior-returns
  [shape prior-returns corrupt-index]
  (case shape
    :valid prior-returns
    :absent nil
    :too-short (vec (rest prior-returns))
    :too-long (conj prior-returns 0.01)
    :not-a-number (assoc prior-returns corrupt-index js/NaN)
    :infinite (assoc prior-returns corrupt-index js/Infinity)))

(defn- equilibrium-returns
  [risk-aversion covariance prior-weights]
  (mapv (fn [covariance-row]
          (* (or risk-aversion 1)
             (reduce + (map * covariance-row prior-weights))))
        covariance))

(defn- provenance-views
  [view-shape viewed-id q confidence]
  (case view-shape
    :none nil
    :matching [{:id "view"
                :kind :absolute
                :instrument-id viewed-id
                :weights {viewed-id 1}
                :return q
                :confidence confidence}]
    :unmatched [{:id "view"
                 :kind :absolute
                 :instrument-id "perp:ABSENT"
                 :weights {"perp:ABSENT" 1}
                 :return q
                 :confidence confidence}]))

(def ^:private prior-provenance-case-gen
  (gen/bind (gen/choose 1 4)
            (fn [n]
              (gen/hash-map :ids (gen/return (asset-ids n))
                            :covariance (spd-covariance-gen n)
                            :prior-returns (gen/vector return-gen n)
                            :prior-weights (gen/vector (ratio-gen 0.05 1 100) n)
                            :shape prior-returns-shape-gen
                            :index (gen/choose 0 (dec n))
                            :risk-aversion (gen/elements [nil 1 2.5 4])
                            :view-shape (gen/elements [:none :matching :unmatched])
                            :q return-gen
                            :confidence confidence-gen))))

(deftest prior-return-provenance-and-equilibrium-fallback-follow-prior-returns-validity-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [ids covariance prior-returns prior-weights shape index
                                       risk-aversion view-shape q confidence]}
                               prior-provenance-case-gen]
                  (let [valid? (= :valid shape)
                        prior (if valid?
                                prior-returns
                                (equilibrium-returns risk-aversion covariance prior-weights))
                        view-row (assoc (vec (repeat (count ids) 0)) index 1)
                        view-return (fn [returns] (reduce + (map * view-row returns)))
                        posterior (black-litterman/posterior-returns
                                   {:instrument-ids ids
                                    :covariance covariance
                                    :prior-weights prior-weights
                                    :prior-returns (shaped-prior-returns shape prior-returns index)
                                    :risk-aversion risk-aversion
                                    :views (provenance-views view-shape (nth ids index) q confidence)})
                        returns (:expected-returns posterior)]
                    (and (= (if valid? :provided :implied-equilibrium)
                            (get-in posterior [:diagnostics :prior-return-source]))
                         (= (count ids) (count returns))
                         (if (= :matching view-shape)
                           (close? (+ (* (- 1 confidence) (view-return prior))
                                      (* confidence q))
                                   (view-return returns))
                           (every? true? (map close? prior returns)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest engine-context-labels-baseline-prior-returns-and-weight-prior-source-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[ids series-by-id expected-by-id prior-weights q confidence] engine-request-gen
                               weight-prior-source (gen/elements [:market-cap
                                                                  :current-portfolio
                                                                  :fallback-equal-weight])
                               view-shape (gen/elements [:none :matching :unmatched])]
                  (let [request (-> (bl-request ids series-by-id expected-by-id prior-weights
                                                (provenance-views view-shape (first ids) q confidence))
                                    (assoc-in [:black-litterman-prior :source] weight-prior-source)
                                    (assoc :objective {:kind :minimum-variance}))
                        diagnostics (get-in (engine-context/optimization-context request)
                                            [:return-result :diagnostics])]
                    (and (= :baseline-expected-returns (:prior-return-source diagnostics))
                         (= weight-prior-source (:weight-prior-source diagnostics))
                         (= weight-prior-source (:prior-source diagnostics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
