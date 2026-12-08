(ns hyperopen.portfolio.optimizer.application.engine-long-only-book-test
  "Under Long only the published book is fully invested and inside its caps:
  a gross target below 1 is rejected before Equal Risk or Risk-weighted
  sizing could be scaled up past a cap, and an asset set Short or locked
  short makes the run infeasible instead of turning long."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.infrastructure.solver-adapter :as solver-adapter]))

(def ^:private history-data
  {:candle-history-by-coin
   {"BTC" [{:time-ms 0 :close "100"} {:time-ms 100 :close "101"} {:time-ms 200 :close "103.02"}
           {:time-ms 300 :close "106.1106"} {:time-ms 400 :close "104"}]
    "ETH" [{:time-ms 0 :close "100"} {:time-ms 100 :close "102"} {:time-ms 200 :close "103.02"}
           {:time-ms 300 :close "103.02"} {:time-ms 400 :close "107"}]
    "SOL" [{:time-ms 0 :close "100"} {:time-ms 100 :close "99"} {:time-ms 200 :close "104"}
           {:time-ms 300 :close "101"} {:time-ms 400 :close "105"}]}
   :funding-history-by-coin
   {"BTC" [{:time-ms 0 :funding-rate-raw 0.00001}]
    "ETH" [{:time-ms 0 :funding-rate-raw -0.00001}]
    "SOL" [{:time-ms 0 :funding-rate-raw 0.00001}]}})

(defn- perp [coin side]
  {:instrument-id (str "perp:" coin) :market-type :perp :coin coin
   :shortable? true :position-side side})

(defn- long-only-constraints [gross]
  (merge {:long-only? true
          :net-min 1
          :net-max 1
          :max-asset-weight 0.5
          :max-turnover nil
          :perp-leverage {"perp:BTC" {:max-weight 0.5}
                          "perp:ETH" {:max-weight 0.5}
                          "perp:SOL" {:max-weight 0.5}}
          :rebalance-tolerance 0.001}
         gross))

(defn- request [objective-kind universe constraints]
  (fixtures/sample-engine-request
   {:draft (fixtures/sample-draft
            {:id "long-only-book"
             :universe universe
             :return-model {:kind :historical-mean}
             :risk-model {:kind :sample-covariance}
             :objective {:kind objective-kind}
             :constraints constraints
             :execution-assumptions {:fallback-slippage-bps 20
                                     :prices-by-id {"perp:BTC" 100 "perp:ETH" 50 "perp:SOL" 20}}})
    :current-portfolio (fixtures/sample-current-portfolio
                        {:capital {:nav-usdc 10000}
                         :by-instrument {"perp:BTC" {:weight 0.2}}})
    :history-data history-data
    :market-cap-by-coin {}
    :as-of-ms 1000}))

(defn- run [objective-kind universe constraints]
  (engine/run-optimization (request objective-kind universe constraints)
                           {:solve-problem solver-adapter/solve-with-quadprog}))

(def ^:private all-long [(perp "BTC" :long) (perp "ETH" :long) (perp "SOL" :long)])

(deftest a-long-only-book-is-fully-invested-within-its-caps-test
  (doseq [kind [:inverse-volatility :equal-risk]]
    (testing (str (name kind) ": a gross target below 1 is rejected before it can be scaled up")
      (let [result (run kind all-long (long-only-constraints {:gross-min 0.5 :gross-max 0.5}))]
        (is (= :infeasible (:status result)))
        (is (some #(= :gross-below-required-net (:code %)) (get-in result [:details :violations])))))
    (testing (str (name kind) ": a gross band reaching below 1 solves fully invested, inside every cap")
      (let [result (run kind all-long (long-only-constraints {:gross-min 0.2 :gross-max 1.0 :max-asset-weight 0.4
                                                               :perp-leverage {"perp:BTC" {:max-weight 0.4}
                                                                               "perp:ETH" {:max-weight 0.4}
                                                                               "perp:SOL" {:max-weight 0.4}}}))
            weights (vals (:target-weights-by-instrument result))]
        (is (= :solved (:status result)) (pr-str (select-keys result [:status :reason :details])))
        (is (< (js/Math.abs (- 1 (reduce + 0 weights))) 1e-6))
        (is (every? #(<= 0 % (+ 0.4 1e-6)) weights)
            "the solve targets 1, so publishing never scales a weight past its cap")))))

(defn- encode [universe constraint-overrides current-weights]
  (constraints/encode-constraints
   {:universe universe
    :current-weights current-weights
    :constraints (merge {:long-only? true :max-asset-weight 1.0} constraint-overrides)}))

(deftest long-only-never-flips-a-short-test
  (testing "an asset set Short is a violation, not a long"
    (let [encoded (encode [(perp "BTC" :long) (perp "ETH" :short)] {} {})]
      (is (= :infeasible (:status encoded)))
      (is (= [{:code :long-only-short-requested :instrument-ids ["perp:ETH"]}]
             (mapv #(select-keys % [:code :instrument-ids])
                   (filter #(= :long-only-short-requested (:code %)) (:violations encoded)))))))
  (testing "a short locked under Long only is a violation, not a published short"
    (let [encoded (encode [(perp "BTC" :long) (perp "ETH" :long)]
                          {:held-position-locks ["perp:ETH"]}
                          {"perp:ETH" -0.3})]
      (is (= :infeasible (:status encoded)))
      (is (some #(= :locked-short-long-only (:code %)) (:violations encoded)))))
  (testing "an all-long universe is unaffected"
    (is (= :ok (:status (encode all-long {} {}))))))
