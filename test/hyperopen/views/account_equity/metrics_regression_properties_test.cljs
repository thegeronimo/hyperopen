(ns hyperopen.views.account-equity.metrics-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-equity-view :as view]))

(defn- approx=
  [expected actual]
  (and (number? expected)
       (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (+ 1 (js/Math.abs expected))))))

(defn- cents->wire
  [cents]
  (str (/ cents 100)))

(defn- isolated-position-row
  [{:keys [value max-leverage margin]}]
  {:type "oneWay"
   :position (cond-> {:coin "BTC"
                      :marginUsed (cents->wire margin)
                      :leverage {:type "isolated" :value 3}
                      :positionValue (cents->wire value)
                      :unrealizedPnl "0.0"}
               max-leverage (assoc :maxLeverage max-leverage))})

(defn- unified-state
  [{:keys [spot account-value maintenance cross-ntl positions]}]
  {:account {:mode :unified}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue (cents->wire account-value)
                               :totalNtlPos (cents->wire (+ cross-ntl (reduce + 0 (map :value positions))))
                               :totalRawUsd (cents->wire account-value)
                               :totalMarginUsed "0.0"}
               :crossMarginSummary {:accountValue (cents->wire account-value)
                                    :totalNtlPos (cents->wire cross-ntl)
                                    :totalRawUsd (cents->wire account-value)
                                    :totalMarginUsed "0.0"}
               :crossMaintenanceMarginUsed (cents->wire maintenance)
               :assetPositions (mapv isolated-position-row positions)}
              :spotAssetCtxs []}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}] :universe []}
          :clearinghouse-state {:balances (if spot
                                            [{:coin "USDC"
                                              :token 0
                                              :hold "0.0"
                                              :total (cents->wire spot)
                                              :entryNtl "0"}]
                                            [])}}
   :asset-selector {:market-by-key {}}
   :perp-dex-clearinghouse {}})

(defn- metrics-for
  [book]
  (view/reset-account-equity-metrics-cache!)
  (let [metrics (view/account-equity-metrics (unified-state book))]
    (view/reset-account-equity-metrics-cache!)
    metrics))

(def ^:private cents-gen
  (gen/choose 0 100000000))

(def ^:private positive-cents-gen
  (gen/choose 1 100000000))

(def ^:private isolated-gen
  (gen/hash-map :value positive-cents-gen
                :margin (gen/choose 0 50000)
                :max-leverage (gen/elements [nil 3 10 40])))

(deftest all-isolated-book-has-no-account-ratio-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spot positive-cents-gen
                               account-value cents-gen
                               maintenance cents-gen
                               positions (gen/vector isolated-gen 1 3)]
                  (let [metrics (metrics-for {:spot spot
                                              :account-value account-value
                                              :maintenance maintenance
                                              :cross-ntl 0
                                              :positions positions})]
                    (nil? (:unified-account-ratio metrics)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest flat-unified-account-still-reports-a-zero-ratio-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spot positive-cents-gen
                               account-value cents-gen]
                  (let [metrics (metrics-for {:spot spot
                                              :account-value account-value
                                              :maintenance 0
                                              :cross-ntl 0
                                              :positions []})]
                    (and (approx= 0 (:unified-account-ratio metrics))
                         (approx= 0 (:maintenance-margin metrics))
                         (approx= 0 (:unified-account-leverage metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest isolated-positions-never-zero-out-the-unified-figures-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spot (gen/choose 200000 100000000)
                               account-value cents-gen
                               maintenance cents-gen
                               cross-ntl positive-cents-gen
                               positions (gen/vector isolated-gen 1 3)]
                  (let [metrics (metrics-for {:spot spot
                                              :account-value account-value
                                              :maintenance maintenance
                                              :cross-ntl cross-ntl
                                              :positions positions})
                        isolated-total (reduce + 0 (map :value positions))]
                    (and (approx= (/ cross-ntl spot) (:unified-account-leverage metrics))
                         (approx= (/ maintenance 100) (:maintenance-margin metrics))
                         (approx= (min 1 (/ (/ maintenance 100)
                                            (- (/ spot 100)
                                               (/ (reduce + 0 (map :margin positions)) 100))))
                                  (or (:unified-account-ratio metrics) js/NaN))
                         (approx= (/ isolated-total 100) (:isolated-notional metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hype-token-index 150)

(defn- unified-state-with-priced-hype
  [{:keys [usdc-entry hype-units hype-price cross-ntl maintenance]}]
  {:account {:mode :unified}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "0.0"
                               :totalNtlPos (cents->wire cross-ntl)
                               :totalRawUsd "0.0"
                               :totalMarginUsed "0.0"}
               :crossMarginSummary {:accountValue "0.0"
                                    :totalNtlPos (cents->wire cross-ntl)
                                    :totalRawUsd "0.0"
                                    :totalMarginUsed "0.0"}
               :crossMaintenanceMarginUsed (cents->wire maintenance)
               :assetPositions []}
              :spotAssetCtxs [{:markPx (str hype-price)}]}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}
                          {:index hype-token-index :name "HYPE" :weiDecimals 8}]
                 :universe [{:name "@107" :index 0 :tokens [hype-token-index 0]}]}
          :clearinghouse-state {:balances (cond-> [{:coin "HYPE"
                                                    :token hype-token-index
                                                    :hold "0.0"
                                                    :total (str hype-units)
                                                    :entryNtl "0"}]
                                            (= :zero usdc-entry)
                                            (conj {:coin "USDC"
                                                   :token 0
                                                   :hold "0.0"
                                                   :total "0"
                                                   :entryNtl "0"}))}}
   :asset-selector {:market-by-key {}}
   :perp-dex-clearinghouse {}})

(deftest unified-leverage-is-nil-when-collateral-is-empty-but-other-spot-holdings-have-value-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [usdc-entry (gen/elements [:zero :absent])
                               hype-units (gen/choose 1 100000)
                               hype-price (gen/choose 1 1000)
                               cross-ntl cents-gen
                               maintenance cents-gen]
                  (view/reset-account-equity-metrics-cache!)
                  (let [metrics (view/account-equity-metrics
                                 (unified-state-with-priced-hype {:usdc-entry usdc-entry
                                                                  :hype-units hype-units
                                                                  :hype-price hype-price
                                                                  :cross-ntl cross-ntl
                                                                  :maintenance maintenance}))]
                    (view/reset-account-equity-metrics-cache!)
                    (and (approx= (* hype-units hype-price) (:portfolio-value metrics))
                         (nil? (:unified-account-leverage metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
