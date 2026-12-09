(ns hyperopen.portfolio.optimizer.application.engine-presolve-agreement-test
  "Through the request builder and quadprog: requests the presolve accepts are
  ones the solver can meet, and requests an objective can solve are not refused
  by codes that objective never reads."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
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

(defn- run [{:keys [universe objective constraints current]}]
  (engine/run-optimization
   (fixtures/sample-engine-request
    {:draft (fixtures/sample-draft
             {:id "presolve-agreement" :universe universe
              :return-model {:kind :historical-mean}
              :risk-model {:kind :sample-covariance}
              :objective {:kind objective}
              :constraints (merge {:dust-usdc 0.0 :max-turnover nil :net-band-pct 0.0
                                   :rebalance-tolerance 0.001}
                                  constraints)
              :execution-assumptions {:fallback-slippage-bps 20
                                      :prices-by-id {"perp:BTC" 100 "perp:ETH" 50 "perp:SOL" 20}}})
     :current-portfolio (fixtures/sample-current-portfolio
                         {:capital {:nav-usdc 10000}
                          :by-instrument (or current {"perp:BTC" {:weight 0.0}})})
     :history-data history-data
     :market-cap-by-coin {}
     :as-of-ms 1000})
   {:solve-problem solver-adapter/solve-with-quadprog}))

(defn- summary [result]
  (pr-str (select-keys result [:status :reason :details])))

(deftest equal-risk-solves-an-all-short-book-under-the-default-net-pin-test
  (doseq [objective [:equal-risk :inverse-volatility]]
    (let [result (run {:universe [(perp "BTC" :short) (perp "ETH" :short)]
                       :objective objective
                       :constraints {:long-only? false :gross-max 1.0
                                     :net-min 1.0 :net-max 1.0 :max-asset-weight 0.5}})]
      (is (= :solved (:status result)) (str (name objective) " " (summary result)))
      (is (every? neg? (vals (:target-weights-by-instrument result)))))))

(deftest long-only-net-range-fields-do-not-reach-the-solver-test
  (let [result (run {:universe [(perp "BTC" :long) (perp "ETH" :long)]
                     :objective :minimum-variance
                     :constraints {:long-only? true :gross-max 1.0
                                   :net-min 0.5 :net-max 0.8 :max-asset-weight 0.9}})]
    (is (= :solved (:status result)) (summary result))
    (is (< (js/Math.abs (- 1 (reduce + 0 (vals (:target-weights-by-instrument result))))) 1e-6))))

(deftest equal-risk-accepts-a-gross-max-with-five-decimals-test
  (let [result (run {:universe [(perp "BTC" :long) (perp "ETH" :long)]
                     :objective :equal-risk
                     :constraints {:long-only? false :gross-max 1.23456
                                   :net-min 1.0 :net-max 1.0 :max-asset-weight 2.0}})]
    (is (= :solved (:status result)) (summary result))))

(deftest the-suggested-gross-floor-clears-presolve-on-the-next-run-test
  (let [universe [(perp "BTC" :long) (perp "ETH" :long) (perp "SOL" :long)]
        current {"perp:BTC" {:weight 0.4} "perp:ETH" {:weight 0.4} "perp:SOL" {:weight 0.4}}
        base {:long-only? false :gross-max 2.0 :net-min 0.0 :net-max 1.0
              :max-asset-weight 0.3}
        collapsed (run {:universe universe :objective :minimum-variance
                        :constraints base :current current})
        ceiling (get-in collapsed [:details :violations 0 :max-feasible-gross-floor])
        floor (/ (js/Math.floor (+ (* ceiling 100) 1e-9)) 100)
        rerun (run {:universe universe :objective :minimum-variance
                    :constraints (assoc base :gross-min floor) :current current})]
    (testing "the cash-collapse banner reports a ceiling an ulp under the cent"
      (is (= :objective-collapses-to-cash (:reason collapsed)) (summary collapsed))
      (is (< ceiling floor)))
    (is (= :solved (:status rerun)) (summary rerun))))
