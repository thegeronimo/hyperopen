(ns hyperopen.asset-selector.active-market-cache-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.active-market-cache :as cache]
            [hyperopen.asset-selector.markets-cache :as markets-cache]
            [hyperopen.platform :as platform]
            [hyperopen.startup.restore :as startup-restore]
            [hyperopen.startup.watchers :as startup-watchers]
            [hyperopen.websocket.subscriptions-runtime :as subscriptions-runtime]))

(def ^:private normalize-deps
  {:normalize-display-text markets-cache/normalize-display-text
   :normalize-market-type markets-cache/normalize-market-type
   :parse-max-leverage markets-cache/parse-max-leverage
   :parse-market-index markets-cache/parse-market-index})

(def ^:private token-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-")) 1 8)))

(def ^:private padding-gen
  (gen/elements ["" " " "  " "\t"]))

(def ^:private padded-text-pair-gen
  (gen/fmap (fn [[left token right]] [(str left token right) token])
            (gen/tuple padding-gen token-gen padding-gen)))

(def ^:private optional-text-pair-gen
  (gen/one-of [padded-text-pair-gen
               (gen/fmap (fn [blank] [blank nil]) (gen/elements ["" " " "   "]))
               (gen/return [nil nil])]))

(def ^:private market-type-pair-gen
  (gen/elements [[:perp :perp]
                 [:spot :spot]
                 ["perp" :perp]
                 [" SPOT " :spot]
                 ["Perp" :perp]
                 ["garbage" nil]
                 [nil nil]
                 [:bogus nil]
                 [7 nil]]))

(def ^:private leverage-pair-gen
  (gen/one-of [(gen/fmap (fn [n] [n n]) (gen/choose 1 100))
               (gen/fmap (fn [n] [(str " " n " ") n]) (gen/choose 1 100))
               (gen/elements [["garbage" nil] [nil nil] [:x nil]])]))

(def ^:private display-fields
  [:coin :key :symbol :base :quote :dex :market-type :maxLeverage])

(defn- present-entries
  [entries]
  (into {} (remove (comp nil? second)) entries))

(def ^:private market-case-gen
  (gen/fmap
   (fn [pairs]
     {:market (present-entries (map (fn [field [raw _]] [field raw]) display-fields pairs))
      :expected (present-entries (map (fn [field [_ clean]] [field clean]) display-fields pairs))})
   (gen/tuple padded-text-pair-gen
              optional-text-pair-gen
              optional-text-pair-gen
              optional-text-pair-gen
              optional-text-pair-gen
              optional-text-pair-gen
              market-type-pair-gen
              leverage-pair-gen)))

(defn- with-memory-storage
  [f]
  (let [storage (atom {})]
    (with-redefs [platform/local-storage-get (fn [k] (get @storage k))
                  platform/local-storage-set! (fn [k v] (swap! storage assoc k v))]
      (f storage))))

(defn- persist!
  [market]
  (cache/persist-active-market-display! market normalize-deps))

(defn- load-cached
  [coin]
  (cache/load-active-market-display coin normalize-deps))

(defn- restore-into-fresh-store!
  []
  (let [store (atom {:active-asset nil :selected-asset nil :active-market nil})]
    (startup-restore/restore-active-asset!
     store
     {:connected?-fn (constantly false)
      :dispatch! (fn [& _] nil)
      :load-active-market-display-fn load-cached
      :search ""})
    @store))

(deftest persisted-active-market-loads-back-as-its-clean-display-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market expected]} market-case-gen]
                  (with-memory-storage
                    (fn [_]
                      (persist! market)
                      (= expected (load-cached (:coin expected)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest cached-active-market-is-ignored-for-a-different-active-asset-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market expected]} market-case-gen
                               other token-gen]
                  (with-memory-storage
                    (fn [_]
                      (persist! market)
                      (or (= other (:coin expected))
                          (nil? (load-cached other)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-active-market-display-is-idempotent-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market]} market-case-gen]
                  (let [once (cache/normalize-active-market-display market normalize-deps)]
                    (= once (cache/normalize-active-market-display once normalize-deps)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest market-without-a-usable-coin-persists-nothing-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [market]} market-case-gen
                               bad-coin (gen/elements ["" " " "   " nil])]
                  (with-memory-storage
                    (fn [storage]
                      (let [market* (assoc market :coin bad-coin)]
                        (persist! market*)
                        (and (nil? (cache/normalize-active-market-display market* normalize-deps))
                             (empty? @storage)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest corrupt-cached-json-loads-as-nil-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [coin token-gen
                               junk (gen/elements ["{" "not json" "[1,2" "{\"coin\":" "}}"])]
                  (with-memory-storage
                    (fn [storage]
                      (swap! storage assoc "active-market-display" junk)
                      (nil? (load-cached coin))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest startup-restore-shows-the-cached-market-only-for-the-restored-asset-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [market expected]} market-case-gen
                               other token-gen]
                  (let [coin (:coin expected)
                        restored-same (with-memory-storage
                                        (fn [_]
                                          (persist! market)
                                          (platform/local-storage-set! "active-asset" coin)
                                          (restore-into-fresh-store!)))
                        restored-other (with-memory-storage
                                         (fn [_]
                                           (persist! market)
                                           (platform/local-storage-set! "active-asset" other)
                                           (restore-into-fresh-store!)))]
                    (and (= coin (:active-asset restored-same))
                         (= expected (:active-market restored-same))
                         (= other (:active-asset restored-other))
                         (or (= other coin)
                             (nil? (:active-market restored-other)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest active-market-watcher-caches-every-new-active-market-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [cases (gen/vector market-case-gen 1 4)]
                  (with-memory-storage
                    (fn [_]
                      (let [store (atom {:active-market nil})]
                        (startup-watchers/install-store-cache-watchers!
                         store
                         {:persist-active-market-display! persist!
                          :persist-asset-selector-markets-cache! (fn [& _] nil)
                          :schedule-cache-write! (fn [_] nil)})
                        (every? (fn [{:keys [market expected]}]
                                  (swap! store assoc :active-market market)
                                  (= expected (load-cached (:coin expected))))
                                cases))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- subscribe!
  [store coin]
  (subscriptions-runtime/subscribe-active-asset!
   {:store store
    :coin coin
    :log-fn (fn [& _] nil)
    :resolve-market-by-coin-fn (fn [market-by-key coin*]
                                 (some (fn [market] (when (= coin* (:coin market)) market))
                                       (vals market-by-key)))
    :persist-active-asset! (fn [_] nil)
    :persist-active-market-display! persist!
    :subscribe-active-asset-ctx! (fn [_] nil)
    :sync-candle-subscription! (fn [& _] nil)
    :clear-candle-subscription! (fn [_] nil)
    :fetch-candle-snapshot! (fn [_] nil)}))

(deftest subscribing-to-an-asset-caches-its-resolved-market-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [market expected]} market-case-gen]
                  (with-memory-storage
                    (fn [_]
                      (let [store (atom {:asset-selector {:market-by-key {"selected" market}}
                                         :chart-options {:selected-timeframe :1d}
                                         :active-assets {:contexts {} :loading false}
                                         :active-asset nil
                                         :selected-asset nil
                                         :active-market nil})]
                        (subscribe! store (:coin market))
                        (and (= market (:active-market @store))
                             (= expected (load-cached (:coin expected)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
