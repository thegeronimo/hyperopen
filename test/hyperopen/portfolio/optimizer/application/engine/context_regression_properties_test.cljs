(ns hyperopen.portfolio.optimizer.application.engine.context-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.engine.context :as engine-context]
            [hyperopen.portfolio.optimizer.domain.returns :as returns]
            [hyperopen.portfolio.optimizer.domain.risk :as risk]))

(def ^:private candidate-instrument-ids
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:HYPE"])

(def ^:private instrument-ids-gen
  (gen/fmap (fn [[n shuffled]]
              (vec (sort (take n shuffled))))
            (gen/tuple (gen/choose 1 3)
                       (gen/shuffle candidate-instrument-ids))))

(def ^:private return-step-gen
  (gen/fmap #(/ % 1000) (gen/choose -150 150)))

(defn- wiggled-series
  [instrument-index raw-steps]
  (vec (map-indexed (fn [i step]
                      (+ step (* 0.01 (mod (+ i instrument-index) 3))))
                    raw-steps)))

(defn- series-by-instrument-gen
  [instrument-ids]
  (gen/bind (gen/choose 5 15)
            (fn [length]
              (gen/fmap (fn [raw-by-index]
                          (into {}
                                (map-indexed (fn [k [instrument-id raw]]
                                               [instrument-id (wiggled-series k raw)]))
                                (map vector instrument-ids raw-by-index)))
                        (gen/vector (gen/vector return-step-gen length)
                                    (count instrument-ids))))))

(def ^:private freshness-gen
  (gen/hash-map :as-of-ms (gen/choose 0 100000000)
                :oldest-common-ms (gen/choose 0 1000)
                :latest-common-ms (gen/choose 0 1000)
                :age-ms (gen/choose 0 100000)
                :stale? gen/boolean))

(defn- history-for
  [series-by-instrument freshness]
  (let [length (count (val (first series-by-instrument)))]
    {:calendar (vec (range (inc length)))
     :return-calendar (vec (range 1 (inc length)))
     :return-series-by-instrument series-by-instrument
     :funding-by-instrument (into {}
                                  (map (fn [instrument-id]
                                         [instrument-id {:source :missing-market-funding-history
                                                         :annualized-carry 0}]))
                                  (keys series-by-instrument))
     :freshness freshness}))

(defn- view-gen
  [instrument-ids]
  (gen/fmap (fn [[instrument-id view-return confidence]]
              {:id (str "view-" instrument-id)
               :kind :absolute
               :instrument-id instrument-id
               :weights {instrument-id 1}
               :return view-return
               :confidence confidence})
            (gen/tuple (gen/elements instrument-ids)
                       (gen/fmap #(/ % 100) (gen/choose -50 50))
                       (gen/fmap #(/ % 100) (gen/choose 5 95)))))

(defn- prior-weights-gen
  [instrument-ids]
  (gen/fmap (fn [raw]
              (let [total (reduce + raw)]
                (zipmap instrument-ids (map #(/ % total) raw))))
            (gen/vector (gen/choose 1 10) (count instrument-ids))))

(def ^:private risk-model-gen
  (gen/elements [{:kind :sample-covariance}
                 {:kind :diagonal-shrink}]))

(defn- return-model-gen
  [instrument-ids]
  (gen/one-of [(gen/return {:kind :historical-mean})
               (gen/fmap (fn [views]
                           {:kind :black-litterman
                            :views (vec (vals (into {} (map (juxt :instrument-id identity)) views)))})
                         (gen/vector (view-gen instrument-ids) 0 2))]))

(def ^:private constraints-gen
  (gen/hash-map :long-only? gen/boolean
                :max-asset-weight (gen/fmap #(/ % 10) (gen/choose 1 10))
                :gross-min (gen/fmap #(/ % 10) (gen/choose 0 10))
                :gross-max (gen/fmap #(/ % 10) (gen/choose 10 30))
                :net-min (gen/fmap #(/ % 10) (gen/choose -10 0))))

(def ^:private request-gen
  (gen/bind instrument-ids-gen
            (fn [instrument-ids]
              (gen/let [series (series-by-instrument-gen instrument-ids)
                        freshness freshness-gen
                        risk-model risk-model-gen
                        return-model (return-model-gen instrument-ids)
                        prior-weights (prior-weights-gen instrument-ids)
                        periods-per-year (gen/elements [10 52 365])
                        constraints constraints-gen]
                {:universe (mapv (fn [instrument-id] {:instrument-id instrument-id})
                                 instrument-ids)
                 :risk-model risk-model
                 :return-model return-model
                 :periods-per-year periods-per-year
                 :constraints constraints
                 :history (history-for series freshness)
                 :black-litterman-prior {:source :market-cap
                                         :weights-by-instrument prior-weights}}))))

(defn- reset-return-input-memos!
  []
  (vreset! @#'engine-context/ui-risk-result-memo nil)
  (vreset! @#'engine-context/expected-return-inputs-memo nil)
  (vreset! @#'engine-context/baseline-return-inputs-memo nil))

(defn- with-risk-estimate-count
  [f]
  (let [calls (atom 0)
        estimate risk/estimate-risk-model
        value (with-redefs [risk/estimate-risk-model (fn [opts]
                                                       (swap! calls inc)
                                                       (estimate opts))]
                (f))]
    {:value value :estimates @calls}))

(defn- cold
  [helper request]
  (reset-return-input-memos!)
  (helper request))

(def ^:private return-input-helpers
  {:expected engine-context/expected-return-inputs-by-instrument
   :baseline engine-context/baseline-expected-return-inputs-by-instrument})

(defn- cached-across-variants?
  [helper request variant]
  (reset-return-input-memos!)
  (let [{:keys [value estimates]} (with-risk-estimate-count
                                    #(let [first-value (helper request)
                                           second-value (helper variant)]
                                       [first-value second-value]))
        [first-value second-value] value]
    (and (identical? first-value second-value)
         (<= estimates 1))))

(deftest expected-return-inputs-reuse-cache-across-constraints-only-changes-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request request-gen
                               constraints constraints-gen]
                  (cached-across-variants? (:expected return-input-helpers)
                                           request
                                           (assoc request :constraints constraints))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest baseline-return-inputs-reuse-cache-across-constraints-only-changes-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request request-gen
                               constraints constraints-gen]
                  (cached-across-variants? (:baseline return-input-helpers)
                                           request
                                           (assoc request :constraints constraints))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- single-field-edit-gen
  [request]
  (let [instrument-ids (mapv :instrument-id (:universe request))]
    (gen/one-of
     [(gen/fmap #(assoc-in request [:history :return-series-by-instrument] %)
                (series-by-instrument-gen instrument-ids))
      (gen/fmap #(assoc request :risk-model %) risk-model-gen)
      (gen/fmap #(assoc request :return-model %) (return-model-gen instrument-ids))
      (gen/fmap #(assoc-in request [:black-litterman-prior :weights-by-instrument] %)
                (prior-weights-gen instrument-ids))
      (gen/fmap #(assoc request :periods-per-year %) (gen/elements [10 52 365]))
      (gen/fmap #(assoc request :constraints %) constraints-gen)
      (gen/fmap #(assoc-in request [:history :freshness] %) freshness-gen)])))

(def ^:private sibling-requests-gen
  (gen/bind request-gen
            (fn [request]
              (gen/fmap #(into [request] %)
                        (gen/vector (single-field-edit-gen request) 1 3)))))

(deftest return-inputs-memo-is-transparent-against-cold-computation-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [requests sibling-requests-gen
                               order (gen/vector (gen/tuple (gen/elements [:expected :baseline])
                                                            (gen/choose 0 3))
                                                 3 8)]
                  (let [pick (fn [i] (nth requests (mod i (count requests))))
                        expected-cold (mapv (fn [[kind i]]
                                              (cold (get return-input-helpers kind) (pick i)))
                                            order)
                        _ (reset-return-input-memos!)
                        warm (mapv (fn [[kind i]]
                                     ((get return-input-helpers kind) (pick i)))
                                   order)]
                    (= expected-cold warm))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest return-inputs-ignore-history-freshness-per-helper-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request request-gen
                               freshness freshness-gen
                               kind (gen/elements [:expected :baseline])]
                  (cached-across-variants? (get return-input-helpers kind)
                                           request
                                           (assoc-in request [:history :freshness] freshness))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest both-return-input-helpers-share-one-risk-estimate-across-freshness-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request request-gen
                               freshness freshness-gen
                               baseline-first? gen/boolean]
                  (reset-return-input-memos!)
                  (let [variant (assoc-in request [:history :freshness] freshness)
                        [first-helper second-helper] (if baseline-first?
                                                       [:baseline :expected]
                                                       [:expected :baseline])
                        {:keys [estimates]} (with-risk-estimate-count
                                              #(do ((get return-input-helpers first-helper) request)
                                                   ((get return-input-helpers second-helper) variant)))]
                    (<= estimates 1))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- current-portfolio-request
  [request current-weights]
  (assoc request
         :objective {:kind :minimum-variance}
         :current-portfolio {:capital {:nav-usdc 10000}
                             :by-instrument (into {}
                                                  (map (fn [[instrument-id weight]]
                                                         [instrument-id {:instrument-id instrument-id
                                                                         :weight weight}]))
                                                  current-weights)}
         :current-portfolio-history (:history request)
         :warnings []))

(def ^:private black-litterman-current-request-gen
  (gen/bind request-gen
            (fn [request]
              (let [instrument-ids (mapv :instrument-id (:universe request))]
                (gen/let [views (gen/vector (view-gen instrument-ids) 1 2)
                          weights (prior-weights-gen instrument-ids)]
                  (current-portfolio-request
                   (assoc request :return-model
                          {:kind :black-litterman
                           :views (vec (vals (into {} (map (juxt :instrument-id identity)) views)))})
                   weights))))))

(defn- near?
  [a b]
  (< (js/Math.abs (- a b)) 1e-9))

(defn- current-returns-by-instrument
  [context]
  (let [analysis (:current-portfolio-analysis context)]
    (zipmap (:instrument-ids analysis) (:expected-returns analysis))))

(deftest current-portfolio-scores-with-effective-black-litterman-returns-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request black-litterman-current-request-gen]
                  (let [context (engine-context/optimization-context request)
                        effective (get-in context [:return-result :expected-returns-by-instrument])
                        current (current-returns-by-instrument context)]
                    (and (seq effective)
                         (every? (fn [[instrument-id effective-return]]
                                   (near? effective-return (get current instrument-id)))
                                 effective)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest current-portfolio-return-matches-dot-of-weights-and-effective-returns-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request black-litterman-current-request-gen]
                  (let [context (engine-context/optimization-context request)
                        effective (get-in context [:return-result :expected-returns-by-instrument])
                        analysis (:current-portfolio-analysis context)
                        reference (reduce + (map (fn [instrument-id weight]
                                                   (* weight (get effective instrument-id 0)))
                                                 (:instrument-ids analysis)
                                                 (:weights analysis)))
                        actual (reduce + (map * (:weights analysis) (:expected-returns analysis)))]
                    (near? reference actual))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest current-portfolio-uses-historical-baseline-without-black-litterman-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request request-gen
                               weights-seed (gen/vector (gen/choose 1 10) 3)]
                  (let [instrument-ids (mapv :instrument-id (:universe request))
                        weights (zipmap instrument-ids weights-seed)
                        request* (current-portfolio-request
                                  (assoc request :return-model {:kind :historical-mean})
                                  weights)
                        context (engine-context/optimization-context request*)
                        baseline (:expected-returns-by-instrument
                                  (returns/estimate-expected-returns
                                   {:return-model {:kind :historical-mean}
                                    :periods-per-year (:periods-per-year request*)
                                    :history (:history request*)}))
                        current (current-returns-by-instrument context)]
                    (every? (fn [[instrument-id baseline-return]]
                              (near? baseline-return (get current instrument-id)))
                            baseline))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
