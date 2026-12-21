(ns hyperopen.runtime.effect-adapters.asset-selector-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.api.default :as api]
            [hyperopen.api.projections.market :as market-projections]
            [hyperopen.asset-selector.query :as asset-selector-query]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.api-effects :as api-effects]
            [hyperopen.runtime.effect-adapters.asset-selector :as asset-adapters]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.runtime.effect-adapters.websocket :as websocket-adapters]
            [hyperopen.websocket.active-asset-ctx :as active-ctx]
            [hyperopen.websocket.candles :as candles]
            [hyperopen.websocket.client :as ws-client]
            [hyperopen.websocket.orderbook :as orderbook]
            [hyperopen.websocket.outcome-bbo :as outcome-bbo]))

(deftest asset-selector-markets-effect-deps-carry-spot-meta-projection-test
  (is (identical? market-projections/apply-spot-meta-success
                  (:apply-spot-meta-success
                   (effect-adapters/asset-selector-markets-effect-deps (atom {}) nil)))))

(deftest asset-selector-markets-effect-deps-write-spot-meta-to-app-state-test
  (async done
    (let [store (atom {})
          spot-meta {:tokens [{:name "HYPE" :index 150 :tokenId "0xbaadf00d"}]}
          deps (assoc (effect-adapters/asset-selector-markets-effect-deps store {:phase :full})
                      :request-asset-selector-markets-fn
                      (fn [_store _opts]
                        (js/Promise.resolve
                         {:phase :full
                          :spot-meta spot-meta
                          :market-state {:markets [] :loaded-at-ms 1}}))
                      :after-asset-selector-success! nil)]
      (-> (api-effects/fetch-asset-selector-markets! deps)
          (.then (fn [_]
                   (is (= spot-meta (get-in @store [:spot :meta])))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))

(deftest facade-asset-selector-adapters-delegate-to-asset-selector-module-test
  (is (identical? asset-adapters/persist-asset-selector-markets-cache!
                  effect-adapters/persist-asset-selector-markets-cache!))
  (is (identical? asset-adapters/persist-active-market-display!
                  effect-adapters/persist-active-market-display!))
  (is (identical? asset-adapters/load-active-market-display
                  effect-adapters/load-active-market-display))
  (is (identical? asset-adapters/sync-asset-selector-active-ctx-subscriptions
                  effect-adapters/sync-asset-selector-active-ctx-subscriptions)))

(deftest queue-asset-icon-status-wrapper-injects-facade-schedule-animation-frame-seam-test
  (let [captured (atom nil)
        store (atom {})]
    (with-redefs [effect-adapters/schedule-animation-frame! (fn [_] :raf-id)
                  asset-adapters/queue-asset-icon-status!
                  (fn [opts]
                    (reset! captured opts))]
      (effect-adapters/queue-asset-icon-status nil store {:market-key "perp:BTC"
                                                           :icon-status :loaded})
      (is (= :raf-id ((:schedule-animation-frame! @captured) (fn [] nil))))
      (is (fn? (:flush-queued-asset-icon-statuses! @captured))))))

(deftest sync-asset-selector-active-ctx-subscriptions-diffs-owner-scoped-coins-test
  (let [store (atom {:asset-selector {}})
        sent-messages (atom [])
        original-state @active-ctx/active-asset-ctx-state]
    (reset! active-ctx/active-asset-ctx-state {:subscriptions #{"BTC" "SOL"}
                                                :owners-by-coin {"BTC" #{:asset-selector}
                                                                 "SOL" #{:asset-selector}}
                                                :coins-by-owner {:asset-selector #{"BTC" "SOL"}}
                                                :contexts {}})
    (try
      (with-redefs [asset-selector-query/selector-visible-market-coins (fn [_]
                                                                          #{"BTC" "ETH"})
                    ws-client/send-message! (fn [message]
                                              (swap! sent-messages conj message)
                                              true)]
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store))
      (is (= [{:method "subscribe"
               :subscription {:type "activeAssetCtx"
                              :coin "ETH"}}
              {:method "unsubscribe"
               :subscription {:type "activeAssetCtx"
                              :coin "SOL"}}]
             @sent-messages))
      (is (= #{"BTC" "ETH"}
             (active-ctx/get-subscribed-coins-by-owner :asset-selector)))
      (finally
        (reset! active-ctx/active-asset-ctx-state original-state)))))

(deftest sync-asset-selector-active-ctx-subscriptions-preserves-owned-selector-coins-while-live-updates-are-paused-test
  (let [store (atom {:asset-selector {:live-market-subscriptions-paused? true}})
        sent-messages (atom [])
        original-state @active-ctx/active-asset-ctx-state]
    (reset! active-ctx/active-asset-ctx-state {:subscriptions #{"BTC" "SOL"}
                                                :owners-by-coin {"BTC" #{:asset-selector}
                                                                 "SOL" #{:asset-selector}}
                                                :coins-by-owner {:asset-selector #{"BTC" "SOL"}}
                                                :contexts {}})
    (try
      (with-redefs [asset-selector-query/selector-visible-market-coins (fn [_]
                                                                          #{"BTC" "ETH"})
                    ws-client/send-message! (fn [message]
                                              (swap! sent-messages conj message)
                                              true)]
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store))
      (is (empty? @sent-messages))
      (is (= #{"BTC" "SOL"}
             (active-ctx/get-subscribed-coins-by-owner :asset-selector)))
      (finally
        (reset! active-ctx/active-asset-ctx-state original-state)))))

(deftest correct-unresolved-active-asset-reselects-a-real-market-test
  (let [market-by-key {"perp:HYPE" {:key "perp:HYPE" :market-type :perp :coin "HYPE"}
                       "spot:@336" {:key "spot:@336" :market-type :spot :coin "@336"
                                    :base "KHYPE" :quote "USDC"}}
        dispatched (atom [])
        dispatch! (fn [_store _event actions] (swap! dispatched conj actions))
        store-for (fn [phase active-asset]
                    (atom {:active-asset active-asset
                           :asset-selector {:phase phase :market-by-key market-by-key}}))]
    (is (= "@336" (asset-adapters/correct-unresolved-active-asset!
                   (store-for :full "KHYPE") dispatch!)))
    (is (= [[[:actions/select-asset "@336"]]] @dispatched))
    (reset! dispatched [])
    (is (nil? (asset-adapters/correct-unresolved-active-asset!
               (store-for :bootstrap "KHYPE") dispatch!)))
    (is (nil? (asset-adapters/correct-unresolved-active-asset!
               (store-for :full "HYPE") dispatch!)))
    (is (nil? (asset-adapters/correct-unresolved-active-asset!
               (store-for :full "@336") dispatch!)))
    (is (= [] @dispatched))
    (is (= "BTC" (asset-adapters/correct-unresolved-active-asset!
                  (store-for :full "FOOBAR") dispatch!)))
    (is (= [[[:actions/select-asset "BTC"]]] @dispatched))))

(deftest sync-holds-bbo-subscriptions-for-outcome-rows-on-screen-test
  (let [store (atom {:asset-selector {}})
        sent (atom [])
        seeded (atom [])
        desired (atom ["#10" "#20"])]
    (outcome-bbo/reset-runtime!)
    (with-redefs [asset-selector-query/selector-visible-market-coins (fn [_] #{})
                  asset-selector-query/outcome-top-of-book-coins (fn [_] @desired)
                  api/request-l2-book-snapshot! (fn [coin opts]
                                                  (swap! seeded conj [coin opts])
                                                  (js/Promise. (fn [_ _] nil)))
                  ws-client/send-message! (fn [message] (swap! sent conj message) true)]
      (outcome-bbo/register-hooks! {:store store})
      (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
      (is (= [{:method "subscribe" :subscription {:type "bbo" :coin "#10"}}
              {:method "subscribe" :subscription {:type "bbo" :coin "#20"}}]
             @sent))
      (is (= ["#10" "#20"] (mapv first @seeded)))
      (is (every? (fn [[_ opts]]
                    (and (= :low (:priority opts))
                         (= 1 (:cache-ttl-ms opts))
                         (fn? (:active?-fn opts))))
                  @seeded)
          "each seed carries the stable request policy and its own liveness closure")
      (reset! sent [])
      (reset! desired ["#20"])
      (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
      (is (= [{:method "unsubscribe" :subscription {:type "bbo" :coin "#10"}}] @sent)
          "a row that left the screen (or a closed selector) drops its subscription")
      (is (= 2 (count @seeded)) "a held subscription is not seeded again")
      (reset! sent [])
      (swap! store assoc-in [:asset-selector :live-market-subscriptions-paused?] true)
      (reset! desired [])
      (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
      (is (empty? @sent) "paused live updates keep what is held")
      (is (= #{"#20"} (outcome-bbo/get-subscribed-coins))))
    (outcome-bbo/reset-runtime!)))

(deftest selector-expiry-gates-live-feeds-and-revalidates-only-the-outcome-catalog-test
  (let [now 1900000000000
        expired {:key "outcome:80829" :coin "#808290" :market-type :outcome
                 :expiry-ms now :outcome-clock {:kind :settles :at-ms now}
                 :outcome-sides [{:coin "#808290" :side-index 0} {:coin "#808291" :side-index 1}]}
        live-sport {:key "outcome:80805" :coin "#808050" :market-type :outcome
                    :outcome-category :sports :outcome-clock {:kind :starts :at-ms now}
                    :outcome-sides [{:coin "#808050" :side-index 0 :bid "0.40" :ask "0.60"}
                                    {:coin "#808051" :side-index 1 :bid "0.40" :ask "0.60"}]}
        markets [expired live-sport]
        store (atom {:asset-selector {:phase :full :visible-dropdown :asset-selector :markets markets
                                      :loaded-at-ms 1
                                      :market-by-key (into {} (map (juxt :key identity) markets))
                                      :market-index-by-key {"outcome:80829" 0 "outcome:80805" 1}}})
        sent (atom []) seeded (atom []) revalidations (atom [])
        original-active-ctx @active-ctx/active-asset-ctx-state]
    (reset! active-ctx/active-asset-ctx-state {:subscriptions #{} :owners-by-coin {} :coins-by-owner {} :contexts {}})
    (outcome-bbo/reset-runtime!)
    (try
      (with-redefs [platform/now-ms (constantly now)
                    ws-client/send-message! (fn [message] (swap! sent conj message) true)
                    api/request-l2-book-snapshot! (fn [coin opts]
                                                    (swap! seeded conj [coin opts])
                                                    (js/Promise.resolve nil))
                    api/request-outcome-meta! (fn
                                                ([] (swap! revalidations conj nil)
                                                    (js/Promise. (fn [_ _] nil)))
                                                ([opts] (swap! revalidations conj opts)
                                                        (js/Promise. (fn [_ _] nil))))]
        (outcome-bbo/register-hooks! {:store store})
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
        (is (= [{:method "subscribe" :subscription {:type "activeAssetCtx" :coin "#808050"}}
                {:method "subscribe" :subscription {:type "bbo" :coin "#808050"}}]
               @sent)
            "an expired cached outcome opens no active context or BBO feed; sports start time stays live")
        (reset! sent [])
        (let [first-active? (:active?-fn (first @revalidations))]
          (swap! store assoc-in [:asset-selector :visible-dropdown] nil)
          (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
          (is (true? (first-active?))
              "closing the selector does not invalidate the in-flight catalog request")
          (swap! store assoc-in [:asset-selector :visible-dropdown] :asset-selector)
          (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
          (is (true? (first-active?))
              "reopening the same recent catalog keeps its original request active")
          (is (= 1 (count @revalidations))
              "open, repeat, close, and reopen within the cooldown issue one request")
          (swap! store assoc-in [:asset-selector :loaded-at-ms] 2)
          (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
          (is (false? (first-active?))
              "a newer catalog supersedes the old response")
          (is (= 2 (count @revalidations))
              "a new catalog version is revalidated even with the same expiry fingerprint")))
      (is (empty? @seeded) "a known live quote needs no seed, and the elapsed outcome never gets one")
      (is (= 2 (count @revalidations)) "refresh is targeted and bounded per catalog version")
      (is (= {:bid "0.40" :ask "0.60"}
             (select-keys (get-in @store [:asset-selector :market-by-key "outcome:80805" :outcome-sides 0]) [:bid :ask])))
      (finally
        (reset! active-ctx/active-asset-ctx-state original-active-ctx)
        (outcome-bbo/reset-runtime!)))))

(deftest post-catalog-resync-drops-held-streams-for-an-elapsed-active-outcome-side-test
  (let [now 1900000000000
        elapsed {:key "outcome:80829" :coin "#808290" :market-type :outcome
                 :expiry-ms now :outcome-clock {:kind :settles :at-ms now}
                 :outcome-sides [{:coin "#808290" :side-index 0}
                                 {:coin "#808291" :side-index 1}]}
        selected (assoc elapsed :coin "#808291" :outcome-side-index 1)
        store (atom {:active-market selected
                     :asset-selector {:phase :full :visible-dropdown nil :markets [elapsed]
                                      :market-by-key {(:key elapsed) elapsed}}})
        sent (atom [])
        original-active-ctx @active-ctx/active-asset-ctx-state]
    (reset! active-ctx/active-asset-ctx-state
            {:subscriptions #{"#808291"}
             :owners-by-coin {"#808291" #{:asset-selector}}
             :coins-by-owner {:asset-selector #{"#808291"}}
             :contexts {}})
    (outcome-bbo/reset-runtime!)
    (try
      (with-redefs [platform/now-ms (constantly now)
                    api/request-l2-book-snapshot! (fn [_ _] (js/Promise.resolve nil))
                    ws-client/send-message! (fn [message] (swap! sent conj message) true)]
        (outcome-bbo/register-hooks! {:store store})
        (outcome-bbo/sync-subscriptions! ["#808290"] @store)
        (reset! sent [])
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store))
      (is (= [{:method "unsubscribe" :subscription {:type "activeAssetCtx" :coin "#808291"}}
              {:method "unsubscribe" :subscription {:type "bbo" :coin "#808290"}}]
             @sent)
          "a stale selected side cannot retain its old context or its event book after a catalog resync")
      (finally
        (reset! active-ctx/active-asset-ctx-state original-active-ctx)
        (outcome-bbo/reset-runtime!)))))

(deftest active-price-ticket-deadline-unsubscribes-bbo-after-the-selector-closes-test
  (let [now* (atom 1900000000000)
        settles-at-ms (+ @now* 6000)
        market {:key "outcome:80829" :coin "#808290" :market-type :outcome
                :outcome-template :binary-price
                :outcome-clock {:kind :settles :at-ms settles-at-ms}
                :outcome-sides [{:coin "#808290" :side-index 0 :bid "0.40" :ask "0.60"}
                                {:coin "#808291" :side-index 1 :bid "0.40" :ask "0.60"}]}
        store (atom {:active-asset "#808291"
                     :active-market (assoc market :coin "#808291" :outcome-side-index 1)
                     :asset-selector {:phase :full :visible-dropdown :asset-selector :markets [market]
                                      :market-by-key {(:key market) market}}})
        sent (atom []) scheduled (atom []) cleared (atom [])
        orderbook-unsubscribes (atom []) trades-unsubscribes (atom []) ctx-unsubscribes (atom [])
        cleared-candle-owners (atom [])
        original-active-ctx @active-ctx/active-asset-ctx-state
        original-candle-state @candles/candle-state]
    (reset! active-ctx/active-asset-ctx-state {:subscriptions #{} :owners-by-coin {}
                                                :coins-by-owner {} :contexts {}})
    (reset! candles/candle-state {:subscriptions #{}
                                  :owners-by-sub {}
                                  :sub-by-owner {:active-chart ["#808291" "1d"]}})
    (outcome-bbo/reset-runtime!)
    (try
      (with-redefs [platform/now-ms #(deref now*)
                    platform/set-timeout! (fn [callback delay-ms]
                                            (let [timer-id (str "deadline-" (count @scheduled))]
                                              (swap! scheduled conj {:id timer-id
                                                                     :callback callback
                                                                     :delay-ms delay-ms})
                                              timer-id))
                    platform/clear-timeout! #(swap! cleared conj %)
                    orderbook/get-subscriptions (fn [] {"#808290" {} "#808291" {}})
                    websocket-adapters/unsubscribe-orderbook (fn [store* coin]
                                                               (swap! orderbook-unsubscribes conj [store* coin]))
                    websocket-adapters/unsubscribe-trades (fn [coin]
                                                            (swap! trades-unsubscribes conj coin))
                    active-ctx/unsubscribe-active-asset-ctx! (fn
                                                               ([coin] (swap! ctx-unsubscribes conj [coin]))
                                                               ([coin owner] (swap! ctx-unsubscribes conj [coin owner])))
                    candles/clear-owner-subscription! (fn
                                                        ([] (swap! cleared-candle-owners conj :active-chart))
                                                        ([owner] (swap! cleared-candle-owners conj owner)))
                    ws-client/send-message! (fn [message] (swap! sent conj message) true)]
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
        (is (= [6000] (mapv :delay-ms @scheduled)))
        (reset! sent [])
        (reset! cleared [])
        (swap! store assoc-in [:asset-selector :visible-dropdown] nil)
        (effect-adapters/sync-asset-selector-active-ctx-subscriptions nil store)
        (is (empty? @cleared)
            "closing the selector must not cancel the open ticket's expiry deadline")
        (reset! orderbook-unsubscribes [])
        (reset! trades-unsubscribes [])
        (reset! ctx-unsubscribes [])
        (reset! cleared-candle-owners [])
        (reset! now* settles-at-ms)
        ((:callback (first @scheduled)))
        (is (some #{ {:method "unsubscribe" :subscription {:type "bbo" :coin "#808290"}}}
                  @sent)
            "the timer removes an elapsed active event book without another user action")
        (is (= [[store "#808290"] [store "#808291"]] @orderbook-unsubscribes))
        (is (= ["#808290" "#808291"] @trades-unsubscribes))
        (is (= #{["#808290"] ["#808291"]}
               (set (filter #(= 1 (count %)) @ctx-unsubscribes))))
        (is (= [:active-chart] @cleared-candle-owners))
        (let [resubscribes (atom [])]
          (is (empty? (websocket-adapters/sync-active-outcome-market-side-streams!
                       store
                       {:subscribe-orderbook-fn (fn [_ coin] (swap! resubscribes conj [:book coin]))
                        :subscribe-trades-fn (fn [coin] (swap! resubscribes conj [:trades coin]))
                        :subscribe-active-asset-ctx-fn (fn [coin] (swap! resubscribes conj [:ctx coin]))})))
          (is (empty? @resubscribes)
              "a later sync cannot reattach the elapsed side streams")))
      (finally
        (reset! active-ctx/active-asset-ctx-state original-active-ctx)
        (reset! candles/candle-state original-candle-state)
        (outcome-bbo/reset-runtime!)))))

(deftest expiry-tears-down-only-the-elapsed-question-option-side-streams-test
  (let [now 1900000000000
        market {:key "question:808" :coin "#808290" :market-type :outcome
                :outcome-kind :question :outcome-template :binary-price
                :outcome-subscription-coins ["#808290" "#808291" "#808050" "#808051"]
                :question-options [{:clock {:kind :settles :at-ms now}
                                    :sides [{:coin "#808290" :side-index 0}
                                            {:coin "#808291" :side-index 1}]}
                                   {:clock {:kind :settles :at-ms (+ now 6000)}
                                    :sides [{:coin "#808050" :side-index 0}
                                            {:coin "#808051" :side-index 1}]}]}
        store (atom {:active-asset "#808290" :active-market market})
        orderbook-unsubscribes (atom []) trades-unsubscribes (atom []) ctx-unsubscribes (atom [])]
    (with-redefs [platform/now-ms (constantly now)
                  orderbook/get-subscriptions (fn [] {"#808290" {} "#808291" {}
                                                       "#808050" {} "#808051" {}})]
      (is (= ["#808290" "#808291"]
             (websocket-adapters/unsubscribe-expired-active-outcome-market-side-streams!
              store
              {:unsubscribe-orderbook-fn (fn [_ coin] (swap! orderbook-unsubscribes conj coin))
               :unsubscribe-trades-fn #(swap! trades-unsubscribes conj %)
               :unsubscribe-active-asset-ctx-fn #(swap! ctx-unsubscribes conj %)
               :clear-candle-subscription-fn (fn [& _] nil)})))
      (is (= ["#808290" "#808291"] @orderbook-unsubscribes))
      (is (= ["#808290" "#808291"] @trades-unsubscribes))
      (is (= ["#808290" "#808291"] @ctx-unsubscribes)))))
