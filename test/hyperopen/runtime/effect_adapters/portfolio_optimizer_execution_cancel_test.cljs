(ns hyperopen.runtime.effect-adapters.portfolio-optimizer-execution-cancel-test
  "The execute effect must cancel the previous run's stale working orders BEFORE
  releasing any new order — and refuse to release anything when that cancellation
  fails, since a stale order filling on top of the new run over-allocates the account.
  For the same reason a Resume must never place a leg the venue may already hold."
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as portfolio-optimizer-adapters]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution :as execution-adapter]
            [hyperopen.test-support.async :as async-support]))

(def ^:private carryover-plan
  {:scenario-id "scn_carryover"
   :status :ready
   :execution-disabled? false
   :summary {:ready-count 1
             :blocked-count 0}
   :cancel-orders [{:oid 777 :asset-id 42 :coin "ZETA"
                    :instrument-id "perp:ZETA" :side :buy :quantity 681.7}]
   :rows [{:row-id "perp:BTC"
           :instrument-id "perp:BTC"
           :instrument-type :perp
           :coin "BTC"
           :status :ready
           :side :buy
           :price 100
           :quantity 0.25
           :delta-notional-usd 25
           :intent {:kind :perp-order
                    :instrument-id "perp:BTC"
                    :side :buy
                    :quantity 0.25
                    :order-type :market
                    :reduce-only? false}}]})

(defn- carryover-store
  [address]
  (atom {:wallet {:address address
                  :agent {:status :ready}}
         :asset-selector {:market-by-key
                          {"perp:BTC" {:coin "BTC"
                                       :market-type :perp
                                       :asset-id 0
                                       :szDecimals 4}}}
         :portfolio {:optimizer
                     {:execution-resting-carryover
                      [{:oid 777 :asset-id 42 :coin "ZETA"}]
                      :active-scenario {:loaded-id "scn_carryover"
                                        :status :saved}
                      :execution-modal {:open? true
                                        :submitting? true
                                        :plan carryover-plan}}}}))

(deftest execute-portfolio-optimizer-plan-effect-cancels-stale-resting-orders-first-test
  (async done
    (let [submitted (atom [])
          ticks (atom [1000 1100])
          address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          store (carryover-store address)]
      (with-redefs [portfolio-optimizer-adapters/*now-ms*
                    (fn []
                      (let [t (first @ticks)]
                        (swap! ticks rest)
                        t))
                    portfolio-optimizer-adapters/*request-open-orders!* fixtures/nothing-open!
                    portfolio-optimizer-adapters/*submit-order!*
                    (fn [_store _address action]
                      (swap! submitted conj action)
                      (js/Promise.resolve
                       {:status "ok"
                        :response {:data {:statuses ["success"]}}}))
                    portfolio-optimizer-adapters/*dispatch!*
                    (fn [_ _ _])]
        (-> (portfolio-optimizer-adapters/execute-portfolio-optimizer-plan-effect
             nil
             store
             carryover-plan)
            (.then (fn [ledger]
                     (is (= ["cancel" "order"] (mapv :type @submitted))
                         "the batched cancel is submitted BEFORE any new order")
                     (is (= [{:a 42 :o 777}] (:cancels (first @submitted)))
                         "wire cancel built from the carryover's frozen asset index + oid")
                     (is (= :ok (get-in ledger [:cancellations :status])))
                     (is (= :executed (:status ledger)))
                     (is (= []
                            (get-in @store [:portfolio :optimizer
                                            :execution-resting-carryover]))
                         "cancelled oid pruned from the carryover on ledger apply")
                     (done))))))))

(deftest execute-portfolio-optimizer-plan-effect-halts-run-when-cancel-fails-test
  (async done
    (let [submitted (atom [])
          ticks (atom [1000 1100])
          address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          store (carryover-store address)]
      (with-redefs [portfolio-optimizer-adapters/*now-ms*
                    (fn []
                      (let [t (first @ticks)]
                        (swap! ticks rest)
                        t))
                    portfolio-optimizer-adapters/*request-open-orders!* fixtures/nothing-open!
                    portfolio-optimizer-adapters/*submit-order!*
                    (fn [_store _address action]
                      (swap! submitted conj action)
                      (js/Promise.resolve
                       (if (= "cancel" (:type action))
                         {:status "err" :response "Exchange unavailable"}
                         {:status "ok"
                          :response {:data {:statuses ["success"]}}})))
                    portfolio-optimizer-adapters/*dispatch!*
                    (fn [_ _ _])]
        (-> (portfolio-optimizer-adapters/execute-portfolio-optimizer-plan-effect
             nil
             store
             carryover-plan)
            (.then (fn [ledger]
                     (is (= ["cancel"] (mapv :type @submitted))
                         "no new order is released after a failed cancellation")
                     (is (= :failed (get-in ledger [:cancellations :status])))
                     (is (= :failed (:status ledger)))
                     (is (= :failed (get-in ledger [:rows 0 :status])))
                     (is (re-find #"Couldn't cancel 1 resting order"
                                  (get-in ledger [:rows 0 :error :message])))
                     (is (= [{:oid 777 :asset-id 42 :coin "ZETA"}]
                            (get-in @store [:portfolio :optimizer
                                            :execution-resting-carryover]))
                         "a failed cancellation must NOT prune — the order may still be live")
                     (done))))))))

(def ^:private feed-recognized-plan
  {:scenario-id "scn_feed"
   :status :ready
   :execution-disabled? false
   :summary {:ready-count 1 :blocked-count 0}
   :cancel-orders [{:oid 900 :coin "ZETA" :side :buy}]
   :rows [{:row-id "perp:BTC"
           :instrument-id "perp:BTC"
           :instrument-type :perp
           :coin "BTC"
           :status :ready
           :side :buy
           :price 100
           :quantity 0.25
           :delta-notional-usd 25
           :intent {:kind :perp-order :instrument-id "perp:BTC" :side :buy
                    :quantity 0.25 :order-type :market :reduce-only? false}}]})

(deftest execute-effect-resolves-asset-id-for-feed-recognized-cancel-test
  (async done
    (let [submitted (atom [])
          ticks (atom [1000 1100])
          address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          store (atom {:wallet {:address address :agent {:status :ready}}
                       :asset-selector {:market-by-key
                                        {"perp:BTC" {:coin "BTC" :market-type :perp
                                                     :asset-id 0 :szDecimals 4}
                                         "perp:ZETA" {:coin "ZETA" :market-type :perp
                                                      :asset-id 42 :szDecimals 2}}}
                       :portfolio {:optimizer
                                   {:active-scenario {:loaded-id "scn_feed" :status :saved}
                                    :execution-modal {:open? true :submitting? true
                                                      :plan feed-recognized-plan}}}})]
      (with-redefs [portfolio-optimizer-adapters/*now-ms*
                    (fn [] (let [t (first @ticks)] (swap! ticks rest) t))
                    portfolio-optimizer-adapters/*request-open-orders!* fixtures/nothing-open!
                    portfolio-optimizer-adapters/*submit-order!*
                    (fn [_store _address action]
                      (swap! submitted conj action)
                      (js/Promise.resolve {:status "ok" :response {:data {:statuses ["success"]}}}))
                    portfolio-optimizer-adapters/*dispatch!* (fn [_ _ _])]
        (-> (portfolio-optimizer-adapters/execute-portfolio-optimizer-plan-effect
             nil store feed-recognized-plan)
            (.then (fn [ledger]
                     (is (= ["cancel" "order"] (mapv :type @submitted)))
                     (is (= [{:a 42 :o 900}] (:cancels (first @submitted)))
                         "asset index 42 resolved from market-by-key for the feed-sourced oid")
                     (is (= :ok (get-in ledger [:cancellations :status])))
                     (done))))))))

(deftest execute-effect-cancels-a-running-twap-from-carryover-by-twap-id-test
  (async done
    (let [submitted (atom [])
          ticks (atom [1000 1100])
          address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          twap-entry {:twap-id 7 :asset-id 3 :coin "ETH" :instrument-id "perp:ETH"}
          plan (assoc carryover-plan :cancel-orders [twap-entry])
          store (carryover-store address)]
      (swap! store assoc-in [:portfolio :optimizer :execution-resting-carryover] [twap-entry])
      (with-redefs [portfolio-optimizer-adapters/*now-ms*
                    (fn [] (let [t (first @ticks)] (swap! ticks rest) t))
                    portfolio-optimizer-adapters/*request-open-orders!* fixtures/nothing-open!
                    portfolio-optimizer-adapters/*submit-order!*
                    (fn [_store _address action]
                      (swap! submitted conj action)
                      (js/Promise.resolve {:status "ok" :response {:data {:statuses ["success"]}}}))
                    portfolio-optimizer-adapters/*dispatch!* (fn [_ _ _])]
        (-> (portfolio-optimizer-adapters/execute-portfolio-optimizer-plan-effect
             nil store plan)
            (.then (fn [ledger]
                     (is (= [{:type "twapCancel" :a 3 :t 7}] (take 1 @submitted))
                         "the running TWAP is terminated before any new order")
                     (is (= "order" (:type (second @submitted))))
                     (is (= {:status :ok :twap-ids [7]}
                            (select-keys (:cancellations ledger) [:status :twap-ids])))
                     (is (= [] (get-in @store [:portfolio :optimizer
                                               :execution-resting-carryover])))
                     (done))))))))

(def ^:private resume-source-plan
  (dissoc carryover-plan :cancel-orders))

(defn- direct-env
  [submit-order!]
  {:now-ms (let [t (atom 1000)] (fn [] (swap! t + 10)))
   :submit-order! submit-order!
   :request-open-orders! fixtures/nothing-open!
   :dispatch! (fn [_ _ _] nil)
   :refresh-open-orders! (fn [_] nil)
   :load-scenario! (fn [_] (js/Promise.resolve nil))
   :load-scenario-index! (fn [_] (js/Promise.resolve nil))
   :save-scenario! (fn [_ _] (js/Promise.resolve nil))
   :save-scenario-index! (fn [_ _] (js/Promise.resolve nil))})

(deftest resume-after-transport-failure-never-resends-the-order-test
  (async done
    (let [posted (atom [])
          submit-order! (fn [_store _address action]
                          (swap! posted conj action)
                          (if (= 1 (count @posted))
                            (js/Promise.reject (js/Error. "Failed to fetch"))
                            (js/Promise.resolve
                             {:status "ok"
                              :response {:type "order"
                                         :data {:statuses [{:error "Duplicate cloid"}]}}})))
          store (atom {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                :agent {:status :ready}}
                       :asset-selector {:market-by-key
                                        {"perp:BTC" {:coin "BTC" :market-type :perp
                                                     :asset-id 0 :szDecimals 4}}}
                       :portfolio {:optimizer
                                   {:active-scenario {:loaded-id "scn_submit" :status :saved}
                                    :execution-modal {:open? true :plan resume-source-plan}}}})
          env (direct-env submit-order!)]
      (-> (execution-adapter/execute-portfolio-optimizer-plan-effect env nil store resume-source-plan)
          (.then (fn [ledger1]
                   (let [resume (execution/build-resume-plan resume-source-plan ledger1)]
                     (-> (execution-adapter/execute-portfolio-optimizer-plan-effect
                          env nil store resume)
                         (.then (fn [ledger2] [ledger1 resume ledger2]))))))
          (.then (fn [[ledger1 resume ledger2]]
                   (let [row1 (first (:rows ledger1))
                         cloids (mapv #(get-in % [:orders 0 :c]) @posted)]
                     (is (= [:failed :unknown] ((juxt :status :submit-outcome) row1)))
                     (is (= [:skipped :outcome-unknown]
                            ((juxt :status :reason) (first (:rows resume)))))
                     (is (= 1 (count cloids))
                         "an order whose outcome is unknown is never sent a second time")
                     (is (not= :submitted (:status (first (:rows ledger2)))))
                     (done))))
          (.catch (async-support/unexpected-error done))))))
