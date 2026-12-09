(ns hyperopen.state.trading-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.state.trading :as trading]))

(def ^:private coin-bases
  ["BTC" "ETH" "SOL" "DOGE" "AVAX" "LINK" "GOLD" "SILVER"])

(def ^:private dex-names
  ["xyz" "flx" "km"])

(def ^:private gen-market-spec
  (gen/hash-map
   :dex (gen/one-of [(gen/return nil) (gen/elements dex-names)])
   :max-leverage (gen/elements [3 5 10 20 25 40 50])
   :sz-decimals (gen/choose 0 5)
   :only-isolated? gen/boolean
   :bid (gen/choose 10 100000)
   :spread (gen/choose 1 50)))

(defn- spec->market
  [base asset-id {:keys [dex max-leverage sz-decimals only-isolated?]}]
  (let [coin (if dex (str dex ":" base) base)]
    (cond-> {:key (str "perp:" coin)
             :coin coin
             :symbol (str base "-USDC")
             :base base
             :market-type :perp
             :asset-id asset-id
             :maxLeverage max-leverage
             :szDecimals sz-decimals
             :onlyIsolated only-isolated?}
      dex (assoc :dex dex))))

(defn- spec->orderbook
  [{:keys [bid spread]}]
  {:bids [{:px (str bid) :sz "1"}]
   :asks [{:px (str (+ bid spread)) :sz "1"}]})

(defn- dex-clearinghouse
  [account-value]
  {:marginSummary {:accountValue (str account-value)
                   :totalMarginUsed "0"}
   :assetPositions []})

(def ^:private default-dex-clearinghouse
  (dex-clearinghouse 1000))

(def ^:private named-dex-clearinghouses
  (into {}
        (map-indexed (fn [i dex] [dex (dex-clearinghouse (* 2000 (inc i)))]))
        dex-names))

(def ^:private gen-stale-scenario
  (gen/let [n (gen/choose 2 4)
            bases (gen/fmap #(vec (take n %)) (gen/shuffle coin-bases))
            asset-ids (gen/fmap #(vec (take n %)) (gen/shuffle (range 0 12)))
            specs (gen/vector gen-market-spec n)
            stale-kind (gen/elements [:other-market :other-market :nil :absent])
            stale-idx (gen/choose 1 (dec n))
            drop-active-asset-id? gen/boolean
            side (gen/elements [:buy :sell])
            ui-leverage (gen/choose 1 60)
            margin-mode (gen/elements [:cross :isolated])
            size (gen/elements ["0.0021" "1" "2" "5"])]
    (let [markets (mapv spec->market bases asset-ids specs)
          active (first markets)
          active-spec (first specs)
          drop-asset-id? (and drop-active-asset-id? (nil? (:dex active)))
          catalog-active (cond-> active drop-asset-id? (dissoc :asset-id))
          catalog (into {}
                        (map (fn [market] [(:key market) market]))
                        (assoc markets 0 catalog-active))
          stale-market (nth markets stale-idx)
          base-state {:active-asset (:coin active)
                      :asset-selector {:market-by-key catalog}
                      :asset-contexts {(:coin active) {:idx (:asset-id active)}}
                      :orderbooks (zipmap (map :coin markets)
                                          (map spec->orderbook specs))
                      :webdata2 {:clearinghouseState default-dex-clearinghouse}
                      :perp-dex-clearinghouse named-dex-clearinghouses}
          state (case stale-kind
                  :other-market (assoc base-state :active-market stale-market)
                  :nil (assoc base-state :active-market nil)
                  :absent base-state)]
      {:state state
       :active active
       :active-spec active-spec
       :stale-kind stale-kind
       :stale-market stale-market
       :side side
       :ui-leverage ui-leverage
       :margin-mode margin-mode
       :size size})))

(defn- market-order-form
  [{:keys [side size ui-leverage margin-mode]}]
  (assoc (trading/default-order-form)
         :type :market
         :side side
         :size size
         :slippage "0"
         :ui-leverage ui-leverage
         :margin-mode margin-mode))

(defn- expected-market-price
  [{:keys [side active-spec]}]
  (let [{:keys [bid spread]} active-spec]
    (str (if (= side :buy) (+ bid spread) bid))))

(defn- cross-allowed-on-active?
  [{:keys [active]}]
  (not (:onlyIsolated active)))

(defn- below-one-lot?
  "The size floors to zero at the active market's size decimals, so no order
   may be sent for it."
  [{:keys [size active]}]
  (< (js/parseFloat size) (js/Math.pow 10 (- (:szDecimals active)))))

(defn- request-targets-active-asset?
  [{:keys [state active margin-mode] :as scenario}]
  (let [prepared (trading/prepare-order-form-for-submit state (market-order-form scenario))
        request (trading/build-order-request state (:form prepared))
        pre-action (get-in request [:pre-actions 0])
        active-id (:asset-id active)]
    (and (false? (:market-price-missing? prepared))
         (= (expected-market-price scenario) (get-in prepared [:form :price]))
         (if (below-one-lot? scenario)
           (nil? request)
           (and (= active-id (get-in request [:action :orders 0 :a]))
                (= active-id (:asset pre-action))
                (= (and (= margin-mode :cross) (cross-allowed-on-active? scenario))
                   (:isCross pre-action))
                (<= 1 (:leverage pre-action) (:maxLeverage active)))))))

(deftest market-order-request-targets-active-asset-not-stale-active-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario gen-stale-scenario]
                  (request-targets-active-asset? scenario)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- market-info-describes-active-asset?
  [{:keys [state active] :as scenario}]
  (let [info (trading/market-info state)
        cross? (cross-allowed-on-active? scenario)]
    (and (= (:szDecimals active) (:sz-decimals info))
         (= (:maxLeverage active) (:max-leverage info))
         (= (:base active) (:base-symbol info))
         (= (:dex active) (:dex info))
         (= (some? (:dex active)) (:hip3? info))
         (= cross? (:cross-margin-allowed? info))
         (= cross? (trading/cross-margin-allowed? state))
         (= (if cross? :cross :isolated)
            (trading/effective-margin-mode state :cross)))))

(deftest market-info-and-margin-policy-describe-active-asset-not-stale-active-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario gen-stale-scenario]
                  (market-info-describes-active-asset? scenario)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- expected-clearinghouse
  [{:keys [active]}]
  (if-let [dex (:dex active)]
    (get named-dex-clearinghouses dex)
    default-dex-clearinghouse))

(deftest trading-context-clearinghouse-follows-active-asset-dex-not-stale-active-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario gen-stale-scenario]
                  (= (expected-clearinghouse scenario)
                     (:clearinghouse (#'trading/trading-context (:state scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
