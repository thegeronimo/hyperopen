(ns hyperopen.portfolio.optimizer.application.execution-token-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.portfolio.optimizer.application.execution :as execution]))

(deftest a-token-is-never-traded-as-the-perp-of-the-same-name-test
  (let [perp {"perp:HYPE" {:key "perp:HYPE" :coin "HYPE" :market-type :perp :asset-id 159 :szDecimals 2}}
        pair {"spot:@107" {:key "spot:@107" :coin "@107" :symbol "HYPE/USDC" :base "HYPE" :quote "USDC"
                           :market-type :spot :asset-id 10107 :szDecimals 2}}
        attempt (fn [instrument-id market-by-key]
                  (let [plan (execution/build-execution-plan
                              {:rebalance-preview
                               {:rows [{:instrument-id instrument-id
                                        :instrument-type :spot
                                        :coin "HYPE"
                                        :status :ready
                                        :side :sell
                                        :price 40
                                        :quantity 10
                                        :delta-notional-usd -400}]}
                               :execution-assumptions {:default-order-type :market}})
                        {:keys [status reason request]}
                        (first (:rows (execution/build-execution-attempt
                                       {:plan plan
                                        :market-by-key market-by-key
                                        :orderbooks {"HYPE" {:bids [{:px "1"}] :asks [{:px "2"}]}
                                                     "@107" {:bids [{:px "41"}] :asks [{:px "42"}]}}})))
                        order (get-in request [:action :orders 0])]
                    [status reason (:a order) (some-> (:p order) js/parseFloat (> 30))]))]
    (is (= [:ready nil 10107 true] (attempt "spot:@107" (merge perp pair)))
        "priced from its own book")
    (is (= [:ready nil 10107 true] (attempt "spot:HYPE" (merge perp pair)))
        "the pair was not known yet when the plan was made")
    (is (= [:blocked :market-metadata-missing nil nil] (attempt "spot:HYPE" perp)))
    (is (= [:blocked :market-metadata-missing nil nil] (attempt "spot:@107" perp)))))
