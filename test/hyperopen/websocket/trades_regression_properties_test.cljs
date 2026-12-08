(ns hyperopen.websocket.trades-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.runtime.action-adapters.websocket :as action-adapters]
            [hyperopen.runtime.api-effects :as runtime-api-effects]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.runtime.effect-adapters.asset-selector :as asset-adapters]
            [hyperopen.runtime.effect-adapters.websocket :as ws-adapters]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.websocket.active-asset-ctx :as active-ctx]
            [hyperopen.websocket.client :as ws-client]
            [hyperopen.websocket.outcome-bbo :as outcome-bbo]
            [hyperopen.websocket.trades :as trades]))

(def ^:private symbol-pool
  ["#10" "#11" "#1620" "BTC" "xyz:GOLD" "@107" nil])

(def ^:private trade-op-gen
  (gen/tuple (gen/frequency [[4 (gen/return :subscribe)]
                             [1 (gen/return :unsubscribe)]])
             (gen/elements symbol-pool)))

(defn- run-trade-ops! [ops]
  (let [original-state @trades/trades-state
        sent (atom [])]
    (try
      (reset! trades/trades-state {:subscriptions #{} :trades [] :trades-by-coin {}})
      (with-redefs [ws-client/send-message! (fn [message]
                                              (swap! sent conj message)
                                              true)]
        (doseq [[op symbol] ops]
          (case op
            :subscribe (trades/subscribe-trades! symbol)
            :unsubscribe (trades/unsubscribe-trades! symbol))))
      {:sent @sent
       :subscriptions (:subscriptions @trades/trades-state)}
      (finally
        (reset! trades/trades-state original-state)))))

(defn- reference-trade-subscriptions [ops]
  (reduce (fn [{:keys [active] :as acc} [op symbol]]
            (cond
              (nil? symbol) acc
              (and (= :subscribe op) (not (contains? active symbol)))
              (-> acc
                  (update :active conj symbol)
                  (update :subscribe-coins conj symbol))
              (= :unsubscribe op) (update acc :active disj symbol)
              :else acc))
          {:active #{} :subscribe-coins []}
          ops))

(deftest trade-subscribe-messages-are-sent-once-per-inactive-symbol-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ops (gen/vector trade-op-gen 0 25)]
                  (let [{:keys [sent subscriptions]} (run-trade-ops! ops)
                        {:keys [active subscribe-coins]} (reference-trade-subscriptions ops)
                        subscribe-messages (filterv #(= "subscribe" (:method %)) sent)]
                    (and (= subscribe-coins (mapv #(get-in % [:subscription :coin]) subscribe-messages))
                         (every? #(= "trades" (get-in % [:subscription :type])) subscribe-messages)
                         (= active subscriptions)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- binary-outcome-side-aliases [outcome-id side-coins]
  (let [alias-for (fn [side-index]
                    {:outcome-id outcome-id
                     :side-index side-index
                     :sibling-coins side-coins})]
    (into {(str "outcome:" outcome-id) (alias-for 0)}
          (map-indexed (fn [side-index coin] [coin (alias-for side-index)]))
          side-coins)))

(def ^:private outcome-market-gen
  (gen/fmap (fn [[outcome-id side-count with-aliases?]]
              (let [side-coins (mapv #(str "#" (+ (* 10 outcome-id) %)) (range side-count))]
                {:side-coins side-coins
                 :market (cond-> {:key (str "outcome:" outcome-id)
                                  :coin (str "outcome:" outcome-id)
                                  :market-type :outcome
                                  :outcome-sides (mapv (fn [idx coin] {:side-index idx :coin coin})
                                                       (range)
                                                       side-coins)}
                           with-aliases?
                           (assoc :outcome-side-aliases
                                  (binary-outcome-side-aliases outcome-id side-coins)))}))
            (gen/tuple (gen/choose 0 800) (gen/choose 1 3) gen/boolean)))

(def ^:private stale-active-market-gen
  (gen/one-of [(gen/return {:key "perp:BTC" :coin "BTC" :market-type :perp :base "BTC"})
               (gen/fmap (fn [outcome-id]
                           {:key (str "outcome:" outcome-id)
                            :coin (str "outcome:" outcome-id)
                            :market-type :outcome
                            :outcome-sides [{:side-index 0 :coin (str "#" (* 10 outcome-id))}
                                            {:side-index 1 :coin (str "#" (inc (* 10 outcome-id)))}]})
                         (gen/choose 900 999))]))

(def ^:private market-placements
  [:active-market-only :catalog-only :stale-active-market])

(defn- outcome-state [market stale-market placement active-coin]
  (cond-> {:active-asset active-coin
           :asset-selector {:market-by-key {}}}
    (= :active-market-only placement)
    (assoc :active-market market)

    (not= :active-market-only placement)
    (assoc-in [:asset-selector :market-by-key (:key market)] market)

    (= :stale-active-market placement)
    (assoc :active-market stale-market)))

(def ^:private outcome-state-gen
  (gen/bind
   (gen/tuple outcome-market-gen
              (gen/elements market-placements)
              stale-active-market-gen)
   (fn [[{:keys [market side-coins]} placement stale-market]]
     (gen/fmap (fn [active-coin]
                 {:side-coins side-coins
                  :active-coin active-coin
                  :market market
                  :stale-market stale-market
                  :state (outcome-state market stale-market placement active-coin)})
               (gen/elements (conj side-coins (:coin market)))))))

(def ^:private plain-market-state-gen
  (gen/elements
   [{:active-asset "BTC"
     :active-market {:key "perp:BTC" :coin "BTC" :market-type :perp :base "BTC"}
     :asset-selector {:market-by-key {}}}
    {:active-asset "ETH"
     :asset-selector {:market-by-key {"perp:ETH" {:key "perp:ETH" :coin "ETH" :market-type :perp}}}}
    {:active-asset "@107"
     :asset-selector {:market-by-key {"spot:@107" {:key "spot:@107" :coin "@107" :market-type :spot
                                                   :base "AAPL" :quote "USDC"}}}}
    {:active-asset nil
     :asset-selector {:market-by-key {}}}]))

(defn- capture-side-stream-calls! [run!]
  (let [calls (atom {:orderbook [] :trades [] :active-ctx []})]
    (with-redefs [ws-adapters/subscribe-orderbook (fn [_store coin]
                                                    (swap! calls update :orderbook conj coin))
                  ws-adapters/subscribe-trades (fn [coin]
                                                 (swap! calls update :trades conj coin))
                  active-ctx/subscribe-active-asset-ctx! (fn
                                                           ([coin]
                                                            (swap! calls update :active-ctx conj coin))
                                                           ([coin _]
                                                            (swap! calls update :active-ctx conj coin)))
                  effect-adapters/sync-asset-selector-active-ctx-subscriptions (fn [& _] nil)
                  asset-adapters/correct-unresolved-active-asset! (fn [& _] nil)
                  outcome-bbo/restore-known-tops! (fn [& _] nil)]
      (let [returned (run!)]
        (assoc @calls :returned returned)))))

(defn- every-stream-followed-each-coin-once? [calls coins]
  (and (= coins (:orderbook calls))
       (= coins (:trades calls))
       (= coins (:active-ctx calls))))

(deftest outcome-side-streams-follow-every-side-coin-wherever-the-market-resolves-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state side-coins]} outcome-state-gen]
                  (let [store (atom state)
                        calls (capture-side-stream-calls!
                               #(ws-adapters/sync-active-outcome-market-side-streams! store))]
                    (and (= side-coins (vec (:returned calls)))
                         (every-stream-followed-each-coin-once? calls side-coins)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest outcome-side-streams-stay-idle-for-non-outcome-markets-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [state plain-market-state-gen]
                  (let [store (atom state)
                        calls (capture-side-stream-calls!
                               #(ws-adapters/sync-active-outcome-market-side-streams! store))]
                    (and (empty? (:returned calls))
                         (every-stream-followed-each-coin-once? calls [])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- followed-stream-coins [effects]
  (into {}
        (map (fn [effect-id]
               [effect-id (vec (keep (fn [[id coin]] (when (= effect-id id) coin)) effects))]))
        [:effects/subscribe-orderbook :effects/subscribe-trades]))

(deftest subscribing-to-an-outcome-asset-follows-the-same-book-wherever-the-market-resolves-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market stale-market side-coins active-coin]} outcome-state-gen]
                  (let [followed-by-placement
                        (mapv (fn [placement]
                                (followed-stream-coins
                                 (action-adapters/subscribe-to-asset
                                  (outcome-state market stale-market placement active-coin)
                                  active-coin)))
                              market-placements)]
                    (and (apply = followed-by-placement)
                         (or (not (some #{active-coin} side-coins))
                             (= {:effects/subscribe-orderbook [active-coin]
                                 :effects/subscribe-trades [active-coin]}
                                (first followed-by-placement)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- question-option [outcome-id]
  {:label (str "Option " outcome-id)
   :outcome-id outcome-id
   :sides [{:coin (str "#" (* 10 outcome-id)) :side-index 0}
           {:coin (str "#" (inc (* 10 outcome-id))) :side-index 1}]})

(defn- question-market [question-id options selected-option]
  (let [question-key (str "question:" question-id)]
    {:key question-key
     :coin (get-in selected-option [:sides 0 :coin])
     :market-type :outcome
     :outcome-kind :question
     :question-id question-id
     :question-options options
     :outcome-sides (:sides selected-option)
     :outcome-side-aliases (#'markets/question-side-aliases question-key options)
     :outcome-subscription-coins (vec (mapcat #(map :coin (:sides %)) options))}))

(defn- question-coin-books [question-id options selected-option]
  (merge {(str "question:" question-id) (get-in selected-option [:sides 0 :coin])}
         (into {}
               (map (fn [{:keys [outcome-id sides]}]
                      [(str "outcome:" outcome-id) (get-in sides [0 :coin])]))
               options)
         (into {}
               (comp (mapcat :sides) (map (fn [{:keys [coin]}] [coin coin])))
               options)))

(def ^:private question-market-case-gen
  (gen/bind
   (gen/tuple (gen/choose 1 60)
              (gen/vector-distinct (gen/choose 0 89) {:min-elements 1 :max-elements 4}))
   (fn [[question-id outcome-ids]]
     (let [options (mapv question-option outcome-ids)]
       (gen/bind (gen/elements options)
                 (fn [selected-option]
                   (let [books (question-coin-books question-id options selected-option)]
                     (gen/fmap (fn [[active-coin stale-market]]
                                 {:market (question-market question-id options selected-option)
                                  :stale-market stale-market
                                  :active-coin active-coin
                                  :expected-book (get books active-coin)})
                               (gen/tuple (gen/elements (sort (keys books)))
                                          stale-active-market-gen)))))))))

(deftest subscribing-to-a-question-market-coin-follows-its-option-book-wherever-the-market-resolves-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market stale-market active-coin expected-book]} question-market-case-gen]
                  (every? (fn [placement]
                            (= {:effects/subscribe-orderbook [expected-book]
                                :effects/subscribe-trades [expected-book]}
                               (followed-stream-coins
                                (action-adapters/subscribe-to-asset
                                 (outcome-state market stale-market placement active-coin)
                                 active-coin))))
                          market-placements)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-catalog-success-callback! [deps store]
  ((:after-asset-selector-success! deps) store :full {}))

(deftest catalog-load-resyncs-outcome-side-streams-in-the-effect-adapter-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [state side-coins]} outcome-state-gen
                               plain-state plain-market-state-gen
                               outcome? gen/boolean]
                  (let [store (atom (if outcome? state plain-state))
                        deps (effect-adapters/asset-selector-markets-effect-deps store {:phase :full})
                        calls (capture-side-stream-calls!
                               #(run-catalog-success-callback! deps store))]
                    (every-stream-followed-each-coin-once? calls (if outcome? side-coins [])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- startup-catalog-deps []
  (let [captured (atom nil)]
    (with-redefs [runtime-api-effects/fetch-asset-selector-markets! (fn [deps]
                                                                      (reset! captured deps)
                                                                      nil)]
      ((:fetch-asset-selector-markets! (collaborators/startup-base-deps {}))
       (atom {})
       {:phase :full}))
    @captured))

(deftest catalog-load-resyncs-outcome-side-streams-at-startup-property-test
  (let [deps (startup-catalog-deps)
        result (tc/quick-check
                120
                (prop/for-all [{:keys [state side-coins]} outcome-state-gen
                               plain-state plain-market-state-gen
                               outcome? gen/boolean]
                  (let [store (atom (if outcome? state plain-state))
                        calls (capture-side-stream-calls!
                               #(run-catalog-success-callback! deps store))]
                    (every-stream-followed-each-coin-once? calls (if outcome? side-coins [])))))]
    (is (fn? (:after-asset-selector-success! deps)))
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
