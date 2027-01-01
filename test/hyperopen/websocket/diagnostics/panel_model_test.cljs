(ns hyperopen.websocket.diagnostics.panel-model-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.websocket.diagnostics.panel-model :as panel-model]
            [hyperopen.websocket.diagnostics.policy :as policy]))

(def ^:private now-ms 1700000100000)

(def ^:private address
  "0x1234567890abcdef1234567890abcdef12345678")

(defn- stream
  [group topic status age-ms & [overrides]]
  (merge {:group group
          :topic topic
          :subscribed? true
          :status status
          :last-payload-at-ms (when age-ms (- now-ms age-ms))
          :descriptor {:type topic}}
         overrides))

(defn- order-book
  [status age-ms]
  (stream :market_data "l2Book" status age-ms
          {:stale-threshold-ms 5000
           :descriptor {:type "l2Book" :coin "BTC"}}))

(defn- trades
  [status age-ms]
  (stream :market_data "trades" status age-ms
          {:stale-threshold-ms 10000
           :descriptor {:type "trades" :coin "BTC"}}))

(def ^:private healthy-streams
  {:book (order-book :live 300)
   :trades (trades :live 2000)
   :open-orders (stream :orders_oms "openOrders" :n-a 3000 {:descriptor {:user address}})
   :fills (stream :orders_oms "userFills" :n-a 296000 {:descriptor {:user address}})
   :account (stream :account "clearinghouseState" :n-a 4000 {:descriptor {:user address :dex ""}})})

(def ^:private status-severity
  {:idle 0 :n-a 1 :live 2 :delayed 3 :rejected 4})

(defn- health
  ([streams] (health streams {}))
  ([streams transport]
   {:generated-at-ms now-ms
    :transport (merge {:state :connected
                       :freshness :live
                       :last-recv-at-ms (- now-ms 200)}
                      transport)
    :groups (reduce (fn [acc [group members]]
                      (assoc acc group {:worst-status (apply max-key status-severity
                                                             (map :status members))}))
                    {}
                    (group-by :group (vals streams)))
    :streams streams}))

(defn- panel
  ([health] (panel health {}))
  ([health websocket-ui] (panel health websocket-ui {}))
  ([health websocket-ui opts]
   (panel-model/panel (merge {:health health
                              :now-ms now-ms
                              :order-safety? false
                              :status (:status (policy/dominant-status health))
                              :timeline-limit 25
                              :websocket-ui websocket-ui}
                             opts))))

(defn- row-values
  [panel]
  (mapv (juxt :label :value) (:rows panel)))

(def ^:private disconnected
  {:state :disconnected
   :freshness :offline
   :last-recv-at-ms (- now-ms 20000)})

(deftest healthy-panel-says-connected-once-and-shows-data-age-test
  (let [result (panel (health healthy-streams))]
    (is (= :online (:state result)))
    (is (= "Connected" (:title result)))
    (is (nil? (:reason result)))
    (is (= [["Prices and order book" "Updated <1s ago"]
            ["Orders and fills" "Updated 3s ago"]
            ["Balances and positions" "Updated 4s ago"]]
           (row-values result)))
    (is (every? #(= :muted (:tone %)) (:rows result)))
    (is (= {:problems []
            :more nil
            :summary {:label "5 feeds" :value "No problems"}}
           (get-in result [:support :feeds])))))

(deftest delayed-order-book-is-named-and-listed-first-test
  (let [result (panel (health (assoc healthy-streams :book (order-book :delayed 14000))))]
    (is (= :delayed (:state result)))
    (is (= "Order book is 14s behind" (:title result)))
    (is (= "Prices on screen may be out of date. Orders and balances are still connected."
           (:reason result)))
    (is (= {:key "market_data"
            :label "Prices and order book"
            :tone :warn
            :value "14s behind"}
           (first (:rows result))))
    (is (= {:problems [{:label "Order book, BTC" :value "14s, usually within 5s"}]
            :more nil
            :summary {:label "4 other feeds" :value "No problems"}}
           (get-in result [:support :feeds])))))

(deftest delayed-order-book-outranks-older-late-trades-test
  (let [result (panel (health (assoc healthy-streams
                                     :book (order-book :delayed 6000)
                                     :trades (trades :delayed 90000))
                              {:last-recv-at-ms (- now-ms 6000)}))]
    (is (= "Order book is 6s behind" (:title result)))
    (is (= ["Order book, BTC" "Trades, BTC"]
           (mapv :label (get-in result [:support :feeds :problems]))))))

(deftest reassurance-needs-healthy-account-feeds-test
  (let [book {:book (order-book :delayed 14000)}]
    (is (= "Prices on screen may be out of date."
           (:reason (panel (health book))))
        "no account is loaded, so there is nothing to vouch for")
    (is (= "Prices on screen may be out of date."
           (:reason (panel (health (merge healthy-streams
                                          book
                                          {:fills (stream :orders_oms "userFills" :rejected nil
                                                          {:subscribed? false})}))))))))

(deftest quiet-market-with-a-live-order-book-is-connected-test
  (let [result (panel (health (assoc healthy-streams :trades (trades :delayed 45000))))]
    (is (= :online (:state result)))
    (is (= "Connected" (:title result)))
    (is (nil? (:reason result)))
    (is (= {:key "market_data"
            :label "Prices and order book"
            :tone :muted
            :value "No trades for 45s"}
           (first (:rows result))))
    (is (= {:problems []
            :more nil
            :summary {:label "5 feeds" :value "No problems"}}
           (get-in result [:support :feeds]))))
  (testing "neither trades nor book changes arrive"
    (let [result (panel (health (assoc healthy-streams
                                       :book (order-book :delayed 14000)
                                       :trades (trades :delayed 45000))))]
      (is (= "Connected" (:title result)))
      (is (= {:key "market_data"
              :label "Prices and order book"
              :tone :muted
              :value "No trades for 45s"}
             (first (:rows result))))
      (is (= [] (get-in result [:support :feeds :problems])))))
  (testing "a trade that just arrived is shown before its feed is marked live again"
    (is (= "Updated <1s ago"
           (:value (first (:rows (panel (health (assoc healthy-streams :trades (trades :delayed 400))))))))))
  (testing "another market that is trading keeps the row about prices"
    (is (= "Updated <1s ago"
           (:value (first (:rows (panel (health (assoc healthy-streams
                                                       :trades (trades :delayed 45000)
                                                       :other-trades (assoc-in (trades :live 2000)
                                                                               [:descriptor :coin]
                                                                               "ETH")))))))))))

(deftest quiet-market-is-left-out-of-other-problems-test
  (let [result (panel (health (assoc healthy-streams
                                     :trades (trades :delayed 45000)
                                     :fills (stream :orders_oms "userFills" :rejected nil
                                                    {:subscribed? false}))))]
    (is (= :delayed (:state result)))
    (is (= "Fills feed isn't available" (:title result)))
    (is (= [["Prices and order book" "No trades for 45s"]
            ["Orders and fills" "Partly unavailable"]
            ["Balances and positions" "Updated 4s ago"]]
           (row-values result)))
    (is (= [:muted :warn :muted] (mapv :tone (:rows result))))
    (is (= {:problems [{:label "Fills" :value "Refused"}]
            :more nil
            :summary {:label "4 other feeds" :value "No problems"}}
           (get-in result [:support :feeds])))))

(deftest late-trades-without-a-live-order-book-are-not-called-behind-test
  (let [streams (assoc healthy-streams :trades (trades :delayed 45000))]
    (doseq [other-streams [(dissoc streams :book)
                           (assoc-in streams [:book :descriptor :coin] "ETH")]]
      (let [result (panel (health other-streams))]
        (is (= :delayed (:state result)))
        (is (= "No new trades for 45s" (:title result)))
        (is (= "This can be normal in a quiet market." (:reason result)))
        (is (= {:key "market_data"
                :label "Prices and order book"
                :tone :warn
                :value "No trades for 45s"}
               (first (:rows result))))
        (is (= [{:label "Trades, BTC" :value "No trades for 45s"}]
               (get-in result [:support :feeds :problems])))))))

(deftest refused-feed-is-not-reported-as-a-lost-connection-test
  (let [result (panel (health (assoc healthy-streams
                                     :twaps (stream :orders_oms "userTwapHistory" :rejected nil
                                                    {:subscribed? false
                                                     :descriptor {:user address}}))))]
    (is (= :delayed (:state result)))
    (is (= "TWAP history feed isn't available" (:title result)))
    (is (= "Hyperliquid refused this feed, so what you see there may be out of date."
           (:reason result)))
    (is (= [["Prices and order book" "Updated <1s ago"]
            ["Orders and fills" "Partly unavailable"]
            ["Balances and positions" "Updated 4s ago"]]
           (row-values result)))
    (is (= [{:label "TWAP history" :value "Refused"}]
           (get-in result [:support :feeds :problems])))))

(deftest lost-connection-stops-every-row-even-while-feeds-still-look-live-test
  (let [result (panel (health healthy-streams disconnected))]
    (is (= :offline (:state result)))
    (is (= :err (:tone result)))
    (is (= "Disconnected for 20s" (:title result)))
    (is (= "Can't reach Hyperliquid, so prices, orders and balances on screen are out of date. Check your internet connection."
           (:reason result)))
    (is (= #{["Stopped 20s ago" :err]}
           (set (map (juxt :value :tone) (:rows result)))))
    (is (= {:problems []
            :more nil
            :summary {:label "5 feeds" :value "Stopped"}}
           (get-in result [:support :feeds])))))

(deftest silent-connection-never-vouches-for-orders-and-balances-test
  (testing "the order book is late first, before the whole connection is known to be quiet"
    (let [result (panel (health (assoc healthy-streams :book (order-book :delayed 7000))
                                {:last-recv-at-ms (- now-ms 7000)}))]
      (is (= "Order book is 7s behind" (:title result)))
      (is (= "Prices on screen may be out of date." (:reason result)))
      (is (= {:label "4 other feeds" :value "Nothing for 7s"}
             (get-in result [:support :feeds :summary])))))
  (testing "then the whole connection is reported"
    (let [result (panel (health (assoc healthy-streams :book (order-book :delayed 30000))
                                {:freshness :delayed
                                 :last-recv-at-ms (- now-ms 30000)}))]
      (is (= :delayed (:state result)))
      (is (= "No data for 30s" (:title result)))
      (is (= "Nothing is arriving from Hyperliquid, so prices, orders and balances on screen may be out of date."
             (:reason result)))
      (is (= #{["Stopped 30s ago" :warn]}
             (set (map (juxt :value :tone) (:rows result)))))
      (is (= {:problems []
              :more nil
              :summary {:label "5 feeds" :value "Stopped"}}
             (get-in result [:support :feeds]))))))

(deftest open-connection-that-never-delivers-is-not-called-healthy-test
  (let [result (panel (health {:book (order-book :idle nil)}
                              {:freshness :delayed :last-recv-at-ms nil}))]
    (is (= "No data yet" (:title result)))
    (is (= {:label "1 feed" :value "No data yet"}
           (get-in result [:support :feeds :summary])))
    (is (= ["Prices and order book" "No data yet"] (first (row-values result))))))

(deftest returning-data-is-catching-up-not-late-test
  (let [book (panel (health (-> healthy-streams
                                (dissoc :trades)
                                (assoc :book (order-book :delayed 400)))))
        transport (panel (health (dissoc healthy-streams :book :trades) {:freshness :delayed}))]
    (doseq [result [book transport]]
      (is (= "Catching up" (:title result)))
      (is (= "New data is arriving again." (:reason result))))
    (is (= "Catching up" (:value (first (:rows book)))))
    (is (= [{:label "Order book, BTC" :value "Catching up"}]
           (get-in book [:support :feeds :problems])))
    (is (= {:label "3 feeds" :value "Catching up"}
           (get-in transport [:support :feeds :summary])))))

(deftest first-connection-is-not-described-as-a-lost-one-test
  (let [result (panel (health {:book (order-book :idle nil)}
                              {:state :connecting :freshness :reconnecting :last-recv-at-ms nil}))]
    (is (= :reconnecting (:state result)))
    (is (= "Connecting..." (:title result)))
    (is (not (str/includes? (:reason result) "out of date")))
    (is (= {:key "market_data" :label "Prices and order book" :tone :muted :value "No data yet"}
           (first (:rows result))))))

(deftest socket-that-reopens-and-drops-without-data-is-still-an-outage-test
  (doseq [timeline [[{:event :connected :at-ms (- now-ms 60000)}
                     {:event :reconnecting :at-ms (- now-ms 9000)}]
                    [{:event :reconnecting :at-ms (- now-ms 9000)}]]]
    (let [result (panel (health healthy-streams (assoc disconnected
                                                       :state :reconnecting
                                                       :last-recv-at-ms nil))
                        {:diagnostics-timeline timeline}
                        {:order-safety? true})]
      (is (= "Reconnecting..." (:title result)))
      (is (str/includes? (:reason result) "out of date"))
      (is (str/includes? (:reason result) "Open order safety may cancel your open orders"))
      (is (= #{["Stopped" :warn]}
             (set (map (juxt :value :tone) (:rows result)))))
      (is (= {:label "5 feeds" :value "Stopped"}
             (get-in result [:support :feeds :summary]))))))

(deftest open-order-safety-warns-that-orders-may-be-cancelled-test
  (doseq [transport [disconnected (assoc disconnected :state :reconnecting)]]
    (let [reason (:reason (panel (health healthy-streams transport) {} {:order-safety? true}))]
      (is (str/includes? reason "Open order safety may cancel your open orders if this lasts.")))))

(deftest group-with-only-refused-feeds-is-unavailable-test
  (let [refused (stream :account "clearinghouseState" :rejected nil {:subscribed? false})]
    (is (= "Unavailable"
           (:value (last (:rows (panel (health (assoc healthy-streams :account refused))))))))))

(deftest reconnecting-panel-makes-no-promise-about-open-orders-test
  (let [result (panel (health healthy-streams (assoc disconnected :state :reconnecting)))]
    (is (= :reconnecting (:state result)))
    (is (= "Reconnecting..." (:title result)))
    (is (= "Prices, orders and balances on screen are out of date until this finishes."
           (:reason result)))
    (is (every? #(= :warn (:tone %)) (:rows result)))))

(deftest never-connected-panel-omits-unknown-durations-test
  (let [result (panel (health {:book (order-book :idle nil)}
                              (assoc disconnected :last-recv-at-ms nil)))]
    (is (= "Disconnected" (:title result)))
    (is (= "Can't reach Hyperliquid, so nothing on screen is updating. Check your internet connection."
           (:reason result)))
    (is (= [["Prices and order book" "No data yet"]
            ["Orders and fills" "Not in use"]
            ["Balances and positions" "Not in use"]]
           (row-values result)))))

(deftest subscribed-feed-without-data-is-waiting-and-unsubscribed-feeds-are-ignored-test
  (let [result (panel (health {:book (order-book :idle nil)
                               :old-trades (assoc (trades :idle 500) :subscribed? false)}))]
    (is (= "Waiting for first update" (:value (first (:rows result)))))
    (is (= {:label "1 feed" :value "No problems"}
           (get-in result [:support :feeds :summary]))))
  (is (= {:label "No feeds in use" :value ""}
         (get-in (panel (health {})) [:support :feeds :summary]))))

(deftest problem-feeds-are-capped-with-an-honest-remainder-test
  (let [refused (into {}
                      (map (fn [idx]
                             [idx (stream :account "clearinghouseState" :rejected nil
                                          {:subscribed? false
                                           :descriptor {:user address :dex (str "dex" idx)}})]))
                      (range 7))
        feeds (get-in (panel (health (merge healthy-streams refused))) [:support :feeds])]
    (is (= 5 (count (:problems feeds))))
    (is (= "2 more slow or refused feeds" (:more feeds)))
    (is (= {:label "5 other feeds" :value "No problems"} (:summary feeds)))))

(deftest support-details-never-show-an-address-test
  (let [streams (assoc healthy-streams
                       :fills (stream :orders_oms "userFills" :rejected nil
                                      {:subscribed? false
                                       :descriptor {:user address}}))]
    (is (not (str/includes? (pr-str (panel (health streams)
                                           {:diagnostics-timeline [{:event :connected
                                                                    :at-ms now-ms
                                                                    :details {:user address}}]}))
                            address)))))

(deftest session-section-uses-plain-event-names-and-hides-counters-that-never-move-test
  (let [support (:support (panel (health healthy-streams)
                                 {:reconnect-count 2
                                  :auto-recover-count 0
                                  :reset-counts {:market_data 0 :orders_oms 0 :all 0}
                                  :diagnostics-timeline [{:event :connected :at-ms (- now-ms 296000)}
                                                         {:event :offline :at-ms (- now-ms 60000)}
                                                         {:event :gap-detected :at-ms (- now-ms 5000)}]}))]
    (is (= [["Connected" "4m ago"]
            ["Went offline" "1m ago"]
            ["Missed some updates" "5s ago"]]
           (mapv (juxt :label :value) (:events support))))
    (is (= [{:label "Automatic reconnects" :value "2"}] (:counters support)))))

(deftest counters-appear-only-once-they-have-counted-something-test
  (let [counters #(get-in (panel (health healthy-streams) %) [:support :counters])]
    (is (= [] (counters {:reconnect-count 0 :info-rate-limit {:count 0}})))
    (is (= [{:label "Rate limits hit" :value "2"}]
           (counters {:info-rate-limit {:count 2}})))))

(deftest format-age-uses-one-unit-test
  (is (= [nil "<1s" "1s" "59s" "1m" "59m" "1h" "26h"]
         (mapv panel-model/format-age
               [nil 999 1000 59999 60000 3599999 3600000 93600000]))))
