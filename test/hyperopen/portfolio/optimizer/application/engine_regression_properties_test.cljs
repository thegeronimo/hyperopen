(ns hyperopen.portfolio.optimizer.application.engine-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.application.engine.context :as engine-context]
            [hyperopen.portfolio.optimizer.application.engine.solve :as engine-solve]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.defaults :as defaults]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.infrastructure.solver-adapter :as solver-adapter]))

(def ^:private day-ms
  86400000)

(def ^:private tolerance
  1.0e-6)

(defn- close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* tolerance (max 1 (js/Math.abs expected))))))

(def ^:private step-ratio-gen
  (gen/fmap #(/ % 1000) (gen/choose 900 1100)))

(defn- price-path-gen
  [length]
  (gen/let [start (gen/choose 1 1000)
            ratios (gen/vector step-ratio-gen (dec length))]
    (vec (reductions * start ratios))))

(defn- candles
  [time-key prices]
  (mapv (fn [index price]
          {time-key (* (inc index) day-ms)
           :close (str price)})
        (range)
        prices))

(def ^:private coin-pool
  ["BTC" "ETH" "SOL" "HYPE" "DOGE" "AVAX" "LINK" "ARB"])

(def ^:private default-universe-case-gen
  (gen/let [n (gen/choose 3 6)
            coins (gen/fmap #(vec (take n %)) (gen/shuffle coin-pool))
            length (gen/choose 4 8)
            paths (gen/vector (price-path-gen length) n)
            nav (gen/choose 1000 1000000)]
    {:coins coins
     :length length
     :paths paths
     :nav nav}))

(defn- default-draft-request
  [{:keys [coins length paths nav]}]
  (request-builder/build-engine-request
   {:draft (assoc (defaults/default-draft)
                  :id "default-draft-property"
                  :universe (mapv (fn [coin]
                                    {:instrument-id (str "perp:" coin)
                                     :market-type :perp
                                     :coin coin
                                     :shortable? true})
                                  coins))
    :current-portfolio {:capital {:nav-usdc nav}
                        :by-instrument {}}
    :history-data {:candle-history-by-coin (zipmap coins (map #(candles :time %) paths))
                   :funding-history-by-coin {}}
    :market-cap-by-coin {}
    :as-of-ms (* (+ 2 length) day-ms)}))

(defn- invested-within-net-band?
  [weights net-min net-max]
  (let [net (reduce + 0 weights)
        gross (reduce + 0 (map js/Math.abs weights))]
    (and (<= (- net-min 1.0e-4) net (+ net-max 1.0e-4))
         (<= (- net-min 1.0e-4) gross)
         (boolean (some #(< 0.01 (js/Math.abs %)) weights)))))

(deftest untouched-default-draft-plan-never-solves-to-all-cash-property-test
  (let [{:keys [net-min net-max]} (:constraints (defaults/default-draft))
        result (tc/quick-check
                100
                (prop/for-all [universe-case default-universe-case-gen]
                  (let [solver-plan (:solver-plan (engine-context/optimization-context
                                                   (default-draft-request universe-case)))
                        solved (engine-solve/solve-plan solver-plan
                                                        solver-adapter/solve-with-quadprog)]
                    (and (pos? net-min)
                         (= :ok (:status solver-plan))
                         (seq solved)
                         (every? (fn [{:keys [status weights]}]
                                   (and (= :solved status)
                                        (invested-within-net-band? weights net-min net-max)))
                                 solved)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private selected-coins
  ["BTC" "ETH"])

(def ^:private weight-gen
  (gen/fmap #(/ % 100) (gen/choose 1 50)))

(def ^:private current-marker-case-gen
  (gen/let [btc-weight weight-gen
            eth-weight weight-gen
            hype-weight (gen/fmap #(/ % 100) (gen/choose 0 100))
            btc-path (price-path-gen 4)
            eth-path (price-path-gen 4)
            hype-path (gen/let [start (gen/choose 1 1000)
                                ratios (gen/vector (gen/fmap #(/ % 100) (gen/choose 30 300)) 3)]
                        (vec (reductions * start ratios)))]
    {:btc-weight btc-weight
     :eth-weight eth-weight
     :hype-weight hype-weight
     :btc-path btc-path
     :eth-path eth-path
     :hype-path hype-path}))

(defn- exposure
  [coin weight]
  {:instrument-id (str "perp:" coin)
   :market-type :perp
   :coin coin
   :weight weight
   :signed-notional-usdc (* 10000 weight)
   :abs-notional-usdc (* 10000 weight)})

(defn- current-marker-request
  [{:keys [btc-weight eth-weight hype-weight btc-path eth-path hype-path]} include-hype?]
  (let [held (cond-> [(exposure "BTC" btc-weight)
                      (exposure "ETH" eth-weight)]
               include-hype? (conj (exposure "HYPE" hype-weight)))
        selected-history {"BTC" (candles :time-ms btc-path)
                          "ETH" (candles :time-ms eth-path)}]
    (request-builder/build-engine-request
     {:draft (fixtures/sample-draft
              {:id "current-marker-property"
               :universe (mapv (fn [coin]
                                 {:instrument-id (str "perp:" coin)
                                  :market-type :perp
                                  :coin coin})
                               selected-coins)
               :return-model {:kind :historical-mean}
               :risk-model {:kind :sample-covariance}
               :objective {:kind :minimum-variance}
               :constraints {:long-only? true :max-asset-weight 1}})
      :current-portfolio {:capital {:nav-usdc 10000}
                          :exposures held
                          :by-instrument (into {}
                                               (map (juxt :instrument-id identity))
                                               held)}
      :history-data {:candle-history-by-coin selected-history
                     :funding-history-by-coin {}
                     :current-portfolio-history-data
                     {:candle-history-by-coin (cond-> selected-history
                                                include-hype?
                                                (assoc "HYPE" (candles :time-ms hype-path)))
                      :funding-history-by-coin {}}}
      :market-cap-by-coin {}
      :as-of-ms (* 6 day-ms)})))

(defn- run-with-target
  [request target-weights]
  (engine/run-optimization
   request
   {:solve-problem (fn [_problem]
                     {:status :solved
                      :solver :fixture-solver
                      :weights target-weights})}))

(deftest current-marker-ignores-holdings-outside-the-selected-universe-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [marker-case current-marker-case-gen]
                  (let [target [0.5 0.5]
                        with-outside (run-with-target (current-marker-request marker-case true) target)
                        selected-only (run-with-target (current-marker-request marker-case false) target)]
                    (and (= :solved (:status with-outside))
                         (= #{"perp:BTC" "perp:ETH"}
                            (set (keys (:current-portfolio-weights-by-instrument with-outside)))
                            (set (keys (:current-portfolio-weights-by-instrument selected-only))))
                         (close? (:current-volatility selected-only)
                                 (:current-volatility with-outside))
                         (close? (:current-expected-return selected-only)
                                 (:current-expected-return with-outside))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest current-marker-holding-the-target-book-sits-on-the-target-point-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [marker-case current-marker-case-gen]
                  (let [first-run (run-with-target (current-marker-request marker-case true) [0.5 0.5])
                        [btc-target eth-target] (:target-weights first-run)
                        held-at-target (assoc marker-case
                                              :btc-weight btc-target
                                              :eth-weight eth-target)
                        run (run-with-target (current-marker-request held-at-target true) [0.5 0.5])]
                    (and (= :solved (:status first-run))
                         (= :solved (:status run))
                         (close? (:volatility run) (:current-volatility run))
                         (close? (:expected-return run) (:current-expected-return run))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
