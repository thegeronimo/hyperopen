(ns hyperopen.views.portfolio-view-reuse-test
  (:require [clojure.walk :as walk]
            [cljs.test :refer-macros [deftest is testing use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account-tab-modules :as account-tab-modules]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.history.position-reduce :as position-reduce]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.outcomes.test-support.fixture :as outcomes-fixture]
            [hyperopen.platform :as platform]
            [hyperopen.system :as system]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity.metrics :as metrics]
            [hyperopen.views.account-info.margin-recommendation-panel-test :as margin-fixture]
            [hyperopen.views.account-info.projections.hyperevm-funds :as hyperevm-funds]
            [hyperopen.views.account-info.projections.outcome-contexts :as outcome-contexts]
            [hyperopen.views.account-info.test-support.lazy-modules :as lazy-modules]
            [hyperopen.views.account-info.vm :as account-info-vm]
            [hyperopen.views.chart.d3.hover-state :as chart-hover-state]
            [hyperopen.views.portfolio-view :as portfolio-view]
            [hyperopen.views.portfolio.page-inputs :as page-inputs]
            [hyperopen.views.portfolio.test-support :as support]
            [hyperopen.views.portfolio.vm :as portfolio-vm]
            [hyperopen.vol-range.application.report-model-test :as vol-range-fixture]))

(def ^:private now vol-range-fixture/now)

(def ^:private day (* 24 60 60 1000))

(defn- reset-caches!
  []
  (portfolio-view/reset-route-view-cache!)
  (portfolio-vm/reset-portfolio-vm-cache!)
  (account-info-vm/reset-account-info-vm-cache!)
  (hyperevm-funds/reset-hyperevm-funds-cache!)
  (metrics/reset-account-equity-metrics-cache!)
  (outcome-contexts/reset-cache!))

(use-fixtures :each
  (fn [f]
    (reset-caches!)
    (chart-hover-state/clear-hover-state!)
    (with-redefs [account-tab-modules/resolved-tab-renderer lazy-modules/tab-renderer
                  account-tab-modules/tab-ready? lazy-modules/tab-ready?
                  account-tab-modules/tab-loading? lazy-modules/tab-loading?
                  account-tab-modules/tab-error lazy-modules/tab-error]
      (f))
    (reset-caches!)
    (chart-hover-state/clear-hover-state!)))

(def ^:private yes-share "#270370")

(def ^:private outcome-markets
  (markets/build-outcome-markets outcomes-fixture/outcome-meta outcomes-fixture/asset-ctxs))

(def ^:private perp-markets
  [{:key "perp:BTC" :coin "BTC" :symbol "BTC-USDC" :market-type :perp :mark 60000 :maxLeverage 40}
   {:key "perp:xyz:TSM" :coin "xyz:TSM" :symbol "TSM-USDC" :dex "xyz" :market-type :perp
    :mark 437.51 :maxLeverage 10}])

(defn- candles
  [close]
  (mapv (fn [i]
          {:t (- now (* (- 60 i) 60 60 1000)) :o close :h close :l close :c (+ close i) :v 1})
        (range 60)))

(defn- book
  [bid ask]
  {:bids [{:px bid :sz "1000"}] :asks [{:px ask :sz "1000"}]})

(def ^:private order
  {:coin "BTC" :oid 101 :side "B" :sz "1.0" :origSz "1.0" :limitPx "50000" :orderType "Limit"
   :timestamp (- now 60000) :reduceOnly false :isTrigger false :isPositionTpsl false})

(def ^:private twap
  {:coin "BTC" :side "B" :sz "1.0" :executedSz "0.4" :executedNtl "24000" :minutes 30
   :timestamp (- now 600000) :reduceOnly false})

(def ^:private account
  (let [{vol-range :vol-range {address :address} :wallet spot :spot} (vol-range-fixture/state {})
        all-markets (into perp-markets outcome-markets)
        margin-key "xyz:TSM|xyz"]
    (-> (system/default-store-state)
        (assoc :router {:path "/portfolio"}
               :active-asset "BTC"
               :active-market (first perp-markets)
               :market-observations {}
               :vol-range vol-range
               :perp-dexs ["xyz"]
               :webdata2 {:clearinghouseState
                          {:time now
                           :marginSummary {:accountValue "1000" :totalMarginUsed "100"}
                           :crossMarginSummary {:accountValue "1000" :totalMarginUsed "100"}
                           :withdrawable "900"
                           :assetPositions
                           [{:type "oneWay"
                             :position {:coin "BTC" :szi "0.1" :entryPx "50000" :positionValue "6000"
                                        :unrealizedPnl "1000" :returnOnEquity "0.2"
                                        :liquidationPx "40000" :marginUsed "100" :maxLeverage 40
                                        :leverage {:type "cross" :value 10}
                                        :cumFunding {:allTime "1" :sinceOpen "1" :sinceChange "1"}}}]}}
               :perp-dex-clearinghouse {"xyz" {:time now
                                               :marginSummary {:accountValue "20" :totalMarginUsed "12"}
                                               :withdrawable "8"
                                               :assetPositions [{:position margin-fixture/xyz-position}]}}
               :spot (assoc spot :clearinghouse-state
                            {:balances [{:coin "USDC" :token 0 :total "100" :hold "0" :entryNtl "0"}
                                        {:coin "+270370" :token 100270370 :total "10" :hold "0"
                                         :entryNtl "6"}]}))
        (assoc-in [:wallet :address] address)
        (assoc-in [:wallet :connected?] true)
        (update :asset-selector assoc
                :markets all-markets
                :market-by-key (into {} (map (juxt :key identity)) all-markets))
        (update :orders assoc
                :open-orders [order]
                :order-history [{:order (assoc order :oid 102) :status "filled" :statusTimestamp now}]
                :fills [{:coin "BTC" :side "B" :px "50000" :sz "0.1" :time (- now 90000) :tid 1 :oid 100
                         :fee "1" :feeToken "USDC" :dir "Open Long" :startPosition "0" :closedPnl "0"}]
                :fundings [{:time (- now 3600000) :coin "BTC" :usdc "-0.5" :szi "0.1" :fundingRate "0.0001"}]
                :twap-states [[17 twap]])
        (assoc-in [:portfolio :summary-by-key]
                  {:month {:accountValueHistory [[(- now (* 2 day)) 900] [(- now day) 950] [now 1000]]
                           :pnlHistory [[(- now (* 2 day)) 0] [(- now day) 50] [now 100]]
                           :vlm 1000}})
        (update :portfolio-ui assoc
                :summary-time-range :month
                :chart-tab :returns
                :returns-benchmark-coins ["BTC"])
        (assoc-in [:margin-rec :recs margin-key] margin-fixture/rec-entry)
        (assoc-in [:margin-rec :panel] margin-key)
        (assoc-in [:margin-rec :panel-anchor] {:left 400 :right 460 :top 500
                                               :viewport-width 1440 :viewport-height 900})
        (assoc-in [:orderbooks yes-share] (book "0.5" "0.52"))
        (assoc-in [:candles "BTC" :1h] (candles 60000))
        (assoc-in [:candles "BTC" :1d] (candles 60000))
        (assoc-in [:websocket :health] {:generated-at-ms now :transport {:state :connected}})
        (support/with-vault-equities ["5"]))))

(defn- on-tab
  [state tab]
  (-> state
      (assoc-in [:portfolio-ui :account-info-tab] tab)
      (assoc-in [:account-info :selected-tab] tab)))

(defn- after-hidden-feeds
  "`state` after the live feeds wrote what the page does not show, with values
  far from the ones shown."
  [state]
  (-> state
      (assoc :market-observations {:active-asset-ctx {"BTC" (+ now 1000)}})
      (update :orderbooks assoc "BTC" (book "1" "2") "xyz:TSM" (book "1" "2"))
      (update-in [:active-assets :contexts] assoc
                 "BTC" {:coin "BTC" :mark 1 :oracle 1 :change24hPct 99}
                 "xyz:TSM" {:coin "xyz:TSM" :mark 1 :oracle 1})
      (assoc-in [:candles "BTC" :1d] (candles 1))
      (assoc-in [:candles "xyz:TSM" :1h] (candles 1))
      (assoc-in [:websocket :health] {:generated-at-ms (+ now 1000)
                                      :transport {:state :disconnected}
                                      :groups {:account {:worst-status :stale}}})
      (assoc-in [:webdata2 :clearinghouseState :time] (+ now 1000))
      (assoc-in [:perp-dex-clearinghouse "xyz" :time] (+ now 1000))))

(defn- built
  "The page built from scratch, with event and render functions blanked."
  [state]
  (reset-caches!)
  (walk/postwalk #(if (fn? %) :fn %) (portfolio-view/portfolio-view state)))

(defn- shows?
  [view text]
  (contains? (set (hiccup/collect-strings view)) text))

(def ^:private tabs
  {:performance-metrics "Performance Metrics"
   :vaults "Vaults"
   :monte-carlo "Monte Carlo"
   :vol-range "Vol Range"
   :strategies "Strategies"
   :balances "USDC"
   :positions "TSM"
   :open-orders "$50,000.00"
   :funding-history "Interest"
   :deposits-withdrawals "Account Activity"
   :trade-history "Open Long"
   :order-history "Order History"
   :twap "Active (1)"
   :outcomes "Outcomes (1)"})

(deftest no-tab-shows-anything-from-the-hidden-feeds-test
  (with-redefs [platform/now-ms (constantly now)]
    (doseq [[tab expected-text] tabs]
      (testing tab
        (let [state (on-tab account tab)
              view (built state)]
          (is (shows? view expected-text) "the fixture fills this tab")
          (is (page-inputs/unchanged? state (after-hidden-feeds state)))
          (is (= view (built (after-hidden-feeds state)))))))))

(def ^:private position-row
  (get-in account [:webdata2 :clearinghouseState :assetPositions 0]))

(def ^:private position-anchor
  {:left 400 :right 460 :top 500 :bottom 520 :width 60 :height 20
   :viewport-width 1440 :viewport-height 900})

(deftest no-open-position-popover-shows-anything-from-the-hidden-feeds-test
  (with-redefs [platform/now-ms (constantly now)]
    (doseq [[popover value surface]
            [[:reduce-popover (position-reduce/from-position-row position-row position-anchor)
              :data-position-reduce-surface]
             [:tpsl-modal (position-tpsl/from-position-row position-row position-anchor)
              :data-position-tpsl-surface]
             [:margin-modal (position-margin/from-position-row account position-row position-anchor)
              :data-position-margin-surface]]]
      (testing popover
        (let [state (assoc-in (on-tab account :positions) [:positions-ui popover] value)
              view (built state)]
          (is (some? (hiccup/find-first-node view #(= "true" (get-in % [1 surface])))) "it is open")
          (is (page-inputs/unchanged? state (after-hidden-feeds state)))
          (is (= view (built (after-hidden-feeds state)))))))))

(deftest the-page-shows-the-exceptions-test
  (with-redefs [platform/now-ms (constantly now)]
    (let [changes? (fn [state write]
                     (and (not (page-inputs/unchanged? state (write state)))
                          (not= (built state) (built (write state)))))]
      (testing "an outcome share's best bid"
        (is (changes? (on-tab account :outcomes) #(assoc-in % [:orderbooks yes-share] (book "0.9" "0.92")))))
      (testing "the benchmark line"
        (is (changes? account #(assoc-in % [:candles "BTC" :1h] (candles 1)))))
      (testing "freshness hints"
        (let [hinted (assoc-in (on-tab account :positions)
                               [:websocket-ui :show-surface-freshness-cues?] true)
              stream {:group :account :topic "clearinghouseState" :subscribed? true :status :live
                      :last-payload-at-ms now
                      :descriptor {:type "clearinghouseState"
                                   :user (get-in account [:wallet :address])
                                   :dex ""}}]
          (is (changes? hinted
                        #(assoc-in % [:websocket :health]
                                   {:generated-at-ms (+ now 90000)
                                    :transport {:state :connected :freshness :live}
                                    :streams {["clearinghouseState" nil (get-in account [:wallet :address]) "" nil]
                                              stream}}))))))))

(deftest hidden-feeds-keep-the-page-as-built-test
  (with-redefs [platform/now-ms (constantly now)]
    (let [view (portfolio-view/route-view account)]
      (is (identical? view (portfolio-view/route-view (after-hidden-feeds account))))
      (is (not (identical? view (portfolio-view/route-view
                                 (assoc-in account [:orderbooks yes-share] (book "0.9" "0.92"))))))
      (is (shows? (portfolio-view/route-view (on-tab account :positions)) "TSM")))))

(deftest the-page-is-rebuilt-for-its-clocks-test
  (let [clock (atom now)
        view-at (fn [ms]
                  (reset! clock ms)
                  (portfolio-view/route-view account))]
    (with-redefs [platform/now-ms (fn [] @clock)]
      (let [view (view-at now)]
        (is (identical? view (view-at (+ now 1500))))
        (is (not (identical? view (view-at (+ now 1501)))) "after a second and a half")))
    (reset-caches!)
    (with-redefs [platform/now-ms (fn [] @clock)]
      (let [view (view-at now)]
        (is (not (identical? view (view-at (- now 1)))) "after the clock was set back")))))

(def ^:private twap-start
  (- now 600000))

(def ^:private running-twap
  (-> (on-tab account :twap)
      (assoc-in [:orders :twap-states 0 1 :timestamp] twap-start)))

(defn- clock-text
  [seconds]
  (let [pad #(.padStart (str %) 2 "0")]
    (str (pad (quot seconds 3600)) ":" (pad (mod (quot seconds 60) 60)) ":" (pad (mod seconds 60))
         " / 0h 30m")))

(defn- shown-second
  "What the running order's clock shows at `ms`, or nil when it is wrong by more
   than a second."
  [ms]
  (with-redefs [platform/now-ms (constantly ms)]
    (let [elapsed (quot (- ms twap-start) 1000)
          view (portfolio-view/route-view running-twap)]
      (some #(when (shows? view (clock-text %)) %) [elapsed (dec elapsed)]))))

(deftest a-running-twap-counts-every-second-test
  (let [result
        (tc/quick-check
         12
         (prop/for-all [first-offset (gen/choose 0 999)
                        gaps (gen/vector (gen/choose 1 300) 30)]
           (reset-caches!)
           (let [seconds (mapv shown-second (reductions + (+ now first-offset) gaps))]
             (and (every? some? seconds)
                  (every? #{0 1} (map - (rest seconds) seconds))))))]
    (is (true? (:pass? result)) (pr-str (get-in result [:shrunk :smallest])))))

(deftest the-page-is-rebuilt-when-chart-hover-starts-and-ends-test
  (with-redefs [platform/now-ms (constantly now)]
    (let [on-pnl (assoc-in account [:portfolio-ui :chart-tab] :pnl)
          pressed? (fn [view]
                     (true? (get-in (hiccup/find-by-data-role view "portfolio-chart-tab-pnl")
                                    [1 :aria-pressed])))]
      (is (not (pressed? (portfolio-view/route-view account))))
      (chart-hover-state/set-surface-hover-active! :portfolio true)
      (is (not (pressed? (portfolio-view/route-view on-pnl))) "held while hovering")
      (chart-hover-state/set-surface-hover-active! :portfolio false)
      (is (pressed? (portfolio-view/route-view on-pnl)) "released with no other write"))))

(defn- document-with-button-at
  [left]
  (js-obj "querySelector"
          (fn [selector]
            (when (re-find #"portfolio-(volume-history|fee-schedule)-trigger" selector)
              (js-obj "getBoundingClientRect"
                      (fn []
                        (js-obj "left" @left "right" (+ @left 80) "top" 200
                                "bottom" 220 "width" 80 "height" 20)))))))

(deftest an-open-popover-follows-its-button-test
  (let [global js/globalThis
        had-document? (.hasOwnProperty global "document")
        original-document (aget global "document")
        left (atom 800)]
    (try
      (aset global "document" (document-with-button-at left))
      (with-redefs [platform/now-ms (constantly now)]
        (doseq [[open? anchor role] [[:volume-history-open? :volume-history-anchor
                                      "portfolio-volume-history-popover"]
                                     [:fee-schedule-open? :fee-schedule-anchor
                                      "portfolio-fee-schedule-dialog"]]]
          (testing role
            (let [opened (assoc-in account [:portfolio-ui open?] true)
                  placed (assoc-in opened [:portfolio-ui anchor]
                                   {:left 700 :right 780 :top 200 :bottom 220 :width 80 :height 20
                                    :viewport-width 1440 :viewport-height 900})
                  popover-left (fn [state]
                                 (get-in (hiccup/find-by-data-role (portfolio-view/route-view state) role)
                                         [1 :style :left]))]
              (reset! left 800)
              (let [view (portfolio-view/route-view opened)
                    before (popover-left opened)]
                (is (identical? view (portfolio-view/route-view opened)))
                (reset! left 760)
                (is (= 40 (- (js/parseFloat before) (js/parseFloat (popover-left opened))))))
              (let [view (portfolio-view/route-view placed)]
                (reset! left 800)
                (is (identical? view (portfolio-view/route-view placed))
                    "one that was placed by a click stays"))))))
      (finally
        (if had-document?
          (aset global "document" original-document)
          (js-delete global "document"))))))

(deftest the-page-is-rebuilt-when-the-window-size-changes-test
  (let [width (.-innerWidth js/globalThis)]
    (try
      (with-redefs [platform/now-ms (constantly now)]
        (set! (.-innerWidth js/globalThis) 1440)
        (let [view (portfolio-view/route-view account)]
          (is (identical? view (portfolio-view/route-view account)))
          (set! (.-innerWidth js/globalThis) 700)
          (is (not (identical? view (portfolio-view/route-view account))))))
      (finally
        (set! (.-innerWidth js/globalThis) width)))))
