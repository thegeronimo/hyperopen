(ns hyperopen.portfolio.optimizer.application.execution-open-orders-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.execution-open-orders :as open-orders]))

(defn- row
  [twap-id status & [state]]
  {:twapId twap-id
   :status {:status status}
   :state (merge {:coin "BTC" :sz "3" :executedSz "0.0"} state)})

(deftest a-twap-works-until-its-history-says-that-it-ended-test
  (let [trading {:coin "BTC" :sz "3"}]
    (is (= [[2 (assoc trading :timestamp 20)] [5 trading]]
           (open-orders/working-twaps
            [(row 6 "error")
             (row 5 "waitingForTrigger")
             (row 4 "terminated")
             (row 4 "waitingForTrigger")
             (row 3 "finished")
             (row 3 "activated")
             (row 2 "activated" {:timestamp 20})
             (row 2 "waitingForTrigger" {:timestamp 10})
             (row nil "activated")]))
        "the oldest first, each as its last change describes it")
    (is (= [] (open-orders/working-twaps [])))))

(deftest the-exchange-is-asked-about-every-venue-of-the-plan-test
  (is (= #{""} (open-orders/venues {:rows []})))
  (is (= #{"" "flx" "xyz"}
         (open-orders/venues
          {:rows (map #(hash-map :instrument-id %)
                      ["perp:BTC" "perp:xyz:NVDA" "perp:xyz:MSFT" "perp:flx:TSLA"
                       "spot:@107" "spot:PURR/USDC"
                       "vault:0x1111111111111111111111111111111111111111"])}))
      "a vault trades on none"))

(deftest an-answer-is-complete-with-every-venue-and-the-twaps-test
  (let [plan {:rows [{:instrument-id "perp:xyz:NVDA"}]}
        complete {:orders-by-venue {"" [] "xyz" []} :twap-history []}]
    (is (open-orders/complete-answers? plan complete))
    (doseq [path [[:orders-by-venue ""] [:orders-by-venue "xyz"] [:twap-history]]]
      (is (not (open-orders/complete-answers? plan (assoc-in complete path nil)))
          (pr-str path)))))

(deftest the-message-names-the-assets-test
  (let [assets-in (fn [& names]
                    (second (re-find #"^You have open orders on (.*) that were not shown"
                                     (open-orders/unseen-message (map #(hash-map :name %) names)))))]
    (is (= "BTC" (assets-in "BTC" "BTC")))
    (is (= "BTC and ETH" (assets-in "BTC" "ETH" "BTC")))
    (is (= "BTC, ETH and SOL" (assets-in "BTC" "ETH" "SOL")))
    (is (= "BTC, ETH, SOL and 2 more" (assets-in "BTC" "ETH" "SOL" "HYPE" "XRP")))))

(deftest a-token-goes-by-its-name-test
  (let [state {:spot {:meta {:tokens [{:index 0 :name "USDC"}
                                      {:index 107 :name "WRONG"}
                                      {:index 150 :name "HYPE"}]
                             :universe [{:name "@107" :tokens [150 0]}]}}
               :orders {:open-orders-snapshot [{:oid 1 :coin "@107" :side "B" :sz "4"}
                                               {:oid 2 :coin "@9" :side "B" :sz "4"}
                                               {:oid 3 :coin "BTC" :side "B" :sz "4"}]}}
        ready (fn [instrument-id coin]
                {:status :ready :instrument-id instrument-id :coin coin})
        plan {:rows [(ready "spot:@107" "@107") (ready "spot:@9" "@9") (ready "perp:BTC" "BTC")]}]
    (is (= [["@107" "HYPE"] ["@9" "@9"] ["BTC" "BTC"]]
           (map (juxt :coin :name) (:others (open-orders/overlap state plan)))))
    (testing "nothing that is open concerns a revert"
      (is (= {:own [] :others []}
             (open-orders/overlap state (assoc plan :kind :revert)))))))

(deftest only-what-would-add-to-the-plan-is-asked-about-test
  (let [coins ["BTC" "ETH" "SOL"]
        state {:asset-selector {:market-by-key (into {} (map-indexed (fn [i coin] [(str "perp:" coin) {:coin coin :asset-id i :market-type :perp}])) coins)}
               :orders {:open-orders-snapshot (mapv #(hash-map :oid %1 :coin %2 :side "B" :sz "4") (range) coins)
                        :twap-states (mapv #(vector (+ 100 %1) {:coin %2 :side "B" :sz "4"}) (range) coins)}}
        row (fn [coin status reason]
              {:status status :reason reason :instrument-id (str "perp:" coin) :instrument-type :perp :coin coin})
        plan {:rows [(row "BTC" :ready nil)
                     (row "ETH" :skipped :within-tolerance)
                     (row "SOL" :skipped :excluded-from-optimization)]}
        asked (fn [plan]
                (into {} (map (fn [[k entries]] [k (mapv :coin entries)]))
                      (group-by #(if (:twap-id %) :twaps :orders) (:others (open-orders/overlap state plan)))))]
    (is (= {:orders ["BTC"] :twaps ["BTC" "ETH"]} (asked plan))
        "a TWAP carries no tag, so it may be the optimizer's own on every asset it has a say in")
    (is (= {:orders ["BTC"] :twaps ["BTC"]} (asked (assoc plan :kept-coins ["ETH"])))
        "the run dealt with that asset, and nothing more is sent on it")))
