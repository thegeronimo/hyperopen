(ns hyperopen.active-asset.funding-market-inference-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.actions :as asset-actions]
            [hyperopen.asset-selector.markets-cache :as markets-cache]
            [hyperopen.runtime.collaborators.asset-selector :as asset-selector-collaborators]
            [hyperopen.runtime.effect-adapters.asset-selector :as asset-selector-adapters]
            [hyperopen.runtime.effect-adapters.websocket :as websocket-adapters]
            [hyperopen.schema.runtime-registration-catalog :as registration-catalog]))

(def ^:private dexes
  ["xyz" "hyna" "flx"])

(def ^:private dex-gen
  (gen/elements dexes))

(def ^:private base-gen
  (gen/elements ["GOLD" "SOL" "BRENTOIL" "TSLA"]))

(def ^:private decoy-base-gen
  (gen/elements ["ETH" "DOGE" "AVAX"]))

(def ^:private prior-market
  {:key "perp:BTC"
   :coin "BTC"
   :symbol "BTC-USDC"
   :base "BTC"
   :market-type :perp})

(defn- namespaced-market
  [dex base]
  {:key (str "perp:" dex ":" base)
   :coin (str dex ":" base)
   :symbol (str base "-USDC")
   :base base
   :dex dex
   :market-type :perp})

(defn- market-by-key
  [markets]
  (into {} (map (juxt :key identity)) markets))

(def ^:private uncatalogued-world-gen
  (gen/let [dex dex-gen
            base base-gen
            other-dex-decoy-bases (gen/vector decoy-base-gen 0 2)
            include-prior-market? gen/boolean]
    (let [other-dexes (remove #{dex} dexes)
          decoys (cond-> (mapv namespaced-market other-dexes other-dex-decoy-bases)
                   include-prior-market? (conj prior-market))]
      {:dex dex
       :base base
       :coin (str dex ":" base)
       :decoys decoys})))

(def ^:private cached-world-gen
  (gen/let [world uncatalogued-world-gen
            extra-base decoy-base-gen]
    (let [other-dex (first (remove #{(:dex world)} dexes))]
      (update world :decoys conj (namespaced-market other-dex (str extra-base "X"))))))

(defn- inferred-identity
  [market]
  (select-keys market [:coin :dex :base :market-type]))

(defn- expected-identity
  [{:keys [coin dex base]}]
  {:coin coin :dex dex :base base :market-type :perp})

(defn- saved-path-values
  [effects]
  (into {}
        (mapcat (fn [[effect-id path-values]]
                  (when (= :effects/save-many effect-id)
                    path-values)))
        effects))

(def ^:private select-world-gen
  (gen/let [world uncatalogued-world-gen
            catalogued? gen/boolean
            input-form (gen/elements [:coin-string :coin-map])
            phase (gen/elements [:bootstrap :full])]
    (assoc world
           :catalogued? catalogued?
           :input-form input-form
           :phase phase)))

(deftest select-asset-saves-inferred-active-market-for-uncatalogued-namespaced-coin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [dex base coin decoys catalogued? input-form phase] :as world} select-world-gen]
                  (let [catalogued-market (assoc (namespaced-market dex base) :szDecimals 3 :maxLeverage 7)
                        markets (cond-> decoys catalogued? (conj catalogued-market))
                        state {:asset-selector {:market-by-key (market-by-key markets)
                                                :phase phase}
                               :active-asset "BTC"
                               :active-market prior-market}
                        input (case input-form
                                :coin-string coin
                                :coin-map {:coin coin})
                        effects (asset-actions/select-asset state input)
                        saved (saved-path-values effects)
                        active-market (get saved [:active-market])]
                    (and (= coin (get saved [:active-asset]))
                         (some #{[:effects/subscribe-active-asset coin]} effects)
                         (= (expected-identity world) (inferred-identity active-market))
                         (= (str base "-USDC") (:symbol active-market))
                         (= catalogued? (= catalogued-market active-market))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest subscribe-active-asset-default-resolver-replaces-prior-market-with-inferred-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [coin decoys] :as world} uncatalogued-world-gen]
                  (let [store (atom {:asset-selector {:market-by-key (market-by-key decoys)}
                                     :active-asset "BTC"
                                     :active-market prior-market})
                        displayed (atom [])
                        ctx-coins (atom [])]
                    (websocket-adapters/subscribe-active-asset
                     store
                     coin
                     {:log-fn (fn [& _] nil)
                      :persist-active-market-display-fn #(swap! displayed conj %)
                      :subscribe-active-asset-ctx-fn #(swap! ctx-coins conj %)
                      :sync-candle-subscription-fn (fn [& _] nil)
                      :clear-candle-subscription-fn (fn [& _] nil)
                      :fetch-candle-snapshot-fn (fn [& _] nil)})
                    (and (= coin (:active-asset @store))
                         (= (expected-identity world) (inferred-identity (:active-market @store)))
                         (= [(expected-identity world)] (mapv inferred-identity @displayed))
                         (= [coin] @ctx-coins)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- restore-synchronously
  ([store]
   (restore-synchronously store {}))
  ([store {:keys [load-cache-fn resolve-market-by-coin-fn]}]
   (swap! store
          markets-cache/restore-asset-selector-markets-cache-state
          (load-cache-fn)
          resolve-market-by-coin-fn)))

(deftest cache-restore-adapter-default-resolver-infers-active-market-missing-from-cache-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [coin decoys] :as world} cached-world-gen]
                  (let [store (atom {:active-asset coin
                                     :asset-selector {:markets []}})]
                    (with-redefs [markets-cache/restore-asset-selector-markets-cache! restore-synchronously]
                      (asset-selector-adapters/restore-asset-selector-markets-cache!
                       {:store store
                        :load-cache-fn (fn [] decoys)}))
                    (and (= decoys (get-in @store [:asset-selector :markets]))
                         (= coin (:active-asset @store))
                         (= (expected-identity world) (inferred-identity (:active-market @store)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- restored-store-promise
  [{:keys [coin decoys] :as world}]
  (let [store (atom {:active-asset coin
                     :asset-selector {:markets []}})
        restore (with-redefs [markets-cache/load-asset-selector-markets-cache (fn ([] decoys) ([_] decoys))]
                  (markets-cache/restore-asset-selector-markets-cache! store))]
    (.then restore (fn [_] {:world world :state @store}))))

(defn- restored-with-inferred-market?
  [{:keys [world state]}]
  (and (= (:decoys world) (get-in state [:asset-selector :markets]))
       (= (expected-identity world) (inferred-identity (:active-market state)))))

(deftest cache-restore-default-resolver-infers-active-market-missing-from-cache-property-test
  (async done
    (let [worlds (gen/sample cached-world-gen 100)]
      (-> (js/Promise.all (clj->js (mapv restored-store-promise worlds)))
          (.then (fn [outcomes]
                   (let [outcomes* (vec outcomes)
                         failures (remove restored-with-inferred-market? outcomes*)]
                     (is (= 100 (count outcomes*)))
                     (is (empty? failures) (pr-str (first failures))))))
          (.catch (fn [error]
                    (is (nil? error) (str error))))
          (.finally done)))))

(def ^:private draft-path
  [:funding-ui :hypothetical-position-by-coin])

(defn- apply-save-effects
  [state effects]
  (reduce (fn [state* [effect-id path value]]
            (if (= :effects/save effect-id)
              (assoc-in state* path value)
              state*))
          state
          effects))

(defn- registered-action-handler
  [action-id]
  (let [handler-key (some (fn [[id handler-key]]
                            (when (= action-id id)
                              handler-key))
                          (registration-catalog/action-binding-rows))]
    (get (asset-selector-collaborators/action-deps) handler-key)))

(deftest registered-enter-and-reset-actions-add-then-remove-one-draft-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [coin (gen/elements ["BTC" "ETH" "xyz:GOLD" "hyna:SOL"])
                               mark (gen/fmap #(/ % 100) (gen/choose 1 1000000))
                               size (gen/choose 1 500)
                               short? gen/boolean]
                  (let [enter (registered-action-handler :actions/enter-funding-hypothetical-position)
                        reset (registered-action-handler :actions/reset-funding-hypothetical-position)
                        state (assoc-in {} draft-path {"DOGE" {:size-input "5"}})
                        entry {:size-input (str (when short? "-") size)}]
                    (and (fn? enter)
                         (fn? reset)
                         (let [entered (apply-save-effects state (enter state coin mark entry))
                               restored (apply-save-effects entered (reset entered coin))]
                           (and (= 2 (count (get-in entered draft-path)))
                                (= {:size-input "5"} (get-in entered (conj draft-path "DOGE")))
                                (= state restored)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
