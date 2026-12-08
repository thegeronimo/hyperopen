(ns hyperopen.views.account-equity.unified-summary-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.account-equity.format :as format]))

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
  [value-cents]
  {:type "oneWay"
   :position {:coin "BTC"
              :marginUsed "1.0"
              :leverage {:type "isolated" :value 3}
              :positionValue (cents->wire value-cents)
              :unrealizedPnl "0.0"}})

(defn- clearinghouse-snapshot
  [{:keys [maintenance cross-ntl isolated-values]}]
  (let [isolated-values (or isolated-values [])]
    {:marginSummary {:accountValue "0.0"
                     :totalNtlPos (cents->wire (reduce + cross-ntl isolated-values))
                     :totalRawUsd "0.0"
                     :totalMarginUsed "0.0"}
     :crossMarginSummary {:accountValue "0.0"
                          :totalNtlPos (cents->wire cross-ntl)
                          :totalRawUsd "0.0"
                          :totalMarginUsed "0.0"}
     :crossMaintenanceMarginUsed (cents->wire maintenance)
     :assetPositions (mapv isolated-position-row isolated-values)}))

(defn- usdc-quoted-market-entry
  [dex]
  [(str "perp:" dex ":GOLD")
   {:market-type :perp :dex dex :coin (str dex ":GOLD") :base "GOLD" :quote "USDC"}])

(defn- unified-state
  [{:keys [spot base-book named-books]}]
  (let [by-dex (zipmap ["flx" "xyz"] named-books)]
    {:account {:mode :unified}
     :webdata2 {:clearinghouseState (clearinghouse-snapshot base-book)
                :spotAssetCtxs []}
     :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}] :universe []}
            :clearinghouse-state {:balances [{:coin "USDC"
                                              :token 0
                                              :hold "0.0"
                                              :total (cents->wire spot)
                                              :entryNtl "0"}]}}
     :asset-selector {:market-by-key (into {} (map usdc-quoted-market-entry) (keys by-dex))}
     :perp-dex-clearinghouse (update-vals by-dex clearinghouse-snapshot)}))

(defn- metrics-of
  [state]
  (view/reset-account-equity-metrics-cache!)
  (let [metrics (view/account-equity-metrics state)]
    (view/reset-account-equity-metrics-cache!)
    metrics))

(defn- rendered-panel
  [state]
  (view/reset-account-equity-metrics-cache!)
  (let [tree (view/account-equity-view state)]
    (view/reset-account-equity-metrics-cache!)
    tree))

(def ^:private cross-book-gen
  (gen/hash-map :maintenance (gen/choose 1 100000000)
                :cross-ntl (gen/choose 1 100000000)))

(deftest unified-summary-adds-named-dex-maintenance-and-cross-notional-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spot (gen/choose 100000 100000000)
                               base-book cross-book-gen
                               named-books (gen/vector cross-book-gen 1 2)]
                  (let [metrics (metrics-of (unified-state {:spot spot
                                                            :base-book base-book
                                                            :named-books named-books}))
                        books (cons base-book named-books)
                        maintenance (reduce + 0 (map :maintenance books))
                        cross-ntl (reduce + 0 (map :cross-ntl books))]
                    (and (approx= (/ maintenance 100) (:maintenance-margin metrics))
                         (approx= (/ cross-ntl spot) (:unified-account-leverage metrics))
                         (approx= (min 1 (/ maintenance spot))
                                  (:unified-account-ratio metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private alert-gauge-role "unified-account-ratio-gauge-alert")

(def ^:private calm-gauge-role "unified-account-ratio-gauge")

(def ^:private ratio-alert-permille 800)

(def ^:private ratio-permille-gen
  (gen/frequency [[2 (gen/elements [799 800 801])]
                  [3 (gen/choose 0 799)]
                  [3 (gen/choose 800 1000)]]))

(defn- gauge-holder
  [tree gauge-role]
  (hiccup/find-first-node
   tree
   (fn [node]
     (some #(and (vector? %) (= gauge-role (get-in % [1 :data-role])))
           (hiccup/node-children node)))))

(deftest unified-ratio-gauge-turns-red-from-eighty-percent-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [permille ratio-permille-gen
                               scale (gen/choose 1 1000)
                               cross-ntl (gen/choose 1 100000000)]
                  (let [tree (rendered-panel
                              (unified-state {:spot (* scale 1000)
                                              :base-book {:maintenance (* scale permille)
                                                          :cross-ntl cross-ntl}
                                              :named-books []}))
                        alert? (>= permille ratio-alert-permille)
                        holder (gauge-holder tree (if alert? alert-gauge-role calm-gauge-role))
                        classes (if holder (hiccup/node-class-set holder) #{})]
                    (and (some? holder)
                         (nil? (hiccup/find-by-data-role tree (if alert? calm-gauge-role alert-gauge-role)))
                         (= alert? (contains? classes "text-error"))
                         (= (not alert?) (contains? classes "text-success"))
                         (= (format/display-percent (/ permille 1000))
                            (hiccup/node-text holder))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unified-ratio-of-an-all-isolated-book-renders-no-gauge-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spot (gen/choose 10000000 100000000)
                               maintenance (gen/choose 0 100000000)
                               isolated-values (gen/vector (gen/choose 1 100000000) 1 3)]
                  (let [state (unified-state {:spot spot
                                              :base-book {:maintenance maintenance
                                                          :cross-ntl 0
                                                          :isolated-values isolated-values}
                                              :named-books []})
                        tree (rendered-panel state)]
                    (and (nil? (:unified-account-ratio (metrics-of state)))
                         (nil? (hiccup/find-by-data-role tree alert-gauge-role))
                         (nil? (hiccup/find-by-data-role tree calm-gauge-role))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
