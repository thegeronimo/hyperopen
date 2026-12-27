(ns hyperopen.websocket.application.grouped-book-freshness-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.runtime.validation :as validation]
            [hyperopen.schema.contracts]
            [hyperopen.websocket.acl.hyperliquid :as acl]
            [hyperopen.websocket.application.runtime-reducer :as reducer]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.domain.policy :as policy]))

(def ^:private book-subscription
  {:type "l2Book" :coin "GMX" :nSigFigs 3})

(defn- step
  [state msg-type at-ms attrs]
  (:state (reducer/step {:calculate-retry-delay-ms (constantly 500)}
                        state
                        (model/make-runtime-msg msg-type at-ms attrs))))

(def ^:private subscribed-state
  (reduce (fn [state subscription]
            (step state :cmd/send-message 0 {:data {:method "subscribe"
                                                    :subscription subscription}}))
          (-> (reducer/initial-runtime-state {:health-tick-interval-ms 1000
                                              :transport-live-threshold-ms 10000
                                              :stale-threshold-ms {"l2Book" 5000}
                                              :market-coalesce-window-ms 16})
              (assoc :status :connected :active-socket-id 1 :online? true)
              (assoc-in [:transport :connected-at-ms] 0))
          [book-subscription {:type "l2" :c "GMX" :s 3}]))

(defn- receive-snapshot
  [state at-ms]
  (let [raw (js/JSON.stringify
             (clj->js {:channel "l2Book"
                       :data {:coin "GMX"
                              :time at-ms
                              :levels [[{:px "11.3" :sz "4"}] [{:px "11.4" :sz "5"}]]}}))
        {:keys [ok]} (acl/parse-raw-envelope {:raw raw
                                              :socket-id 1
                                              :now-ms (constantly at-ms)
                                              :topic->tier #(policy/topic->tier %)})]
    (-> state
        (step :evt/socket-message at-ms {:socket-id 1 :recv-at-ms at-ms :raw raw})
        (step :evt/decoded-envelope at-ms {:socket-id 1 :recv-at-ms at-ms :envelope ok}))))

(defn- tick
  [state now-ms]
  (step state :evt/timer-health-tick now-ms {:now-ms now-ms}))

(defn- book-status
  [state]
  (get-in state [:streams (model/subscription-key book-subscription) :status]))

(deftest snapshots-alone-keep-a-quiet-grouped-book-live-test
  (doseq [[build validation?] {"development" true "released" false}]
    (with-redefs [validation/validation-enabled? (constantly validation?)]
      (testing build
        (let [state (reduce (fn [state second]
                              (cond-> (tick state (* 1000 second))
                                (zero? (mod second 2)) (receive-snapshot (+ 1 (* 1000 second)))))
                            subscribed-state
                            (range 1 21))]
          (is (= :live (book-status state)))
          (testing "and real silence still shows"
            (is (= :delayed (book-status (reduce tick state (range 21000 30000 1000)))))))))))
