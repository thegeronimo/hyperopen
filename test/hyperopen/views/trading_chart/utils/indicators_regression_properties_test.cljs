(ns hyperopen.views.trading-chart.utils.indicators-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.indicators.structure :as structure]
            [hyperopen.views.trading-chart.core :as chart-core]
            [hyperopen.views.trading-chart.derived-cache :as derived-cache]
            [hyperopen.views.trading-chart.utils.chart-interop :as chart-interop]
            [hyperopen.views.trading-chart.utils.indicators :as indicators]))

(def ^:private candle-gen
  (gen/let [low (gen/choose 1 6)
            spread (gen/choose 0 5)]
    {:low low :high (+ low spread)}))

(def ^:private candles-gen
  (gen/fmap (fn [bars]
              (vec (map-indexed (fn [idx {:keys [low high]}]
                                  {:time (+ 1700000000 (* idx 60))
                                   :open low
                                   :high high
                                   :low low
                                   :close high
                                   :volume 1})
                                bars)))
            (gen/vector candle-gen 5 40)))

(defn- window
  [candles idx k]
  (map k (subvec candles (- idx 2) (+ idx 3))))

(defn- strict-extreme?
  [values center extreme-fn]
  (and (= center (apply extreme-fn values))
       (= 1 (count (filter #(= center %) values)))))

(defn- expected-fractals
  [candles]
  (vec
   (for [idx (range 2 (- (count candles) 2))
         kind [:fractal-high :fractal-low]
         :let [candle (nth candles idx)
               high? (= :fractal-high kind)
               center (if high? (:high candle) (:low candle))
               values (window candles idx (if high? :high :low))]
         :when (strict-extreme? values center (if high? max min))]
     {:time (:time candle)
      :kind kind
      :price center})))

(defn- marker-signature
  [marker]
  [(:time marker) (:position marker) (:shape marker)])

(defn- expected-signature
  [{:keys [time kind]}]
  (if (= :fractal-high kind)
    [time "aboveBar" "arrowDown"]
    [time "belowBar" "arrowUp"]))

(deftest williams-fractal-draws-markers-not-line-series-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [candles candles-gen]
                  (let [indicator (indicators/calculate-indicator :williams-fractal candles {})]
                    (and (= :overlay (:pane indicator))
                         (empty? (:series indicator))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest williams-fractal-marks-exactly-the-strict-window-extremes-above-and-below-bars-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [candles candles-gen]
                  (let [indicator (indicators/calculate-indicator :williams-fractal candles {})
                        expected (expected-fractals candles)]
                    (= (frequencies (map expected-signature expected))
                       (frequencies (map marker-signature (:markers indicator)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest williams-fractal-domain-markers-carry-the-matching-bar-extreme-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [candles candles-gen]
                  (let [markers (:markers (structure/calculate-structure-indicator :williams-fractal candles {}))
                        by-time (into {} (map (juxt :time identity) candles))]
                    (and (= (frequencies (map #(select-keys % [:time :kind :price]) (expected-fractals candles)))
                            (frequencies (map #(select-keys % [:time :kind :price]) markers)))
                         (every? (fn [{:keys [time kind price]}]
                                   (= price (get (get by-time time) (if (= :fractal-high kind) :high :low))))
                                 markers)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest williams-fractal-never-marks-the-first-or-last-two-bars-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [candles candles-gen]
                  (let [edge-times (set (concat (map :time (take 2 candles))
                                                (map :time (take-last 2 candles))))
                        markers (:markers (indicators/calculate-indicator :williams-fractal candles {}))]
                    (not-any? #(contains? edge-times (:time %)) markers))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-indicator-outputs-carry-every-williams-fractal-marker-to-the-chart-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [candles candles-gen
                               with-line-indicator? gen/boolean]
                  (derived-cache/reset-derived-cache!)
                  (let [active-indicators (cond-> {:williams-fractal {}}
                                            with-line-indicator? (assoc :sma {:period 3}))
                        outputs (binding [derived-cache/*calculate-indicator* indicators/calculate-indicator]
                                  (derived-cache/memoized-indicator-outputs candles :1d active-indicators true))
                        chart-markers (:indicator-markers outputs)]
                    (and (= (frequencies (map expected-signature (expected-fractals candles)))
                            (frequencies (map marker-signature chart-markers)))
                         (= (vec (:markers (indicators/calculate-indicator :williams-fractal candles {})))
                            chart-markers)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- js-marker-signature
  [marker]
  [(.-time marker) (.-position marker) (.-shape marker)])

(deftest main-series-marker-plugin-receives-every-williams-fractal-marker-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [candles candles-gen]
                  (let [delivered (atom nil)
                        attached-series (atom nil)
                        main-series #js {}
                        create-markers (fn [series _initial-markers]
                                         (reset! attached-series series)
                                         #js {:setMarkers (fn [markers] (reset! delivered markers))})
                        markers (:markers (indicators/calculate-indicator :williams-fractal candles {}))]
                    (chart-interop/set-main-series-markers! #js {:chart #js {:timeScale (fn [] #js {})}
                                                                 :mainSeries main-series}
                                                            markers
                                                            {:create-markers create-markers})
                    (and (identical? main-series @attached-series)
                         (some? @delivered)
                         (= (frequencies (map expected-signature (expected-fractals candles)))
                            (frequencies (map js-marker-signature (array-seq @delivered))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- callable-at-every-arity
  [f]
  (doseq [arity (range 1 7)]
    (aset f (str "cljs$core$IFn$_invoke$arity$" arity) f))
  f)

(def ^:private ignore-call
  (callable-at-every-arity (fn [& _] nil)))

(defn- fake-mounted-chart-obj
  []
  #js {:chart #js {:timeScale (fn [] #js {})}
       :mainSeries #js {}
       :volumeSeries #js {}
       :indicatorSeries #js []})

(defn- hiccup-on-render
  [node]
  (:replicant/on-render (second node)))

(defn- markers-delivered-on-mount
  [candles active-indicators]
  (let [chart-obj (fake-mounted-chart-obj)
        deliveries (atom [])
        return-chart-obj (callable-at-every-arity (fn [& _] chart-obj))]
    (derived-cache/reset-derived-cache!)
    (with-redefs [chart-interop/create-chart-with-volume-and-series! return-chart-obj
                  chart-interop/create-chart-with-indicators! return-chart-obj
                  chart-interop/create-legend! (callable-at-every-arity
                                                (fn [& _] #js {:update (fn [_] nil) :destroy (fn [] nil)}))
                  chart-interop/set-main-series-markers! (callable-at-every-arity
                                                          (fn [target markers & _]
                                                            (swap! deliveries conj [target markers])))
                  chart-interop/sync-baseline-base-value-subscription! ignore-call
                  chart-interop/sync-chart-trades! ignore-call
                  chart-interop/sync-position-overlays! ignore-call
                  chart-interop/sync-open-order-overlays! ignore-call
                  chart-interop/sync-vol-range-overlays! ignore-call
                  chart-interop/sync-volume-indicator-overlay! ignore-call
                  chart-interop/sync-chart-context-menu-overlay! ignore-call
                  chart-interop/sync-chart-navigation-overlay! ignore-call
                  chart-interop/apply-default-visible-range! ignore-call
                  chart-interop/apply-persisted-visible-range! (callable-at-every-arity
                                                                (fn [& _] (js/Promise.resolve nil)))
                  chart-interop/subscribe-visible-range-persistence! (callable-at-every-arity
                                                                      (fn [& _] (fn [] nil)))]
      (binding [derived-cache/*calculate-indicator* indicators/calculate-indicator
                chart-core/*schedule-chart-decoration-frame!* (fn [run-frame!]
                                                                (run-frame! nil)
                                                                :frame)]
        (let [canvas (chart-core/chart-canvas candles
                                              :candlestick
                                              active-indicators
                                              {:symbol "BTC" :timeframe-label "1D" :candle-data candles}
                                              :1d
                                              {:indicator-runtime-ready? true
                                               :series-options {:price-decimals 2}})]
          ((hiccup-on-render canvas) {:replicant/life-cycle :replicant.life-cycle/mount
                                      :replicant/node #js {}}))))
    {:chart-obj chart-obj
     :deliveries @deliveries}))

(deftest mounted-chart-canvas-sets-every-williams-fractal-marker-on-the-main-series-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [candles candles-gen
                               with-line-indicator? gen/boolean]
                  (let [active-indicators (cond-> {:williams-fractal {}}
                                            with-line-indicator? (assoc :sma {:period 3}))
                        {:keys [chart-obj deliveries]} (markers-delivered-on-mount candles active-indicators)
                        [target markers] (last deliveries)]
                    (and (= 1 (count deliveries))
                         (identical? chart-obj target)
                         (= (frequencies (map expected-signature (expected-fractals candles)))
                            (frequencies (map marker-signature markers)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
