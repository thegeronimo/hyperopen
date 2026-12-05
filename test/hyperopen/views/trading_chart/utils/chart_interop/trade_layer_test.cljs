(ns hyperopen.views.trading-chart.utils.chart-interop.trade-layer-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.views.trading-chart.test-support.fake-dom :as fake-dom]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-card :as trade-card]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-layer :as trade-layer]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-markers-primitive :as primitive]))

(def ^:private buy-group
  {:id "1700006400-buy" :time 1700006400 :side-kind :buy :sign 1 :count 2 :size 3
   :avg-price 11.5 :notional 34.5 :fees 0.01 :fee-token "USDC" :closed-pnl 0 :position-after 3
   :candle-high 12 :candle-low 10 :size-step :typical
   :fills [{:time-ms 1700010000000 :size 1 :price 11 :maker? true}
           {:time-ms 1700013600000 :size 2 :price 11.75 :maker? false}]})

(def ^:private sell-group
  (assoc buy-group :id "1700092800-sell" :time 1700092800 :side-kind :sell :sign -1 :count 1
         :closed-pnl 4.2 :position-after 0))

(def ^:private chart-trades
  {:groups [buy-group sell-group]
   :groups-by-id {(:id buy-group) buy-group (:id sell-group) sell-group}
   :ribbon []})

(defn- fake-series
  [label attached* & [chart]]
  #js {:label label
       :attachPrimitive (fn [p]
                          (swap! attached* conj [:attach label p])
                          (when chart
                            ((unchecked-get p "attached")
                             #js {:chart chart
                                  :series #js {:priceToCoordinate (fn [price] (- 500 (* 10 price)))}
                                  :requestUpdate (fn [] nil)})))
       :detachPrimitive (fn [p] (swap! attached* conj [:detach label p]))
       :priceToCoordinate (fn [p] (- 500 (* 10 p)))})

(defn- fake-chart
  [subs*]
  (let [time-scale #js {:timeToCoordinate (fn [t] (/ (- t 1700000000) 100))
                        :options (fn [] #js {:barSpacing 14})
                        :subscribeVisibleLogicalRangeChange (fn [f] (swap! subs* assoc :range f))
                        :unsubscribeVisibleLogicalRangeChange (fn [_] (swap! subs* dissoc :range))}]
    #js {:timeScale (fn [] time-scale)
         :priceScale (fn [_] #js {:width (fn [] 60)})
         :subscribeCrosshairMove (fn [f] (swap! subs* assoc :crosshair f))
         :unsubscribeCrosshairMove (fn [_] (swap! subs* dissoc :crosshair))
         :subscribeClick (fn [f] (swap! subs* assoc :click f))
         :unsubscribeClick (fn [_] (swap! subs* dissoc :click))}))

(defn- setup
  []
  (let [attached* (atom [])
        subs* (atom {})
        doc (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        chart (fake-chart subs*)
        series (fake-series "candles" attached* chart)
        chart-obj #js {:chart chart :mainSeries series}
        opened* (atom 0)
        prim (primitive/create-trade-markers-primitive {:font-family "sans-serif" :touch? false})
        opts {:document doc
              :perp? true
              :coin-label "HYPE"
              :format-price #(.toFixed % 2)
              :on-open-history #(swap! opened* inc)
              :create-primitive (constantly prim)}]
    {:attached* attached* :subs* subs* :doc doc :container container :series series
     :chart chart :chart-obj chart-obj :opened* opened* :prim prim :opts opts}))

(defn- card [container]
  (fake-dom/find-dom-node container #(= "chart-trade-card" (aget % "data-role"))))

(defn- card-text [container]
  (fake-dom/collect-text-content (card container)))

(defn- hover! [{:keys [subs*]} id]
  ((:crosshair @subs*) #js {:hoveredObjectId id}))

(defn- click! [{:keys [subs*]} id]
  ((:click @subs*) #js {:hoveredObjectId id}))

(deftest sync-attaches-the-primitive-and-subscribes-once-test
  (let [{:keys [attached* subs* container chart-obj opts prim] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (is (= [[:attach "candles" prim]] @attached*))
    (is (= #{:crosshair :click :range} (set (keys @subs*))))
    (is (some? (card container)))
    (is (= "none" (.. (card container) -style -display)) "hidden until hovered")
    (is (= "117" (.. (card container) -style -zIndex)) "above the chart navigation controls")
    (trade-layer/clear-chart-trades! chart-obj)
    (is (= {} @subs*) "all chart subscriptions removed")
    (is (= [:detach "candles" prim] (last @attached*)))
    (is (nil? (card container)) "card removed from the container")
    (is (nil? (aget (aget (:doc env) "listeners") "keydown")) "Escape listener removed")))

(deftest hover-shows-the-card-and-moving-away-hides-it-test
  (let [{:keys [container chart-obj opts] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (hover! env (:id buy-group))
    (is (= "flex" (.. (card container) -style -display)))
    (let [text (card-text container)]
      (is (str/includes? text "Bought 3 HYPE"))
      (is (str/includes? text "Nov 15, 2023"))
      (is (str/includes? text "Long 3 HYPE"))
      (is (str/includes? text "Maker"))
      (is (str/includes? text "Taker"))
      (is (str/includes? text "Click the marker to pin")))
    (hover! env js/undefined)
    (is (= "none" (.. (card container) -style -display)))))

(deftest click-pins-the-card-escape-unpins-test
  (let [{:keys [container chart-obj opts doc] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (click! env (:id sell-group))
    (hover! env js/undefined)
    (is (= "flex" (.. (card container) -style -display)) "pinned card survives hover-out")
    (let [text (card-text container)]
      (is (str/includes? text "Sold 3 HYPE"))
      (is (str/includes? text "Realized PnL"))
      (is (str/includes? text "+$4.20"))
      (is (str/includes? text "Flat"))
      (is (not (str/includes? text "Click the marker to pin"))))
    (testing "hovering another badge does not replace a pinned card"
      (hover! env (:id buy-group))
      (is (str/includes? (card-text container) "Sold 3 HYPE")))
    ((aget (aget doc "listeners") "keydown") #js {:key "Escape"})
    (is (= "none" (.. (card container) -style -display)))
    (testing "clicking empty chart space also unpins"
      (click! env (:id buy-group))
      (click! env js/undefined)
      (is (= "none" (.. (card container) -style -display))))))

(deftest history-link-calls-the-callback-test
  (let [{:keys [container chart-obj opts opened*] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (click! env (:id buy-group))
    (fake-dom/click-dom-node!
     (fake-dom/find-dom-node container #(= "chart-trade-card-history-link" (aget % "data-role"))))
    (is (= 1 @opened*))))

(deftest the-close-button-unpins-a-pinned-card-test
  (let [{:keys [container chart-obj opts] :as env} (setup)
        close-button #(fake-dom/find-dom-node container
                                              (fn [n] (= "chart-trade-card-close" (aget n "data-role"))))]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (hover! env (:id buy-group))
    (is (nil? (close-button)) "a hover card closes by itself")
    (click! env (:id buy-group))
    (is (some? (close-button)))
    (fake-dom/click-dom-node! (close-button))
    (is (= "none" (.. (card container) -style -display)))))

(deftest pinned-card-closes-when-its-group-disappears-test
  (let [{:keys [container chart-obj opts] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (click! env (:id sell-group))
    (trade-layer/sync-chart-trades! chart-obj container
                                    {:groups [buy-group]
                                     :groups-by-id {(:id buy-group) buy-group}
                                     :ribbon []}
                                    opts)
    (is (= "none" (.. (card container) -style -display)))))

(deftest reattaches-to-a-swapped-main-series-and-clears-when-setting-is-off-test
  (let [{:keys [attached* container chart-obj opts prim]} (setup)
        next-series (fake-series "line" attached*)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (aset chart-obj "mainSeries" next-series)
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (is (= [[:attach "candles" prim] [:detach "candles" prim] [:attach "line" prim]]
           @attached*))
    (trade-layer/sync-chart-trades! chart-obj container nil opts)
    (is (= [:detach "line" prim] (last @attached*)))
    (is (= [] (:groups @(unchecked-get prim "__state")))
        "emptied before detaching so the repaint it requests clears the canvas")
    (is (nil? (card container)))))

(defn- paint!
  "Run the primitive's renderers so its hit-test layout exists."
  [prim]
  (let [noop (fn [& _] nil)
        ctx #js {:beginPath noop :closePath noop :arc noop :moveTo noop :lineTo noop :fill noop
                 :stroke noop :save noop :restore noop :setLineDash noop :fillRect noop :fillText noop}
        scope #js {:context ctx :horizontalPixelRatio 1 :verticalPixelRatio 1
                   :mediaSize #js {:width 260 :height 200}}
        target #js {:useBitmapCoordinateSpace (fn [f] (f scope))}]
    (doseq [view (array-seq ((unchecked-get prim "paneViews")))]
      ((unchecked-get ((unchecked-get view "renderer")) "draw") target))))

(deftest a-touch-tap-without-hovered-object-id-hit-tests-the-badge-test
  (let [{:keys [container chart-obj opts prim subs*]} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (paint! prim)
    ((:click @subs*) #js {:point #js {:x 66 :y 425} :paneIndex 0})
    (is (= "flex" (.. (card container) -style -display)))
    (is (str/includes? (card-text container) "Bought 3 HYPE"))
    (testing "taps in another pane are ignored"
      ((:click @subs*) #js {:point #js {:x 66 :y 425} :paneIndex 1})
      (is (= "none" (.. (card container) -style -display))))))

(deftest a-pinned-card-hides-while-its-badge-is-off-screen-test
  (let [{:keys [container chart-obj opts prim] :as env} (setup)]
    (aset container "clientWidth" 800)
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (paint! prim)
    (click! env (:id sell-group))
    (is (= "hidden" (.. (card container) -style -visibility)))
    (click! env (:id buy-group))
    (is (= "visible" (.. (card container) -style -visibility)))
    (is (= "88px" (.. (card container) -style -left)) "24 px right of the badge at x 64")))

(deftest a-fill-against-another-accounts-liquidation-explains-itself-on-the-card-test
  (let [{:keys [container chart-obj opts] :as env} (setup)
        group (assoc buy-group :counterparty-liquidation
                     {:count 2 :liquidated-users ["0x96a7923964dbfc5010079619e8af33ce240f79df"]
                      :mark-px 11.6 :improvement-usd 0.25 :improvement-pct 0.7184})
        trades {:groups [group] :groups-by-id {(:id group) group} :ribbon []}]
    (trade-layer/sync-chart-trades! chart-obj container trades opts)
    (hover! env (:id group))
    (let [texts (vec (card-text container))
          label-value (fn [label] (get texts (inc (.indexOf texts label))))]
      (is (some #{"Bought 3 HYPE"} texts) "still a buy, never a liquidation title")
      (is (some #{"Filled against a liquidation"} texts))
      (is (some #(str/ends-with? % "Your position was not liquidated.") texts))
      (is (= "0x96a7…79df" (label-value "Liquidated account")))
      (is (= "11.60" (label-value "Avg mark")))
      (is (= "0.72% · $0.25" (label-value "Better than mark"))))))

(deftest a-plain-buy-card-has-no-liquidation-block-test
  (let [{:keys [container chart-obj opts] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts)
    (hover! env (:id buy-group))
    (is (not (str/includes? (card-text container) "liquidation")))))

(deftest counterparty-liquidation-card-copy-test
  (is (= "Filled against a liquidation" (trade-card/counterparty-liquidation-title {:count 2} 2)))
  (is (= "1 of 2 fills against a liquidation" (trade-card/counterparty-liquidation-title {:count 1} 2)))
  (is (= "3 accounts" (trade-card/liquidated-accounts-text ["0xa" "0xb" "0xc"])))
  (is (= "0.10% · $1.22" (trade-card/improvement-text {:improvement-usd -1.2230 :improvement-pct -0.1020})))
  (is (= "—" (trade-card/improvement-text {}))))

(deftest fees-under-a-cent-keep-their-digits-and-never-read-minus-zero-test
  (is (= "-$0.0035" (trade-card/format-fee -0.0035 "USDC")) "maker rebate")
  (is (= "$0.0012" (trade-card/format-fee 0.0012 "USDC")))
  (is (= "$0.00" (trade-card/format-fee -0.00001 "USDC")))
  (is (= "$1.25" (trade-card/format-fee 1.2512 "USDC")))
  (is (= "0.5 HYPE" (trade-card/format-fee 0.5 "HYPE"))))

(deftest older-fills-are-requested-only-near-the-visible-range-test
  (let [{:keys [container chart chart-obj opts subs*]} (setup)
        visible* (atom #js {:from 1700500000 :to 1700600000})
        requested* (atom [])
        opts* (assoc opts
                     :history-hold-ms 0
                     :older-fills-end-ms 1699999999999
                     :on-request-older-fills #(swap! requested* conj %))]
    (aset (.timeScale chart) "getVisibleRange" (fn [] @visible*))
    (testing "the visible range and one more screen to its left are covered"
      (trade-layer/sync-chart-trades! chart-obj container chart-trades opts*)
      (is (= [] @requested*)))
    (testing "scrolling back to within a screen of the covered edge asks for the next page once"
      (reset! visible* #js {:from 1700050000 :to 1700150000})
      ((:range @subs*) nil)
      ((:range @subs*) nil)
      (trade-layer/sync-chart-trades! chart-obj container chart-trades opts*)
      (is (= [1699999999999] @requested*)))
    (testing "the next page is requested on sync while the edge is still near"
      (trade-layer/sync-chart-trades! chart-obj container chart-trades
                                      (assoc opts* :older-fills-end-ms 1699990000000))
      (is (= [1699999999999 1699990000000] @requested*)))
    (testing "nothing is requested before the chart has data"
      (reset! visible* nil)
      (trade-layer/sync-chart-trades! chart-obj container chart-trades
                                      (assoc opts* :older-fills-end-ms 1699980000000))
      (is (= 2 (count @requested*))))))

(deftest an-open-card-picks-up-a-coin-label-that-resolves-later-test
  (let [{:keys [container chart-obj opts] :as env} (setup)]
    (trade-layer/sync-chart-trades! chart-obj container chart-trades (assoc opts :coin-label "@107"))
    (click! env (:id buy-group))
    (is (str/includes? (card-text container) "Bought 3 @107"))
    (trade-layer/sync-chart-trades! chart-obj container chart-trades (assoc opts :coin-label "HYPE"))
    (is (str/includes? (card-text container) "Bought 3 HYPE"))))

(deftest older-fills-wait-out-the-page-load-burst-test
  (let [{:keys [container chart chart-obj opts]} (setup)
        now* (atom 1000)
        timers* (atom [])
        cleared* (atom [])
        requested* (atom [])
        opts* (assoc opts
                     :history-hold-ms 30000
                     :now-ms-fn #(deref now*)
                     :set-timeout-fn (fn [f ms] (swap! timers* conj [f ms]) (count @timers*))
                     :clear-timeout-fn #(swap! cleared* conj %)
                     :older-fills-end-ms 1699999999999
                     :on-request-older-fills #(swap! requested* conj %))]
    (aset (.timeScale chart) "getVisibleRange" (fn [] #js {:from 1699900000 :to 1700000000}))
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts*)
    (is (= [] @requested*) "held while the page-load burst runs")
    (is (= [30000] (mapv second @timers*)) "one re-check scheduled for the end of the hold")
    (reset! now* 11000)
    (trade-layer/sync-chart-trades! chart-obj container chart-trades opts*)
    (is (= 1 (count @timers*)) "later syncs do not stack timers")
    (reset! now* 31000)
    ((ffirst @timers*))
    (is (= [1699999999999] @requested*) "requested when the hold ends")
    (testing "clearing the layer cancels a pending hold"
      (let [{:keys [container chart chart-obj opts]} (setup)]
        (aset (.timeScale chart) "getVisibleRange" (fn [] #js {:from 1699900000 :to 1700000000}))
        (reset! timers* [])
        (trade-layer/sync-chart-trades! chart-obj container chart-trades (merge opts* (select-keys opts [:create-primitive :document])))
        (trade-layer/clear-chart-trades! chart-obj)
        (is (= [1] @cleared*))))))
