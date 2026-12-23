(ns hyperopen.portfolio.optimizer.application.execution-carryover-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.portfolio.optimizer.application.execution-carryover :as carryover]))

(defn- resting-ledger-row
  [oid asset-idx]
  {:row-id "perp:ZETA"
   :instrument-id "perp:ZETA"
   :instrument-type :perp
   :coin "ZETA"
   :side :buy
   :quantity 681.7
   :status :resting
   :request {:action {:type "order" :orders [{:a asset-idx :b true :s "681.7"}]}}
   :response {:status "ok"
              :response {:data {:statuses [{:resting {:oid oid}}]}}}})

(deftest carryover-entry-captures-oid-and-asset-index-test
  (let [entry (carryover/carryover-entry "exec_1" (resting-ledger-row 777 42))]
    (is (= 777 (:oid entry)))
    (is (= 42 (:asset-id entry)))
    (is (= "ZETA" (:coin entry)))
    (is (= "exec_1" (:attempt-id entry))))
  (is (nil? (carryover/carryover-entry "exec_1" {:status :submitted}))
      "a filled row leaves nothing on the book — no carryover entry"))

(deftest record-resting-carryover-adds-resting-and-prunes-cancelled-test
  (let [existing [{:oid 111 :asset-id 7} {:oid 222 :asset-id 8}]
        ledger {:attempt-id "exec_2"
                :cancellations {:status :ok :oids [111 222]}
                :rows [(resting-ledger-row 333 42)]}
        next-carryover (carryover/record-resting-carryover existing ledger)]
    (is (= [333] (mapv :oid next-carryover))
        "cancelled oids pruned, the new run's resting order recorded"))
  (let [ledger {:attempt-id "exec_3"
                :cancellations {:status :failed :oids [111]}
                :rows []}]
    (is (= [111] (mapv :oid (carryover/record-resting-carryover
                             [{:oid 111 :asset-id 7}] ledger)))
        "a FAILED cancellation must not prune — the order may still be live")))

(deftest live-resting-carryover-filters-by-hydrated-book-only-test
  (let [entries [{:oid 111 :asset-id 7} {:oid 222 :asset-id 8}]]
    (is (= [111 222]
           (mapv :oid (carryover/live-resting-carryover
                       {:orders {:open-orders-hydrated? false}} entries)))
        "book not hydrated -> keep everything (cancel of a gone order is tolerated; skipping a live one is the over-allocation bug)")
    (is (= [222]
           (mapv :oid (carryover/live-resting-carryover
                       {:orders {:open-orders-hydrated? true
                                 :open-orders [{:oid 222}]}}
                       entries)))
        "hydrated book -> only oids still on the book survive")))

(deftest working-orders-are-only-canceled-for-their-own-account-test
  (let [wallet "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        subaccount "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        run (fn [attempt-id address oid]
              {:attempt-id attempt-id
               :account-address address
               :rows [(resting-ledger-row oid 42)]})
        twap (-> (run "exec_3" wallet 0)
                 (assoc-in [:rows 0 :response :response :data] {:status {:running {:twapId 9}}}))
        remembered (-> [{:oid 1 :asset-id 7}]
                       (carryover/record-resting-carryover (run "exec_1" wallet 2))
                       (carryover/record-resting-carryover twap)
                       (carryover/record-resting-carryover (run "exec_2" subaccount 3)))
        ids-for (fn [state]
                  (mapv #(or (:oid %) [:twap (:twap-id %)])
                        (carryover/live-resting-carryover state remembered)))
        own {:wallet {:address wallet}}
        selected (assoc-in own [:account-context :subaccounts]
                           {:selected-address subaccount
                            :rows [{:sub-account-user subaccount :master wallet}]})]
    (is (= [1 2 [:twap 9]] (ids-for own)) "what notes no account is anybody's")
    (is (= [1 3] (ids-for selected)))
    (is (= [1 2 [:twap 9]]
           (ids-for (assoc-in own [:account-context :spectate-mode]
                              {:active? true :address subaccount})))
        "orders are charged to the wallet, whoever it watches")
    (is (= [1 2 [:twap 9] 3] (ids-for {})) "without a trading account")
    (is (= [1 2 [:twap 9]]
           (mapv #(or (:oid %) [:twap (:twap-id %)])
                 (carryover/record-resting-carryover
                  remembered
                  {:attempt-id "exec_4"
                   :account-address subaccount
                   :cancellations {:status :ok :oids [3]}
                   :rows []})))
        "the subaccount's next run forgets its own only")))

(deftest carryover-cancels-splits-wire-ready-from-unresolved-test
  (let [{:keys [cancels unresolved]}
        (carryover/carryover-cancels [{:oid 111 :asset-id 7}
                                      {:oid "222" :asset-id "8"}
                                      {:oid 333}])]
    (is (= [{:a 7 :o 111} {:a 8 :o 222}] cancels)
        "string shapes are parsed onto the wire form")
    (is (= [333] (mapv :oid unresolved))
        "an entry without an asset index cannot be cancelled and must halt the run")))

(deftest open-order-rows-merges-all-sources-and-shapes-test
  (let [state {:orders {:open-orders {:dex "" :user "0xabc"
                                      :orders [{:oid 1 :coin "BTC"}]}
                        :open-orders-snapshot [{:oid 1 :coin "BTC"}
                                               {:oid 2 :coin "ETH"}]
                        :open-orders-snapshot-by-dex
                        {"xyz" [{:oid 3 :coin "ORCL"}]}}
               :webdata2 {:openOrders [{:oid 4 :coin "SOL"}]}}
        rows (carryover/open-order-rows state)]
    (is (= #{"1" "2" "3" "4"} (into #{} (map #(str (:oid %))) rows))
        "all four sources surface, oid 1 deduped across ws + snapshot")
    (is (= "xyz:ORCL" (:coin (first (filter #(= 3 (:oid %)) rows))))
        "per-dex bare coin namespaced with its dex")))

(deftest live-resting-carryover-handles-ws-payload-map-shape-test
  (let [carryover-entries [{:oid 777 :asset-id 42 :coin "xyz:ORCL"}]
        state {:orders {:open-orders-hydrated? true
                        :open-orders {:dex "" :user "0xabc"
                                      :orders [{:oid 777 :coin "xyz:ORCL"}]}}}]
    (is (= [777] (mapv :oid (carryover/live-resting-carryover state carryover-entries)))
        "the resting order inside the payload map is recognized as still live")))

(def ^:private orcl-entry
  {:oid 9 :coin "xyz:ORCL" :instrument-id "perp:xyz:ORCL" :side :buy :quantity 3
   :asset-id 110003 :attempt-id "exec_1"})

(deftest named-dex-entry-is-kept-until-a-later-snapshot-proves-it-gone-test
  (let [ws-only {:orders {:open-orders-hydrated? true
                          :open-orders {:dex "" :user "0xabc" :orders []}
                          :open-orders-snapshot-by-dex {}}}
        stale {:orders {:open-orders-hydrated? true
                        :open-orders {:dex "" :orders [{:oid 5 :coin "BTC" :sz "1"}]}
                        :open-orders-snapshot-by-dex {"xyz" [{:oid 7 :coin "TSLA" :sz "1"}]}}}]
    (is (nil? (carryover/open-oids ws-only))
        "default-dex hydration alone cannot vouch for the whole book")
    (is (= [orcl-entry] (carryover/live-resting-carryover ws-only [orcl-entry]))
        "no xyz snapshot: the named-dex entry stays queued for cancellation")
    (is (= [orcl-entry] (carryover/live-resting-carryover stale [orcl-entry]))
        "an xyz snapshot not known to post-date the entry proves nothing"))
  (let [recorded (first (carryover/record-resting-carryover
                         []
                         {:attempt-id "exec_1"
                          :completed-at-ms 2000
                          :rows [{:row-id "perp:xyz:ORCL" :instrument-id "perp:xyz:ORCL"
                                  :coin "xyz:ORCL" :side :buy :quantity 3 :status :resting
                                  :request {:action {:type "order" :orders [{:a 110003}]}}
                                  :response {:status "ok"
                                             :response {:data {:statuses [{:resting {:oid 9}}]}}}}]}))
        snapshot (fn [requested-at-ms]
                   {:orders (cond-> {:open-orders-snapshot-by-dex {"xyz" [{:oid 8 :coin "TSLA"}]}}
                              requested-at-ms
                              (assoc :open-orders-snapshot-requested-at-ms-by-dex
                                     {"xyz" requested-at-ms}))})]
    (is (= [9] (mapv :oid (carryover/live-resting-carryover (snapshot nil) [recorded])))
        "a snapshot with no request time proves nothing")
    (is (= [9] (mapv :oid (carryover/live-resting-carryover (snapshot 1500) [recorded])))
        "a request sent before the entry was recorded can land late with a book that predates the order")
    (is (= [] (carryover/live-resting-carryover (snapshot 2500) [recorded]))
        "a snapshot requested after recording that lacks the oid proves it gone")))

(deftest running-twap-is-carried-over-and-cancelled-by-twap-id-test
  (let [row {:row-id "perp:BTC" :instrument-id "perp:BTC" :coin "BTC" :side :buy
             :quantity 0.8 :status :resting
             :request {:action {:type "twapOrder" :twap {:a 0 :b true :s "0.8"}}}
             :response {:status "ok"
                        :response {:type "twapOrder" :data {:status {:running {:twapId 7}}}}}}
        entry (carryover/carryover-entry "exec_1" row)
        hydrated {:orders {:open-orders-hydrated? true :open-orders []}}]
    (is (= {:twap-id 7 :asset-id 0} (select-keys entry [:twap-id :asset-id :oid])))
    (is (= [entry] (carryover/live-resting-carryover hydrated [entry])))
    (is (= {:cancels [] :twap-cancels [{:a 0 :t 7}] :unresolved []}
           (carryover/carryover-cancels [entry])))
    (is (= 2 (count (carryover/merge-resting-carryover [entry] [(assoc entry :twap-id 8)]))))
    (is (= [] (carryover/record-resting-carryover
               [entry]
               {:cancellations {:status :ok :oids [] :twap-ids [7]} :rows []})))))
