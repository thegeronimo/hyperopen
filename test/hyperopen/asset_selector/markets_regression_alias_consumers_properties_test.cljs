(ns hyperopen.asset-selector.markets-regression-alias-consumers-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.market :as market-endpoints]
            [hyperopen.asset-selector.actions :as asset-actions]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.views.active-asset.vm :as active-asset-vm]
            [hyperopen.websocket.subscriptions-runtime :as subscriptions-runtime]))

(def ^:private token-gen
  (gen/fmap #(apply str "T" %)
            (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 3 5)))

(defn- run-property
  [n property]
  (let [result (tc/quick-check n property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private spot-id-offset 100)

(def ^:private spot-scenario-gen
  (gen/bind
   (gen/fmap vec (gen/set token-gen {:min-elements 1 :max-elements 5}))
   (fn [tokens]
     (gen/fmap (fn [[pick lower? numeric? perp-shadow?]]
                 {:tokens tokens
                  :pick (mod pick (count tokens))
                  :lower? lower?
                  :numeric? numeric?
                  :perp-shadow? perp-shadow?})
               (gen/tuple gen/nat gen/boolean gen/boolean gen/boolean)))))

(defn- spot-meta-for
  [tokens]
  {:tokens (vec (cons {:index 0 :name "USDC" :szDecimals 2}
                      (map-indexed (fn [i token] {:index (inc i) :name token :szDecimals 2})
                                   tokens)))
   :universe (vec (map-indexed (fn [i _]
                                 {:name (str "@" (+ spot-id-offset i))
                                  :index i
                                  :tokens [(inc i) 0]})
                               tokens))})

(defn- spot-ctxs-for
  [tokens]
  (vec (repeat (count tokens) {:markPx "1.5" :prevDayPx "1.0" :dayNtlVlm "10"})))

(defn- scenario-catalog
  [{:keys [tokens perp-shadow? pick]}]
  (let [built (markets/build-spot-markets (spot-meta-for tokens) (spot-ctxs-for tokens))
        number (str (+ spot-id-offset pick))]
    (cond-> (into {} (map (juxt :key identity)) built)
      perp-shadow? (assoc (str "perp:" number)
                          {:key (str "perp:" number) :coin number :symbol (str number "-USDC")
                           :base number :market-type :perp}))))

(defn- alias-coin
  [{:keys [tokens pick lower? numeric?]}]
  (if numeric?
    (str (+ spot-id-offset pick))
    (let [token (nth tokens pick)]
      (if lower? (str/lower-case token) token))))

(defn- picked-spot-coin
  [{:keys [pick]}]
  (str "@" (+ spot-id-offset pick)))

(defn- effect-coins
  [effects effect-id]
  (keep (fn [[id coin]] (when (= id effect-id) coin)) effects))

(defn- saved-value
  [effects path]
  (some (fn [[id path-values]]
          (when (= id :effects/save-many)
            (some (fn [[p v]] (when (= p path) v)) path-values)))
        effects))

(deftest selecting-a-spot-alias-saves-and-subscribes-the-canonical-pair-coin-property-test
  (run-property
   150
   (prop/for-all [scenario spot-scenario-gen
                  as-map? gen/boolean
                  phase (gen/elements [:full :bootstrap nil])]
     (let [market-by-key (scenario-catalog scenario)
           alias (alias-coin scenario)
           expected (picked-spot-coin scenario)
           effects (asset-actions/select-asset
                    {:active-asset "BTC"
                     :asset-selector {:phase phase :market-by-key market-by-key}}
                    (if as-map? {:coin alias} alias))]
       (and (= expected (saved-value effects [:active-asset]))
            (= expected (saved-value effects [:selected-asset]))
            (= expected (:coin (saved-value effects [:active-market])))
            (= [expected] (effect-coins effects :effects/subscribe-active-asset))
            (= [expected] (effect-coins effects :effects/subscribe-orderbook))
            (= [expected] (effect-coins effects :effects/subscribe-trades)))))))

(deftest subscribing-a-spot-alias-persists-and-subscribes-the-canonical-pair-coin-property-test
  (run-property
   150
   (prop/for-all [scenario spot-scenario-gen]
     (let [market-by-key (scenario-catalog scenario)
           expected (picked-spot-coin scenario)
           store (atom {:active-asset "BTC"
                        :asset-selector {:market-by-key market-by-key}})
           persisted (atom [])
           subscribed (atom [])
           fetched (atom [])]
       (subscriptions-runtime/subscribe-active-asset!
        {:store store
         :coin (alias-coin scenario)
         :log-fn (fn [& _] nil)
         :resolve-market-by-coin-fn markets/resolve-or-infer-market-by-coin
         :persist-active-asset! #(swap! persisted conj %)
         :persist-active-market-display! (fn [_] nil)
         :subscribe-active-asset-ctx! #(swap! subscribed conj %)
         :sync-candle-subscription! (fn [coin & _] (swap! fetched conj coin))
         :clear-candle-subscription! (fn [_] nil)
         :fetch-candle-snapshot! (fn [_] nil)})
       (and (= [expected] @persisted)
            (= [expected] @subscribed)
            (= expected (:active-asset @store))
            (= expected (:selected-asset @store))
            (= expected (:coin (:active-market @store))))))))

(deftest active-asset-view-resolves-a-spot-alias-to-its-catalog-market-property-test
  (run-property
   150
   (prop/for-all [scenario spot-scenario-gen
                  stale-projection? gen/boolean]
     (let [market-by-key (scenario-catalog scenario)
           expected (get market-by-key (str "spot:" (picked-spot-coin scenario)))
           state (cond-> {:asset-selector {:market-by-key market-by-key}}
                   stale-projection? (assoc :active-market
                                            {:key "perp:ZZZZZZZZ" :coin "ZZZZZZZZ"
                                             :symbol "ZZZZZZZZ-USDC" :base "ZZZZZZZZ"
                                             :market-type :perp}))]
       (= (:key expected)
          (:key (active-asset-vm/resolve-active-market state (alias-coin scenario))))))))

(deftest market-state-active-market-resolves-a-spot-alias-property-test
  (run-property
   150
   (prop/for-all [{:keys [tokens] :as scenario} spot-scenario-gen
                  phase (gen/elements [:full :bootstrap])]
     (let [state (market-endpoints/build-market-state (constantly 1)
                                                      (alias-coin scenario)
                                                      phase
                                                      []
                                                      (spot-meta-for tokens)
                                                      (spot-ctxs-for tokens)
                                                      [])]
       (= (str "spot:" (picked-spot-coin scenario))
          (:key (:active-market state)))))))
