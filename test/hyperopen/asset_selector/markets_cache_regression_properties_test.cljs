(ns hyperopen.asset-selector.markets-cache-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.asset-selector.markets-cache :as markets-cache]))

(def coin-gen
  (gen/elements ["BTC" "ETH" "xyz:SILVER" "xyz:GOLD" "flx:OIL"]))

(def cached-perp-gen
  (gen/let [coin coin-gen
            max-leverage (gen/choose 1 100)
            asset-id (gen/choose 0 200000)]
    {:key (str "perp:" coin)
     :coin coin
     :symbol (str coin "-USDC")
     :market-type :perp
     :maxLeverage max-leverage
     :asset-id asset-id}))

(def partial-active-market-gen
  (gen/let [market cached-perp-gen
            kept-keys (gen/vector (gen/elements [:key :symbol :market-type]) 0 3)]
    {:market market
     :partial (assoc (select-keys market kept-keys) :coin (:coin market))}))

(defn- restore
  [market active-market]
  (markets-cache/restore-asset-selector-markets-cache-state
   {:active-asset (:coin market)
    :active-market active-market
    :asset-selector {:markets []}}
   [market]
   markets/resolve-market-by-coin))

(deftest restore-cache-upgrades-existing-partial-active-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market partial]} partial-active-market-gen]
                  (let [restored (restore market partial)
                        active (:active-market restored)]
                    (and (true? (get-in restored [:asset-selector :cache-hydrated?]))
                         (= (:maxLeverage market) (:maxLeverage active))
                         (= (:asset-id market) (:asset-id active))
                         (= (:key market) (:key active))
                         (every? (fn [[k v]] (= v (get active k))) market)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest restore-cache-fills-leverage-when-no-active-market-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [market cached-perp-gen]
                  (= (:maxLeverage market)
                     (get-in (restore market nil) [:active-market :maxLeverage]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
