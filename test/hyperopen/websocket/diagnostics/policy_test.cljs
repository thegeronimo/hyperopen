(ns hyperopen.websocket.diagnostics.policy-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.websocket.diagnostics.catalog :as catalog]
            [hyperopen.websocket.diagnostics.policy :as policy]
            [hyperopen.websocket.health :as health]))

(defn- base-health
  []
  {:generated-at-ms 1700000000000
   :transport {:state :connected
               :freshness :live
               :last-recv-at-ms 1699999999500
               :expected-traffic? true
               :attempt 2}
   :groups {:orders_oms {:worst-status :idle}
            :market_data {:worst-status :live}
            :account {:worst-status :n-a}}
   :streams {["trades" "BTC" nil nil nil]
             {:group :market_data
              :topic "trades"
              :subscribed? true
              :status :live
              :last-payload-at-ms 1699999995000
              :stale-threshold-ms 10000
              :descriptor {:type "trades" :coin "BTC"}}}})

(deftest healthy-transport-scores-higher-than-delayed-transport-test
  (let [healthy (policy/connection-meter-model (base-health))
        delayed (policy/connection-meter-model
                 (assoc-in (base-health) [:transport :freshness] :delayed))]
    (is (> (:score healthy) (:score delayed)))))

(deftest delayed-stream-never-improves-connection-score-test
  (let [healthy (policy/connection-meter-model (base-health))
        delayed-stream (policy/connection-meter-model
                        (-> (base-health)
                            (assoc-in [:groups :market_data :worst-status] :delayed)
                            (assoc-in [:streams ["trades" "BTC" nil nil nil] :status] :delayed)
                            (assoc-in [:streams ["trades" "BTC" nil nil nil] :last-payload-at-ms]
                                      1699999980000)))]
    (is (<= (:score delayed-stream) (:score healthy)))))

(deftest browser-network-breakdown-is-exposed-when-it-affects-score-test
  (let [meter (policy/connection-meter-model
               (base-health)
               {:network-hint {:effective-type "3g"
                               :rtt 450
                               :downlink 0.7
                               :save-data? false}})
        network-row (some #(when (= :browser-network (:id %)) %) (:breakdown meter))]
    (is (some? network-row))
    (is (= 20 (:penalty network-row)))
    (is (re-find #"3g" (:detail network-row)))))

(deftest info-rate-limit-model-reports-active-throttle-and-clears-after-cooldown-test
  (is (nil? (policy/info-rate-limit-model {} 1700000000000)))
  (is (nil? (policy/info-rate-limit-model
             {:websocket-ui {:info-rate-limit {:count 0 :until-ms 0 :last-at-ms nil}}}
             1700000000000)))
  (let [state {:websocket-ui {:info-rate-limit {:count 2
                                                :until-ms 1700000005000
                                                :last-at-ms 1700000000000}}}
        model (policy/info-rate-limit-model state 1700000000000)]
    (is (true? (:active? model)))
    (is (= 2 (:count model)))
    (is (= 5 (:retry-in-seconds model)))
    (is (= 1700000000000 (:last-at-ms model))))
  (let [state {:websocket-ui {:info-rate-limit {:count 2
                                                :until-ms 1700000005000
                                                :last-at-ms 1700000000000}}}
        model (policy/info-rate-limit-model state 1700000009000)]
    (is (false? (:active? model)))
    (is (= 2 (:count model)))
    (is (nil? (:retry-in-seconds model)))))

(deftest reconnect-and-reset-availability-models-use-deterministic-cooldown-labels-test
  (let [state {:websocket-ui {:reconnect-cooldown-until-ms 1700000005000
                              :reset-cooldown-until-ms 1700000004000}
               :websocket {:health {:generated-at-ms 1700000000000
                                    :transport {:state :connected}}}}
        health {:generated-at-ms 1700000000000
                :transport {:state :connected}}]
    (is (= "Reconnect in 5s"
           (:label (policy/reconnect-availability state health 1700000000000))))
    (is (= "Reset in 4s"
           (:label (policy/reset-availability state health 1700000000000))))))

(deftest lost-connection-outranks-feeds-that-still-look-live-test
  (doseq [[transport expected-status expected-label]
          [[{:state :disconnected :freshness :offline} :offline "Offline"]
           [{:state :disconnected :freshness :live} :offline "Offline"]
           [{:state :reconnecting :freshness :reconnecting} :reconnecting "Reconnecting"]
           [{:state :connecting :freshness :reconnecting} :reconnecting "Reconnecting"]]
          market-status [:live :delayed]]
    (let [meter (policy/connection-meter-model
                 (-> (base-health)
                     (update :transport merge transport)
                     (assoc-in [:groups :market_data :worst-status] market-status)))]
      (is (= :transport (:source meter)))
      (is (= expected-status (:status meter)))
      (is (= expected-label (:label meter))))))

(deftest problem-in-any-group-outranks-a-live-group-test
  (let [meter (policy/connection-meter-model
               (assoc-in (base-health) [:groups :account :worst-status] :rejected))]
    (is (= :account (:source meter)))
    (is (= :rejected (:status meter)))
    (is (= "Delayed" (:label meter)))
    (is (= :delayed (policy/connection-state (:status meter))))))

(deftest group-without-a-status-counts-as-idle-test
  (let [health (update (base-health) :groups select-keys [:market_data])]
    (is (= :live (:status (policy/dominant-status health)))))
  (is (= :offline (policy/connection-state (:status (policy/dominant-status {}))))
      "no health data at all is not reported as connected"))

(def ^:private trades-key ["trades" "BTC" nil nil nil])

(def ^:private book-key ["l2Book" "BTC" nil nil nil])

(defn- quiet-market-health
  [& {:keys [book trades transport]}]
  (let [now-ms 1700000000000
        with-age (fn [{:keys [age-ms] :as stream}]
                   (cond-> (dissoc stream :age-ms)
                     age-ms (assoc :last-payload-at-ms (- now-ms age-ms))))
        streams {trades-key (with-age (merge {:group :market_data
                                              :topic "trades"
                                              :subscribed? true
                                              :status :delayed
                                              :age-ms 45000
                                              :stale-threshold-ms 10000
                                              :descriptor {:type "trades" :coin "BTC"}}
                                             trades))
                 book-key (with-age (merge {:group :market_data
                                            :topic "l2Book"
                                            :subscribed? true
                                            :status :live
                                            :age-ms 200
                                            :stale-threshold-ms 5000
                                            :descriptor {:type "l2Book" :coin "BTC"}}
                                           book))}]
    (-> (base-health)
        (update :transport merge transport)
        (assoc :streams streams)
        (assoc-in [:groups :market_data :worst-status]
                  (reduce health/worst-status (map :status (vals streams)))))))

(defn- meter-label
  [health]
  (:label (policy/connection-meter-model health)))

(deftest quiet-market-is-fully-online-test
  (doseq [[description health]
          [["trades turned late" (quiet-market-health)]
           ["trades are about to turn late"
            (quiet-market-health :trades {:status :live :age-ms 9500})]
           ["the book has not changed either"
            (quiet-market-health :book {:status :delayed :age-ms 18000})]
           ["the book is about to turn late"
            (quiet-market-health :book {:age-ms 4900})]
           ["the last trade and the last book change were a while ago"
            (quiet-market-health :book {:status :delayed :age-ms 8000}
                                 :trades {:status :live :age-ms 9000})]
           ["the last trade was reported just after its book update"
            (quiet-market-health :book {:status :delayed :age-ms 8000}
                                 :trades {:status :live :age-ms 7800})]
           ["the computer's clock runs a few seconds fast"
            (quiet-market-health :book {:status :delayed :age-ms 12000}
                                 :trades {:status :live :age-ms 8000})]
           ["the first trade after a pause arrived before its book update"
            (quiet-market-health :book {:status :delayed :age-ms 17000}
                                 :trades {:age-ms 400})]
           ["the price grouping was just changed"
            (quiet-market-health :book {:status :idle
                                        :age-ms nil
                                        :subscribed-at-ms 1699999999000})]]]
    (is (= {:label "Online" :tone :success :active-bars 4 :penalty 0}
           (select-keys (policy/connection-meter-model health)
                        [:label :tone :active-bars :penalty]))
        description)))

(deftest late-trades-need-their-own-markets-book-test
  (doseq [[description book]
          [["another market" {:descriptor {:type "l2Book" :coin "ETH"}}]
           ["no market named" {:descriptor {:type "l2Book"}}]
           ["book without data" {:status :idle :age-ms nil}]
           ["book that never starts" {:status :idle
                                      :age-ms nil
                                      :subscribed-at-ms 1699999980000}]
           ["closed book" {:subscribed? false}]]]
    (is (= "Delayed" (meter-label (quiet-market-health :book book)))
        description))
  (is (= "Delayed" (meter-label (quiet-market-health :book {:descriptor {}}
                                                     :trades {:descriptor {}})))
      "two unnamed markets are not the same market"))

(deftest late-book-is-not-excused-as-quiet-test
  (doseq [[description overrides]
          [["trades keep arriving without book changes"
            {:book {:age-ms 14000} :trades {:status :live :age-ms 300}}]
           ["a trade stayed without a book change"
            {:book {:age-ms 14000} :trades {:status :live :age-ms 8000}}]
           ["a busy market's book just turned late"
            {:book {:age-ms 6000} :trades {:status :live :age-ms 300}}]
           ["the first trade after a pause is no longer recent"
            {:book {:age-ms 17000} :trades {:age-ms 2500}}]
           ["the regular full copy did not arrive"
            {:book {:age-ms 31000}}]
           ["nothing arrives on the connection"
            {:book {:age-ms 7000} :transport {:last-recv-at-ms 1699999993000}}]
           ["the trades feed never delivered"
            {:book {:age-ms 7000} :trades {:status :idle :age-ms nil}}]
           ["the trades feed is for another market"
            {:book {:age-ms 7000} :trades {:descriptor {:type "trades" :coin "ETH"}}}]
           ["the trades feed is closed"
            {:book {:age-ms 7000} :trades {:subscribed? false}}]]]
    (is (= "Delayed"
           (meter-label (apply quiet-market-health
                               (mapcat identity (assoc-in overrides [:book :status] :delayed)))))
        description)))

(deftest quiet-market-does-not-hide-a-real-problem-test
  (doseq [[description expected health]
          [["refused feed" "Delayed"
            (assoc-in (quiet-market-health) [:groups :orders_oms :worst-status] :rejected)]
           ["another late market feed" "Delayed"
            (assoc-in (quiet-market-health) [:streams ["l2Book" "ETH" nil nil nil]]
                      {:group :market_data
                       :topic "l2Book"
                       :subscribed? true
                       :status :delayed
                       :descriptor {:type "l2Book" :coin "ETH"}})]
           ["lost connection" "Offline"
            (update (quiet-market-health) :transport merge {:state :disconnected :freshness :offline})]]]
    (is (= expected (:label (policy/connection-meter-model health)))
        description)))

(deftest late-group-without-a-late-feed-stays-delayed-test
  (is (= "Delayed"
         (:label (policy/connection-meter-model
                  (assoc-in (base-health) [:groups :market_data :worst-status] :delayed))))))

(deftest connection-state-covers-every-status-test
  (is (= {:idle :online
          :event-driven :online
          :live :online
          :delayed :delayed
          :rejected :delayed
          :reconnecting :reconnecting
          :offline :offline
          :unknown :offline}
         (into {}
               (map (juxt identity policy/connection-state))
               (keys catalog/status-catalog)))))
