(ns hyperopen.funding.domain.lifecycle-operations-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.funding.application.lifecycle-polling :as lifecycle-polling]
            [hyperopen.funding.application.lifecycle-polling.test-support :as polling-support]
            [hyperopen.funding.domain.lifecycle-operations :as lifecycle-ops]))

(def ^:private polling-started-ms
  (js/Date.parse "2026-12-07T12:00:00Z"))

(defn- operation
  [operation-id created-at state-key]
  {:operation-id operation-id
   :asset "btc"
   :op-created-at created-at
   :state-updated-at created-at
   :protocol-address "bc1qprotocol"
   :source-address "0xabc"
   :destination-address "0xdestination"
   :state-key state-key})

(def ^:private selector
  {:asset-key :btc
   :protocol-address "bc1qprotocol"
   :source-address "0xabc"
   :destination-address "0xdestination"
   :not-before-ms polling-started-ms})

(deftest select-operation-ignores-operations-from-before-polling-started-test
  (let [earlier (operation "op-earlier" "2026-11-30T09:00:00Z" :done)
        current (operation "op-current" "2026-12-07T12:05:00Z" :source-tx-confirmed)]
    (testing "an earlier finished operation at a reused address is not the new one"
      (is (nil? (lifecycle-ops/select-operation [earlier] selector))))
    (testing "nor is it picked by the any-operation-of-the-asset fallback"
      (is (nil? (lifecycle-ops/select-operation
                 [(assoc earlier :protocol-address "bc1qother"
                                 :source-address "0xother"
                                 :destination-address "0xother")]
                 (assoc selector :protocol-address "bc1qnew")))))
    (testing "the operation created after polling started is tracked"
      (is (= "op-current"
             (:operation-id (lifecycle-ops/select-operation [earlier current] selector)))))
    (testing "an operation stamped slightly before the local start still counts"
      (is (= "op-skewed"
             (:operation-id (lifecycle-ops/select-operation
                             [(operation "op-skewed" "2026-12-07T11:59:30Z" :done)]
                             selector)))))
    (testing "without :not-before-ms every operation is eligible"
      (is (= "op-earlier"
             (:operation-id (lifecycle-ops/select-operation
                             [earlier]
                             (dissoc selector :not-before-ms))))))))

(deftest polling-does-not-finish-on-an-earlier-operation-test
  (async done
    (let [terminal-calls (atom 0)
          scheduled (atom 0)
          store (polling-support/base-poll-store :withdraw)]
      (lifecycle-polling/start-hyperunit-lifecycle-polling!
       (merge (polling-support/base-poll-opts
               {:direction :withdraw
                :store store
                :now-ms-fn (fn [] polling-started-ms)
                :request-hyperunit-operations!
                (fn [_opts]
                  (js/Promise.resolve
                   {:operations [(operation "op-earlier" "2026-11-30T09:00:00Z" :done)]}))
                :set-timeout-fn (fn [_f _delay-ms]
                                  (swap! scheduled inc)
                                  :timer-id)
                :on-terminal-lifecycle! (fn [_lifecycle]
                                          (swap! terminal-calls inc))})
              {:select-operation lifecycle-ops/select-operation}))
      (js/setTimeout
       (fn []
         (is (= 0 @terminal-calls))
         (is (= 1 @scheduled))
         (is (nil? (get-in @store [:funding-ui :modal :hyperunit-lifecycle :operation-id])))
         (done))
       20))))
