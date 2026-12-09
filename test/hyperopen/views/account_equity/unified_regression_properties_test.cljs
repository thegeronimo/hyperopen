(ns hyperopen.views.account-equity.unified-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.account-equity.format :as format]
            [hyperopen.views.account-equity.pricing :as pricing]
            [hyperopen.views.account-equity.unified :as unified]))

(defn- approx=
  [expected actual]
  (and (number? expected)
       (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (+ 1 (js/Math.abs expected))))))

(defn- both-nil-or-approx=
  [expected actual]
  (if (nil? expected)
    (nil? actual)
    (approx= expected actual)))

(defn- cents->wire
  [cents]
  (str (/ cents 100)))

(def ^:private cents-gen
  (gen/choose 0 100000000))

(def ^:private token-gen
  (gen/elements ["USDC" "USDH"]))

(defn- balance-rows
  [balances]
  (into {}
        (keep (fn [[token cents]]
                (when (some? cents)
                  [token {:total-balance (/ cents 100)
                          :usdc-value (/ cents 100)}])))
        balances))

(defn- record
  [{:keys [dex token maintenance cross-ntl iso-ntl positions]}]
  {:dex dex
   :quote-token token
   :state {:marginSummary {:accountValue "0.0"
                           :totalNtlPos (cents->wire (+ (or cross-ntl 0) (or iso-ntl 0)))}
           :crossMarginSummary {:accountValue "0.0"
                                :totalNtlPos (cents->wire (or cross-ntl 0))
                                :totalMarginUsed "0.0"}
           :crossMaintenanceMarginUsed (cents->wire (or maintenance 0))
           :assetPositions (or positions [])}})

(defn- perp-market
  [quote]
  {:market-type :perp :dex "flx" :coin "flx:GOLD" :base "GOLD" :quote quote})

(defn- market-catalogue
  [quotes]
  (into {}
        (map-indexed (fn [idx quote] [(str "perp:flx:GOLD" idx) (perp-market quote)]))
        quotes))

(def ^:private ratio-record-gen
  (gen/hash-map :dex (gen/elements [nil "d1" "d2"])
                :token token-gen
                :maintenance cents-gen
                :cross-ntl cents-gen))

(def ^:private ratio-records-gen
  (gen/vector ratio-record-gen 1 4))

(def ^:private balances-gen
  (gen/hash-map "USDC" (gen/frequency [[1 (gen/return nil)] [6 cents-gen]])
                "USDH" (gen/frequency [[1 (gen/return nil)] [6 cents-gen]])))

(defn- ratio-of
  [records balances]
  (unified/account-ratio (mapv record records) (balance-rows balances) {}))

(defn- expected-ratio
  [records balances]
  (let [by-token (reduce (fn [acc {:keys [token maintenance]}]
                           (update acc token (fnil + 0) maintenance))
                         {}
                         records)
        ratios (keep (fn [[token maintenance]]
                       (let [spot (get balances token)]
                         (when (and (some? spot) (pos? spot))
                           (min 1 (/ maintenance spot)))))
                     by-token)]
    (when (seq ratios)
      (apply max ratios))))

(deftest ratio-matches-per-token-maintenance-over-spot-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [records ratio-records-gen
                               balances balances-gen]
                  (both-nil-or-approx= (expected-ratio records balances)
                                       (ratio-of records balances))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ratio-is-unchanged-by-splitting-a-record-across-two-dexes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [records ratio-records-gen
                               balances balances-gen
                               cut (gen/choose 0 100000000)]
                  (let [target (first records)
                        head (min cut (:maintenance target))
                        split (into [(assoc target :maintenance head)
                                     (assoc target :dex "split" :maintenance (- (:maintenance target) head))]
                                    (rest records))]
                    (both-nil-or-approx= (ratio-of records balances)
                                         (ratio-of split balances)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ratio-ignores-record-order-and-zero-maintenance-records-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [records ratio-records-gen
                               balances balances-gen
                               sort-keys (gen/vector (gen/choose 0 1000) 4)
                               extra-token token-gen]
                  (let [reordered (map second (sort-by first (map vector sort-keys records)))
                        padded (conj (vec records) {:dex "pad" :token extra-token :maintenance 0 :cross-ntl 0})
                        base (ratio-of records balances)]
                    (and (both-nil-or-approx= base (ratio-of reordered balances))
                         (or (nil? base)
                             (both-nil-or-approx= base (ratio-of padded balances)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ratio-stays-within-zero-and-one-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [records ratio-records-gen
                               balances balances-gen]
                  (let [ratio (ratio-of records balances)]
                    (or (nil? ratio)
                        (<= 0 ratio 1)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ratio-holds-back-isolated-margin-and-is-nil-for-an-all-isolated-book-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [maintenance (gen/choose 0 100000)
                               spot (gen/choose 200000 100000000)
                               cross-ntl (gen/one-of [(gen/return 0) (gen/choose 1 100000000)])
                               margins (gen/vector (gen/choose 0 50000) 1 3)]
                  (let [positions (mapv (fn [margin]
                                          {:position {:coin "BTC"
                                                      :marginUsed (cents->wire margin)
                                                      :positionValue "10.0"
                                                      :leverage {:type "isolated" :value 3}}})
                                        margins)
                        records [(record {:token "USDC"
                                          :maintenance maintenance
                                          :cross-ntl cross-ntl
                                          :positions positions})]
                        ratio (unified/account-ratio records (balance-rows {"USDC" spot}) {})
                        available (- spot (reduce + margins))]
                    (if (zero? cross-ntl)
                      (nil? ratio)
                      (approx= (min 1 (/ maintenance available)) ratio)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private leverage-record-gen
  (gen/hash-map :dex (gen/elements [nil "d1" "d2"])
                :token token-gen
                :cross-ntl cents-gen
                :iso-ntl cents-gen))

(def ^:private market-quotes-gen
  (gen/vector token-gen 0 3))

(defn- leverage-of
  [records balances quotes]
  (let [wire-records (mapv record records)
        catalogue (market-catalogue quotes)
        rows (balance-rows balances)
        aggregate (pricing/aggregate-clearinghouse-usd wire-records rows catalogue)]
    (unified/account-leverage aggregate wire-records rows catalogue)))

(defn- expected-leverage
  [records balances quotes]
  (let [tokens (into (set (map :token records)) quotes)
        collateral (reduce + 0 (keep (fn [token]
                                       (some-> (get balances token) (/ 100)))
                                     tokens))
        cross (/ (reduce + 0 (map :cross-ntl records)) 100)]
    (when (and (pos? collateral) (not (zero? cross)))
      (/ cross collateral))))

(deftest leverage-is-cross-notional-over-every-collateral-token-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [records (gen/vector leverage-record-gen 1 3)
                               balances balances-gen
                               quotes market-quotes-gen]
                  (let [expected (expected-leverage records balances quotes)
                        actual (leverage-of records balances quotes)]
                    (if (nil? expected)
                      (or (nil? actual) (approx= 0 actual))
                      (approx= expected actual)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest leverage-ignores-isolated-notional-growth-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [records (gen/vector leverage-record-gen 1 3)
                               balances balances-gen
                               quotes market-quotes-gen]
                  (let [without-isolated (mapv #(assoc % :iso-ntl 0) records)]
                    (both-nil-or-approx= (leverage-of without-isolated balances quotes)
                                         (leverage-of records balances quotes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest leverage-counts-collateral-of-tokens-on-dexes-without-a-snapshot-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [cross-ntl (gen/choose 1 100000000)
                               usdc (gen/choose 1 100000000)
                               usdh (gen/choose 1 100000000)
                               catalogue-has-usdh? gen/boolean]
                  (let [records [{:token "USDC" :cross-ntl cross-ntl :iso-ntl 0}]
                        quotes (if catalogue-has-usdh? ["USDC" "USDH"] ["USDC"])
                        collateral (+ usdc (if catalogue-has-usdh? usdh 0))]
                    (approx= (/ cross-ntl collateral)
                             (leverage-of records {"USDC" usdc "USDH" usdh} quotes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private isolated-position-gen
  (gen/hash-map :value (gen/choose -100000000 100000000)
                :isolated? gen/boolean))

(defn- position-row
  [{:keys [value isolated?]}]
  {:position {:coin "BTC"
              :positionValue (cents->wire value)
              :marginUsed "1.0"
              :leverage {:type (if isolated? "isolated" "cross") :value 3}}})

(deftest isolated-notional-is-the-absolute-sum-of-isolated-positions-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [positions (gen/vector isolated-position-gen 0 5)
                               token token-gen]
                  (let [records [(record {:token token :positions (mapv position-row positions)})]
                        isolated (filter :isolated? positions)
                        actual (unified/isolated-notional-usd-value records (balance-rows {}) {})]
                    (if (empty? isolated)
                      (nil? actual)
                      (approx= (/ (reduce + 0 (map #(js/Math.abs (:value %)) isolated)) 100)
                               actual)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest isolated-notional-is-nil-when-any-quote-token-is-unpriced-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [value (gen/choose 1 100000000)]
                  (let [records [(record {:token "USDC"
                                          :positions [(position-row {:value value :isolated? true})]})
                                 (record {:dex "wow"
                                          :token "WOW"
                                          :positions [(position-row {:value value :isolated? true})]})]]
                    (nil? (unified/isolated-notional-usd-value records (balance-rows {}) {})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- unified-state
  [{:keys [spot maintenance cross-ntl positions]}]
  {:account {:mode :unified}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "0.0"
                                                   :totalNtlPos (cents->wire (+ cross-ntl
                                                                                (reduce + 0 (map #(js/Math.abs (:value %)) positions))))
                                                   :totalRawUsd "0.0"
                                                   :totalMarginUsed "0.0"}
                                   :crossMarginSummary {:accountValue "0.0"
                                                        :totalNtlPos (cents->wire cross-ntl)
                                                        :totalRawUsd "0.0"
                                                        :totalMarginUsed "0.0"}
                                   :crossMaintenanceMarginUsed (cents->wire maintenance)
                                   :assetPositions (mapv (fn [{:keys [value max-leverage]}]
                                                           {:type "oneWay"
                                                            :position (cond-> {:coin "BTC"
                                                                               :marginUsed "1.0"
                                                                               :leverage {:type "isolated" :value 3}
                                                                               :positionValue (cents->wire value)
                                                                               :unrealizedPnl "0.0"}
                                                                        max-leverage (assoc :maxLeverage max-leverage))})
                                                         positions)}
              :spotAssetCtxs []}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}] :universe []}
          :clearinghouse-state {:balances [{:coin "USDC"
                                            :token 0
                                            :hold "0.0"
                                            :total (cents->wire spot)
                                            :entryNtl "0"}]}}
   :asset-selector {:market-by-key {}}
   :perp-dex-clearinghouse {}})

(def ^:private unified-book-gen
  (gen/hash-map :spot (gen/choose 100000 100000000)
                :maintenance cents-gen
                :cross-ntl cents-gen
                :positions (gen/vector (gen/hash-map :value (gen/choose 1 100000000)
                                                     :max-leverage (gen/elements [nil 3 20 40]))
                                       0 3)))

(deftest unified-summary-is-cross-only-whatever-isolated-positions-exist-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book unified-book-gen]
                  (view/reset-account-equity-metrics-cache!)
                  (let [metrics (view/account-equity-metrics (unified-state book))
                        isolated-total (reduce + 0 (map :value (:positions book)))]
                    (view/reset-account-equity-metrics-cache!)
                    (and (approx= (/ (:maintenance book) 100) (:maintenance-margin metrics))
                         (approx= (/ (:cross-ntl book) (:spot book))
                                  (:unified-account-leverage metrics))
                         (both-nil-or-approx= (when (pos? isolated-total) (/ isolated-total 100))
                                              (:isolated-notional metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest aggregate-keeps-cross-notional-separate-from-whole-book-notional-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [records (gen/vector leverage-record-gen 1 3)]
                  (let [aggregated (pricing/aggregate-clearinghouse-usd (mapv record records) {} {})
                        cross-total (/ (reduce + 0 (map :cross-ntl records)) 100)
                        priced (reduce + 0 (map #(+ (:cross-ntl %) (:iso-ntl %)) records))]
                    (and (approx= cross-total (:cross-total-ntl-pos aggregated))
                         (approx= (/ priced 100) (:total-ntl-pos aggregated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rendered-unified-panel
  [book]
  (view/reset-account-equity-metrics-cache!)
  (let [tree (view/account-equity-view (unified-state book))]
    (view/reset-account-equity-metrics-cache!)
    tree))

(deftest unified-panel-names-the-isolated-notional-it-leaves-out-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book unified-book-gen]
                  (let [note (hiccup/find-by-data-role (rendered-unified-panel book)
                                                       "unified-isolated-notional-note")
                        isolated-cents (reduce + 0 (map :value (:positions book)))]
                    (if (pos? isolated-cents)
                      (and (some? note)
                           (= (str "Excludes " (format/display-currency (/ isolated-cents 100)) " isolated")
                              (hiccup/node-text note)))
                      (nil? note)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hype-token-index 150)

(defn- unified-state-holding-priced-hype
  [{:keys [usdc hype-units hype-price cross-ntl]}]
  {:account {:mode :unified}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "0.0"
                                                   :totalNtlPos (cents->wire cross-ntl)
                                                   :totalRawUsd "0.0"
                                                   :totalMarginUsed "0.0"}
                                   :crossMarginSummary {:accountValue "0.0"
                                                        :totalNtlPos (cents->wire cross-ntl)
                                                        :totalRawUsd "0.0"
                                                        :totalMarginUsed "0.0"}
                                   :crossMaintenanceMarginUsed "0.0"
                                   :assetPositions []}
              :spotAssetCtxs [{:markPx (str hype-price)}]}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}
                          {:index hype-token-index :name "HYPE" :weiDecimals 8}]
                 :universe [{:name "@107" :index 0 :tokens [hype-token-index 0]}]}
          :clearinghouse-state {:balances [{:coin "USDC"
                                            :token 0
                                            :hold "0.0"
                                            :total (cents->wire usdc)
                                            :entryNtl "0"}
                                           {:coin "HYPE"
                                            :token hype-token-index
                                            :hold "0.0"
                                            :total (str hype-units)
                                            :entryNtl "0"}]}}
   :asset-selector {:market-by-key {}}
   :perp-dex-clearinghouse {}})

(deftest unified-panel-leverage-divides-cross-notional-by-collateral-not-portfolio-value-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [usdc (gen/choose 1 100000000)
                               hype-units (gen/choose 1 100000)
                               hype-price (gen/choose 1 1000)
                               cross-ntl cents-gen]
                  (view/reset-account-equity-metrics-cache!)
                  (let [metrics (view/account-equity-metrics
                                 (unified-state-holding-priced-hype {:usdc usdc
                                                                     :hype-units hype-units
                                                                     :hype-price hype-price
                                                                     :cross-ntl cross-ntl}))]
                    (view/reset-account-equity-metrics-cache!)
                    (and (approx= (+ (/ usdc 100) (* hype-units hype-price))
                                  (:portfolio-value metrics))
                         (approx= (/ cross-ntl usdc) (:unified-account-leverage metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
