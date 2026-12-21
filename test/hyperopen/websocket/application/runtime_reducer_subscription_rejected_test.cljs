(ns hyperopen.websocket.application.runtime-reducer-subscription-rejected-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.websocket.application.runtime-reducer :as reducer]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.health :as health]))

(def ^:private test-config
  {:max-queue-size 3
   :watchdog-interval-ms 10000
   :health-tick-interval-ms 1000
   :transport-live-threshold-ms 10000
   :stale-threshold-ms {"l2Book" 5000
                        "trades" 10000}
   :stale-visible-ms 45000
   :stale-hidden-ms 180000
   :market-coalesce-window-ms 5})

(defn- step [state msg]
  (reducer/step {:calculate-retry-delay-ms (fn [_ _ _ _] 500)} state msg))

(def ^:private l2-book-subscription
  {:type "l2Book" :coin "BTC"})

(def ^:private l2-subscription
  {:type "l2" :c "BTC"})

(def ^:private grouped-l2-book-subscription
  {:type "l2Book" :coin "BTC" :nSigFigs 3})

(def ^:private grouped-l2-subscription
  {:type "l2" :c "BTC" :s 3})

(defn- connected-book-state
  ([]
   (connected-book-state l2-book-subscription l2-subscription))
  ([book-subscription fast-subscription]
   (let [base (-> (reducer/initial-runtime-state test-config)
                  (assoc :status :connected
                         :active-socket-id 1
                         :online? true)
                  (assoc-in [:transport :connected-at-ms] 10))
         subscribe (fn [state at-ms subscription]
                     (:state (step state
                                   (model/make-runtime-msg :cmd/send-message
                                                           at-ms
                                                           {:data {:method "subscribe"
                                                                   :subscription subscription}}))))
         subscribed (-> base
                        (subscribe 20 book-subscription)
                        (subscribe 30 fast-subscription))]
     (:state (step subscribed
                   (model/make-runtime-msg :evt/decoded-envelope
                                           1000
                                           {:socket-id 1
                                            :recv-at-ms 1000
                                            :envelope {:topic "l2Book"
                                                       :tier :market
                                                       :ts 1000
                                                       :payload {:channel "l2Book"
                                                                 :data {:coin "BTC"
                                                                        :levels [[{:px "46800" :sz "1"}]
                                                                                 [{:px "46900" :sz "1"}]]}}}}))))))

(defn- l2-book-applied
  [state {:keys [socket-id coin received-at-ms] :as event}]
  (:state (step state
                (model/make-runtime-msg :evt/l2-book-applied
                                        received-at-ms
                                        (cond-> {:socket-id socket-id
                                                 :coin coin
                                                 :recv-at-ms received-at-ms}
                                          (contains? event :s) (assoc :s (:s event))
                                          (contains? event :exchange-at-ms)
                                          (assoc :exchange-at-ms (:exchange-at-ms event)))))))

(defn- health-tick
  [state now-ms]
  (:state (step state
                (model/make-runtime-msg :evt/timer-health-tick now-ms {:now-ms now-ms}))))

(defn- health-snapshot
  [state now-ms]
  (health/derive-health-snapshot
   {:now-ms now-ms
    :transport {:state (:status state)
                :online? (:online? state)
                :last-recv-at-ms (get-in state [:transport :last-recv-at-ms])
                :connected-at-ms (get-in state [:transport :connected-at-ms])
                :expected-traffic? (get-in state [:transport :expected-traffic?])
                :attempt (:attempt state)
                :last-close (:last-close state)}
    :streams (:streams state)
    :config (:config state)}))

(defn- connected-state-with-subscriptions
  [at-ms subscriptions]
  (reduce (fn [state subscription]
            (:state (step state
                          (model/make-runtime-msg
                           :cmd/send-message
                           at-ms
                           {:data {:method "subscribe"
                                   :subscription subscription}}))))
          (-> (reducer/initial-runtime-state test-config)
              (assoc :status :connected
                     :active-socket-id 1
                     :online? true)
              (assoc-in [:transport :connected-at-ms] at-ms))
          subscriptions))

(defn- decoded-envelope
  [state recv-at-ms topic tier payload]
  (:state (step state
                (model/make-runtime-msg
                 :evt/decoded-envelope
                 recv-at-ms
                 {:socket-id 1
                  :recv-at-ms recv-at-ms
                  :envelope {:topic topic
                             :tier tier
                             :ts recv-at-ms
                             :payload payload}}))))

(defn- received-and-decoded-envelope
  [state recv-at-ms topic tier payload]
  (let [received (:state (step state
                               (model/make-runtime-msg
                                :evt/socket-message
                                recv-at-ms
                                {:socket-id 1
                                 :recv-at-ms recv-at-ms})))]
    (decoded-envelope received recv-at-ms topic tier payload)))

(deftest l2-observation-casts-one-unrelated-trades-vote-test
  (let [trades-subscription {:type "trades" :coin "BTC"}
        trades-key (model/subscription-key trades-subscription)
        l2-payload (fn [exchange-at-ms]
                     {:channel "l2"
                      :data {:u {:c "BTC"
                                 :t exchange-at-ms
                                 :l [[] []]
                                 :r [[] []]}}})
        initial (-> (connected-state-with-subscriptions
                     10
                     [grouped-l2-book-subscription grouped-l2-subscription trades-subscription])
                    (received-and-decoded-envelope
                     1000 "trades" :market
                     {:channel "trades" :data [{:coin "BTC" :time 1000}]})
                    (received-and-decoded-envelope
                     1010 "l2Book" :market
                     {:channel "l2Book"
                      :data {:coin "BTC"
                             :time 1010
                             :levels [[{:px "100" :sz "1"}]
                                      [{:px "101" :sz "1"}]]}}))
        warm (fn [end-at-ms]
               (reduce (fn [state tick-at-ms]
                         (let [recv-at-ms (- tick-at-ms 100)]
                           (-> state
                               (received-and-decoded-envelope recv-at-ms "l2" :lossless
                                                              (l2-payload recv-at-ms))
                               (l2-book-applied {:socket-id 1
                                                 :coin "BTC"
                                                 :s 3
                                                 :received-at-ms recv-at-ms})
                               (health-tick tick-at-ms))))
                       initial
                       (range 1950 end-at-ms 1000)))]
    (doseq [end-at-ms [10951 9951]]
      (let [warmed (warm end-at-ms)
            decoded (received-and-decoded-envelope warmed 11100 "l2" :lossless (l2-payload 11100))
            applied (l2-book-applied decoded {:socket-id 1 :coin "BTC" :s 3 :received-at-ms 11100})
            trades (get-in applied [:streams trades-key])
            silence-trades (get-in (health-tick applied 11950) [:streams trades-key])]
        (is (= :live (:status trades)))
        (is (= :delayed (:status-pending-status trades)))
        (is (= 1 (:status-pending-count trades)))
        (is (= :delayed (:status silence-trades)))
        (is (= 0 (:status-pending-count silence-trades)))))))

(deftest old-l2book-exchange-times-received-now-remain-delayed-until-current-snapshots-arrive-test
  (let [subscription {:type "l2Book" :coin "BTC"}
        stream-key (model/subscription-key subscription)
        subscribed-at-ms 1700000000000
        snapshot (fn [exchange-at-ms]
                   {:channel "l2Book"
                    :data {:coin "BTC"
                           :time exchange-at-ms
                           :levels [[{:px "100" :sz "1"}]
                                    [{:px "101" :sz "1"}]]}})
        initial-exchange-at-ms (+ subscribed-at-ms 1000)
        delayed (-> (connected-state-with-subscriptions subscribed-at-ms [subscription])
                    (decoded-envelope initial-exchange-at-ms "l2Book" :market
                                      (snapshot initial-exchange-at-ms))
                    (health-tick (+ subscribed-at-ms 7000))
                    (health-tick (+ subscribed-at-ms 8000)))
        old-exchange-at-ms (+ subscribed-at-ms 3999)
        newer-old-exchange-at-ms (+ subscribed-at-ms 4999)
        after-old-snapshots (-> delayed
                                (decoded-envelope (+ subscribed-at-ms 9000) "l2Book" :market
                                                  (snapshot old-exchange-at-ms))
                                (decoded-envelope (+ subscribed-at-ms 10000) "l2Book" :market
                                                  (snapshot newer-old-exchange-at-ms)))
        restored (-> after-old-snapshots
                     (decoded-envelope (+ subscribed-at-ms 11000) "l2Book" :market
                                       (snapshot (+ subscribed-at-ms 11000)))
                     (decoded-envelope (+ subscribed-at-ms 12000) "l2Book" :market
                                       (snapshot (+ subscribed-at-ms 12000))))]
    (is (= :delayed (get-in delayed [:streams stream-key :status])))
    (is (= :delayed (get-in after-old-snapshots [:streams stream-key :status])))
    (is (= :live (get-in restored [:streams stream-key :status])))))

(deftest fast-only-l2-first-payload-uses-receipt-for-admission-and-bounds-future-source-time-test
  (let [book-key (model/subscription-key grouped-l2-book-subscription)
        initial (connected-state-with-subscriptions
                 10000
                 [grouped-l2-book-subscription grouped-l2-subscription])
        delayed (-> initial
                    (l2-book-applied {:socket-id 1
                                      :coin "BTC"
                                      :s 3
                                      :received-at-ms 20000
                                      :exchange-at-ms 1000})
                    (health-tick 25001)
                    (health-tick 26001))
        restored (-> delayed
                     (l2-book-applied {:socket-id 1
                                       :coin "BTC"
                                       :s 3
                                       :received-at-ms 30000
                                       :exchange-at-ms 29000})
                     (health-tick 31000))
        five-second-window (health-tick restored 35000)
        future-receipt-at-ms 40000
        future-source-at-ms 100000
        future (-> five-second-window
                   (l2-book-applied {:socket-id 1
                                     :coin "BTC"
                                     :s 3
                                     :received-at-ms future-receipt-at-ms
                                     :exchange-at-ms future-source-at-ms})
                   (health-tick 50001)
                   (health-tick 51001))
        future-stream (get-in future [:streams book-key])]
    (is (= :delayed (get-in delayed [:streams book-key :status])))
    (is (= :live (get-in restored [:streams book-key :status])))
    (is (= :live (get-in five-second-window [:streams book-key :status])))
    (is (= future-receipt-at-ms (:last-effective-payload-at-ms future-stream)))
    (is (= :delayed (:status future-stream)))
    (is (= 0 (:message-count future-stream)))))

(deftest applied-fast-l2-book-keeps-the-matching-l2book-fresh-without-faking-a-provider-message-test
  (let [book-key (model/subscription-key l2-book-subscription)
        initial (connected-book-state)
        after-fast-updates (-> initial
                               (l2-book-applied {:socket-id 1 :coin "BTC" :received-at-ms 5000})
                               (l2-book-applied {:socket-id 1 :coin "BTC" :received-at-ms 7000}))
        current (health-tick after-fast-updates 8000)
        stream (get-in current [:streams book-key])
        health (health-snapshot current 8000)]
    (testing "the validated l2 application supplies the l2Book freshness signal"
      (is (= 1000 (:last-payload-at-ms stream)))
      (is (= 7000 (get-in health [:streams book-key :last-payload-at-ms])))
      (is (= 1000 (get-in health [:streams book-key :age-ms])))
      (is (= :live (get-in health [:streams book-key :status])))
      (is (= :live (get-in health [:groups :market_data :worst-status]))))
    (testing "only a raw l2Book envelope counts as an l2Book provider message"
      (is (= 1 (:message-count stream))))))

(deftest applied-grouped-fast-l2-keeps-only-the-matching-grouped-l2book-fresh-test
  (let [book-key (model/subscription-key grouped-l2-book-subscription)
        initial (connected-book-state grouped-l2-book-subscription grouped-l2-subscription)
        current (-> initial
                    (l2-book-applied {:socket-id 1 :coin "BTC" :s 3 :received-at-ms 7000})
                    (health-tick 8000))
        stream (get-in current [:streams book-key])
        health (health-snapshot current 8000)]
    (testing "a matching grouped pair accepts the matching :s precision"
      (is (= 1000 (:last-payload-at-ms stream)))
      (is (= 7000 (get-in health [:streams book-key :last-payload-at-ms])))
      (is (= 1000 (get-in health [:streams book-key :age-ms])))
      (is (= :live (get-in health [:streams book-key :status])))
      (is (= :live (get-in health [:groups :market_data :worst-status]))))
    (testing "the derived health signal is not a provider l2Book payload"
      (is (= 1 (:message-count stream))))))

(deftest delayed-l2-before-its-grouped-subscription-cannot-pin-the-stream-idle-test
  (let [l2-key (model/subscription-key grouped-l2-subscription)
        envelope (fn [recv-at-ms]
                   (model/make-runtime-msg
                    :evt/decoded-envelope
                    recv-at-ms
                    {:socket-id 1
                     :recv-at-ms recv-at-ms
                     :envelope {:topic "l2"
                                :tier :lossless
                                :ts recv-at-ms
                                :payload {:channel "l2"
                                          :data {:c "BTC"}}}}))
        current (-> (connected-book-state grouped-l2-book-subscription grouped-l2-subscription)
                    (step (envelope 10))
                    :state
                    (step (envelope 1200))
                    :state
                    (health-tick 1200)
                    (health-tick 2200))
        stream (get-in current [:streams l2-key])]
    (is (= 1200 (:first-payload-at-ms stream)))
    (is (= 1200 (:last-payload-at-ms stream)))
    (is (= :n-a (:status stream)))))

(deftest applied-fast-l2-book-event-ages-out-under-the-existing-hysteresis-test
  (let [book-key (model/subscription-key l2-book-subscription)
        current (-> (connected-book-state)
                    (l2-book-applied {:socket-id 1 :coin "BTC" :received-at-ms 7000})
                    (health-tick 13001)
                    (health-tick 14001))
        health (health-snapshot current 14001)]
    (is (= :delayed (get-in current [:streams book-key :status])))
    (is (= :delayed (get-in health [:groups :market_data :worst-status])))
    (is (= 7000 (get-in health [:streams book-key :last-payload-at-ms])))
    (is (= 7001 (get-in health [:streams book-key :age-ms])))))

(deftest applied-fast-l2-book-event-never-refreshes-an-invalid-pair-test
  (let [book-key (model/subscription-key l2-book-subscription)
        initial (connected-book-state)
        unsubscribed (-> initial
                         (step (model/make-runtime-msg :cmd/send-message
                                                       2000
                                                       {:data {:method "unsubscribe"
                                                               :subscription l2-subscription}}))
                         :state)
        mismatched-group (connected-book-state grouped-l2-book-subscription
                                               {:type "l2" :c "BTC" :s 2})
        grouped (connected-book-state grouped-l2-book-subscription grouped-l2-subscription)
        cases [{:label "different socket"
                :state initial
                :event {:socket-id 2 :coin "BTC" :received-at-ms 7000}}
               {:label "different coin"
                :state initial
                :event {:socket-id 1 :coin "ETH" :received-at-ms 7000}}
               {:label "inactive fast subscription"
                :state unsubscribed
                :event {:socket-id 1 :coin "BTC" :received-at-ms 7000}}
               {:label "mismatched grouped pair"
                :state mismatched-group
                :event {:socket-id 1 :coin "BTC" :s 3 :received-at-ms 7000}}
               {:label "stale full-precision event after grouped subscription"
                :state grouped
                :event {:socket-id 1 :coin "BTC" :received-at-ms 7000}}
               {:label "grouped event for a full-precision subscription"
                :state initial
                :event {:socket-id 1 :coin "BTC" :s 3 :received-at-ms 7000}}]]
    (doseq [{:keys [label state event]} cases]
      (testing label
        (let [current (l2-book-applied state event)
              stream (get-in current [:streams book-key])
              health (health-snapshot current 8000)]
          (is (= 1000 (:last-payload-at-ms stream)))
          (is (= 1 (:message-count stream)))
          (is (= 1000 (get-in health [:streams book-key :last-payload-at-ms])))
          (is (= 7000 (get-in health [:streams book-key :age-ms]))))))))

(deftest invalid-grouped-l2book-snapshot-cannot-clear-a-delayed-book-health-state-test
  (let [book-key (model/subscription-key grouped-l2-book-subscription)
        snapshot (fn [time price]
                   {:channel "l2Book"
                    :data {:coin "BTC"
                           :time time
                           :levels [[{:px price :sz "1"}]
                                    [{:px "46900" :sz "1"}]]}})
        initial (connected-state-with-subscriptions
                 10
                 [grouped-l2-book-subscription grouped-l2-subscription])
        delayed (-> initial
                    (decoded-envelope 1000 "l2Book" :market (snapshot 1000 "46800"))
                    (health-tick 7000)
                    (health-tick 8000))
        after-invalid (-> delayed
                          (decoded-envelope 9000 "l2Book" :market (snapshot 9000 "46877"))
                          (health-tick 9000)
                          (health-tick 10000))
        restored (-> after-invalid
                     (decoded-envelope 11000 "l2Book" :market (snapshot 11000 "46800"))
                     (health-tick 11000)
                     (health-tick 12000))]
    (is (= :delayed (get-in delayed [:streams book-key :status])))
    (is (= 1000 (get-in after-invalid [:streams book-key :last-payload-at-ms])))
    (is (= 1000 (get-in after-invalid [:streams book-key :last-effective-payload-at-ms])))
    (is (= 2 (get-in after-invalid [:streams book-key :message-count])))
    (is (= :delayed (get-in (health-snapshot after-invalid 10000) [:groups :market_data :worst-status])))
    (is (= :live (get-in restored [:streams book-key :status])))))

(deftest subscription-rejected-downgrades-stream-but-keeps-desired-replay-test
  (let [base (-> (reducer/initial-runtime-state test-config)
                 (assoc :status :connected
                        :active-socket-id 1
                        :online? true)
                 (assoc-in [:transport :connected-at-ms] 10))
        sub {:type "clearinghouseState"
             :user "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
             :dex ""}
        sub-key (model/subscription-key sub)
        subscribed (:state (step base
                                 (model/make-runtime-msg :cmd/send-message
                                                         100
                                                         {:data {:method "subscribe"
                                                                 :subscription sub}})))
        rejected (:state (step subscribed
                               (model/make-runtime-msg :evt/subscription-rejected
                                                       200
                                                       {:subscription sub})))
        rejected-stream (get-in rejected [:streams sub-key])]
    (testing "Rejection downgrades the stream's health bookkeeping"
      (is (false? (:subscribed? rejected-stream)))
      (is (= :rejected (:status rejected-stream)))
      (is (= 200 (:rejected-at-ms rejected-stream)))
      (is (= :rejected
             (health/derive-stream-status 1000 rejected-stream))))
    (testing "Desired subscriptions keep the entry so reconnect replay self-heals"
      (is (= {sub-key sub} (:desired-subscriptions rejected))))
    (testing "A fresh subscribe intent re-arms the stream and clears the rejection stamp"
      (let [resubscribed (:state (step rejected
                                       (model/make-runtime-msg :cmd/send-message
                                                               300
                                                               {:data {:method "subscribe"
                                                                       :subscription sub}})))
            stream (get-in resubscribed [:streams sub-key])]
        (is (true? (:subscribed? stream)))
        (is (nil? (:rejected-at-ms stream)))
        (is (= :idle (:status stream)))))
    (testing "Rejection for an untracked subscription leaves state unchanged"
      (let [untouched (:state (step subscribed
                                    (model/make-runtime-msg :evt/subscription-rejected
                                                            210
                                                            {:subscription {:type "webData2"
                                                                            :user "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}})))]
        (is (= (dissoc (get-in subscribed [:streams sub-key]) :status)
               (dissoc (get-in untouched [:streams sub-key]) :status)))))))
