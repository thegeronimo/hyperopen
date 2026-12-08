(ns hyperopen.api.projections.asset-selector-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.projections.asset-selector :as asset-selector]))

(def ^:private market-gen
  (gen/hash-map :key (gen/elements ["perp:BTC" "perp:ETH" "perp:SOL" "spot:PURR/USDC" "perp:xyz:NVDA"])
                :coin (gen/elements ["BTC" "ETH" "SOL" "PURR" "NVDA"])
                :mark (gen/choose 1 100000)))

(def ^:private markets-gen
  (gen/vector market-gen 0 5))

(defn- market-by-key-of
  [markets]
  (into {} (map (juxt :key identity)) markets))

(def ^:private selector-state-gen
  (gen/let [markets markets-gen
            phase (gen/elements [nil :bootstrap :full])
            loaded-phase (gen/elements [nil :bootstrap :full])
            cache-hydrated? (gen/elements [nil false true])
            loading? gen/boolean
            error (gen/elements [nil "Request failed"])
            error-category (gen/elements [nil :network :protocol])
            loaded-at-ms (gen/choose 0 1000)
            active-market (gen/one-of [(gen/return nil) market-gen])]
    {:active-market active-market
     :asset-selector {:markets markets
                      :market-by-key (market-by-key-of markets)
                      :phase phase
                      :loaded-phase loaded-phase
                      :cache-hydrated? cache-hydrated?
                      :loading? loading?
                      :error error
                      :error-category error-category
                      :loaded-at-ms loaded-at-ms}
     :unrelated {:kept true}}))

(def ^:private payload-gen
  (gen/let [markets markets-gen
            explicit-index? gen/boolean
            active-market (gen/one-of [(gen/return nil) market-gen])
            loaded-at-ms (gen/choose 1001 5000)]
    (cond-> {:markets markets
             :market-by-key (market-by-key-of markets)
             :active-market active-market
             :loaded-at-ms loaded-at-ms}
      explicit-index? (assoc :market-index-by-key {"explicit" 0}))))

(defn- last-index-by-key
  [markets]
  (reduce (fn [acc [idx market]]
            (if (:key market) (assoc acc (:key market) idx) acc))
          {}
          (map-indexed vector markets)))

(defn- network-full-catalog-in-place?
  [state phase]
  (and (= :bootstrap phase)
       (= :full (get-in state [:asset-selector :phase]))
       (not (true? (get-in state [:asset-selector :cache-hydrated?])))))

(defn- expected-success-state
  [state phase payload]
  (if (network-full-catalog-in-place? state phase)
    (-> state
        (assoc-in [:asset-selector :loaded-at-ms] (:loaded-at-ms payload))
        (assoc-in [:asset-selector :loading?] false))
    (-> state
        (assoc :active-market (or (:active-market payload) (:active-market state)))
        (update :asset-selector merge
                {:markets (:markets payload)
                 :market-by-key (:market-by-key payload)
                 :market-index-by-key (or (:market-index-by-key payload)
                                          (last-index-by-key (:markets payload)))
                 :loaded-at-ms (:loaded-at-ms payload)
                 :phase phase
                 :loaded-phase phase
                 :cache-hydrated? false
                 :error nil
                 :error-category nil
                 :loading? false}))))

(deftest asset-selector-success-matches-catalog-replacement-model-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [state selector-state-gen
                        phase (gen/elements [:bootstrap :full])
                        payload payload-gen]
           (= (expected-success-state state phase payload)
              (asset-selector/apply-asset-selector-success state phase payload))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest fresh-catalog-always-replaces-cache-hydrated-markets-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [state selector-state-gen
                        current-phase (gen/elements [nil :bootstrap :full])
                        phase (gen/elements [:bootstrap :full])
                        payload payload-gen]
           (let [cached-state (update state :asset-selector assoc
                                      :cache-hydrated? true
                                      :phase current-phase)
                 next-state (asset-selector/apply-asset-selector-success cached-state phase payload)
                 selector (:asset-selector next-state)]
             (and (= (:markets payload) (:markets selector))
                  (= (:market-by-key payload) (:market-by-key selector))
                  (= phase (:phase selector))
                  (false? (:cache-hydrated? selector))
                  (nil? (:error selector))
                  (false? (:loading? selector))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
