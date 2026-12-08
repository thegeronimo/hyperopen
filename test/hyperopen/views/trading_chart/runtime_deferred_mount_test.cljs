(ns hyperopen.views.trading-chart.runtime-deferred-mount-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.views.trading-chart.runtime :as runtime]
            [hyperopen.views.trading-chart.runtime-state :as chart-runtime]
            [hyperopen.views.trading-chart.utils.chart-interop :as chart-interop]))

(def ^:private candle-data
  [{:time 1700000000 :open 100 :high 101 :low 99 :close 100 :volume 10}])

(defn- expose-arity!
  [f arity]
  (aset f (str "cljs$core$IFn$_invoke$arity$" arity) f)
  f)

(def ^:private noop-2 (expose-arity! (fn [_ _] nil) 2))

(def ^:private noop-3 (expose-arity! (fn [_ _ _] nil) 3))

(def ^:private noop-4 (expose-arity! (fn [_ _ _ _] nil) 4))

(defn- context
  [overrides]
  (merge {:candle-data candle-data
          :chart-type :candlestick
          :indicators-data []
          :indicator-series-data []
          :legend-meta {:symbol "BTC" :timeframe-label "1D" :candle-data candle-data}
          :legend-deps {}
          :series-options {:price-decimals 2}
          :selected-timeframe :1d
          :persistence-deps {:asset "BTC" :candles candle-data}
          :volume-visible? true
          :main-series-markers []
          :open-order-overlays []
          :overlay-deps {}
          :volume-indicator-deps {}
          :context-menu-deps {}
          :schedule-decoration-frame! (fn [_] :frame)
          :cancel-decoration-frame! (fn [_] nil)}
         overrides))

(defn- render!
  [ctx lifecycle node]
  ((runtime/chart-canvas-on-render ctx)
   {:replicant/life-cycle lifecycle
    :replicant/node node}))

(defn- fake-chart-obj
  [remove-calls]
  (let [time-scale (doto #js {}
                     (aset "getVisibleLogicalRange" (fn [] nil))
                     (aset "setVisibleLogicalRange" (fn [_] nil)))
        chart (doto #js {}
                (aset "timeScale" (fn [] time-scale))
                (aset "removeSeries" (fn [_] nil))
                (aset "remove" (fn [] (swap! remove-calls inc))))]
    (doto #js {}
      (aset "chart" chart)
      (aset "mainSeries" #js {:id "main"})
      (aset "volumeSeries" #js {:id "volume"})
      (aset "indicatorSeries" #js []))))

(defn- with-fake-interop
  [creations remove-calls series-data-calls f]
  (with-redefs [chart-interop/create-chart-with-volume-and-series!
                (expose-arity! (fn [container chart-type data _opts]
                                 (swap! creations conj [container chart-type data])
                                 (fake-chart-obj remove-calls))
                               4)
                chart-interop/create-legend!
                (expose-arity! (fn [_ _ _ _]
                                 #js {:update (fn [_] nil)
                                      :destroy (fn [] nil)})
                               4)
                chart-interop/sync-baseline-base-value-subscription! noop-2
                chart-interop/set-series-data!
                (expose-arity! (fn [_ data _ _]
                                 (swap! series-data-calls conj data))
                               4)
                chart-interop/set-volume-data! noop-2
                chart-interop/apply-default-visible-range! noop-2
                chart-interop/apply-persisted-visible-range!
                (expose-arity! (fn [_ _ _] (js/Promise.resolve nil)) 3)
                chart-interop/subscribe-visible-range-persistence! noop-3
                chart-interop/sync-position-overlays! noop-4
                chart-interop/sync-open-order-overlays! noop-4
                chart-interop/clear-chart-overlays! (fn [_] nil)
                chart-interop/clear-baseline-base-value-subscription! (fn [_] nil)]
    (f)))

(deftest chart-waits-for-the-candle-response-before-it-mounts-test
  (let [node #js {}
        creations (atom [])
        remove-calls (atom 0)
        series-data-calls (atom [])]
    (with-fake-interop
      creations remove-calls series-data-calls
      (fn []
        (render! (context {:candle-data [] :defer-mount? true})
                 :replicant.life-cycle/mount
                 node)
        (is (empty? @creations) "no chart is created while the candle request is pending")
        (is (= {:mount-deferred? true} (chart-runtime/get-state node)))

        (render! (context {:candle-data [] :defer-mount? true})
                 :replicant.life-cycle/update
                 node)
        (is (empty? @creations) "renders during the wait still create nothing")
        (is (empty? @series-data-calls))

        (render! (context {:defer-mount? false})
                 :replicant.life-cycle/update
                 node)
        (is (= [[node :candlestick candle-data]] @creations)
            "the chart is created with the candles that answered")
        (is (some? (:chart-obj (chart-runtime/get-state node))))
        (is (not (:mount-deferred? (chart-runtime/get-state node))))

        (render! (context {:defer-mount? false})
                 :replicant.life-cycle/update
                 node)
        (is (= 1 (count @creations)) "later renders update the mounted chart")
        (is (= [candle-data] @series-data-calls))

        (render! (context {:defer-mount? true})
                 :replicant.life-cycle/update
                 node)
        (is (= 1 (count @creations)) "a mounted chart is never torn down for a pending flag")

        (render! (context {}) :replicant.life-cycle/unmount node)
        (is (= 1 @remove-calls))
        (is (= {} (chart-runtime/get-state node)))))))

(deftest chart-mounts-immediately-when-candles-already-answered-test
  (let [node #js {}
        creations (atom [])
        remove-calls (atom 0)]
    (with-fake-interop
      creations remove-calls (atom [])
      (fn []
        (render! (context {:candle-data [] :defer-mount? false})
                 :replicant.life-cycle/mount
                 node)
        (is (= [[node :candlestick []]] @creations)
            "an answered but empty history still gets a chart")
        (render! (context {}) :replicant.life-cycle/unmount node)
        (is (= 1 @remove-calls))))))

(deftest unmounting-a-deferred-chart-host-only-clears-its-state-test
  (let [node #js {}
        creations (atom [])
        remove-calls (atom 0)]
    (with-fake-interop
      creations remove-calls (atom [])
      (fn []
        (render! (context {:defer-mount? true}) :replicant.life-cycle/mount node)
        (render! (context {:defer-mount? true}) :replicant.life-cycle/unmount node)
        (is (empty? @creations))
        (is (zero? @remove-calls))
        (is (= {} (chart-runtime/get-state node)))))))
