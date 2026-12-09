(ns hyperopen.views.trading-chart.runtime-visible-range-restore-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.trading-chart.runtime :as runtime]
            [hyperopen.views.trading-chart.runtime-state :as chart-runtime]
            [hyperopen.views.trading-chart.utils.chart-interop :as chart-interop]))

(def ^:private threshold-bars 32)
(def ^:private day-sec 86400)
(def ^:private base-time-sec 1700000000)

(defn- expose-arity!
  [f arity]
  (aset f (str "cljs$core$IFn$_invoke$arity$" arity) f)
  f)

(def ^:private noop-2
  (expose-arity! (fn [_ _] nil) 2))

(def ^:private noop-4
  (expose-arity! (fn [_ _ _ _] nil) 4))

(defn- fake-chart-obj
  []
  (let [time-scale (doto #js {}
                     (aset "getVisibleLogicalRange" (fn [] nil)))
        chart (doto #js {}
                (aset "timeScale" (fn [] time-scale))
                (aset "removeSeries" (fn [_] nil))
                (aset "remove" (fn [] nil)))]
    (doto #js {}
      (aset "chart" chart)
      (aset "mainSeries" #js {:id "main"})
      (aset "volumeSeries" #js {:id "volume"})
      (aset "indicatorSeries" #js []))))

(defn- daily-candles
  [oldest-index count*]
  (vec (for [idx (range oldest-index (+ oldest-index count*))]
         {:time (+ base-time-sec (* idx day-sec))
          :open 100 :high 101 :low 99 :close 100 :volume 1000})))

(defn- render-context
  [candles]
  {:candle-data candles
   :chart-type :candlestick
   :indicators-data []
   :indicator-series-data []
   :legend-meta {:symbol "BTC" :timeframe-label "1D" :venue "Hyperopen" :candle-data candles}
   :legend-deps {}
   :series-options {:price-decimals 2}
   :selected-timeframe :1d
   :persistence-deps {:asset "BTC" :candles candles}
   :volume-visible? true
   :main-series-markers []
   :position-overlay nil
   :position-overlay-deps {}
   :open-order-overlays []
   :overlay-deps {}
   :volume-indicator-deps {}
   :context-menu-deps {}
   :schedule-decoration-frame! (fn [_] nil)
   :cancel-decoration-frame! (fn [_] nil)})

(defn- render!
  [node lifecycle candles]
  ((runtime/chart-canvas-on-render (render-context candles))
   {:replicant/life-cycle lifecycle
    :replicant/node node}))

(defn- with-recording-chart-runtime
  [{:keys [defaults* subscribe-opts* restore-opts*]} f]
  (let [chart-obj (fake-chart-obj)]
    (with-redefs [chart-interop/create-chart-with-volume-and-series!
                  (expose-arity! (fn [_ _ _ _] chart-obj) 4)
                  chart-interop/create-chart-with-indicators!
                  (expose-arity! (fn [_ _ _ _ _] chart-obj) 5)
                  chart-interop/create-legend!
                  (expose-arity! (fn [_ _ _ _] #js {:update (fn [_] nil) :destroy (fn [] nil)}) 4)
                  chart-interop/sync-baseline-base-value-subscription! noop-2
                  chart-interop/set-series-data! noop-4
                  chart-interop/set-volume-data! noop-2
                  chart-interop/set-indicator-data! noop-2
                  chart-interop/set-main-series-markers! noop-2
                  chart-interop/sync-position-overlays! noop-4
                  chart-interop/sync-open-order-overlays! noop-4
                  chart-interop/sync-volume-indicator-overlay! noop-4
                  chart-interop/sync-chart-context-menu-overlay! noop-4
                  chart-interop/sync-chart-navigation-overlay! noop-4
                  chart-interop/apply-default-visible-range!
                  (expose-arity! (fn [_ candles]
                                   (swap! defaults* conj (count candles))
                                   (when-let [notify (:on-visible-range-change! @subscribe-opts*)]
                                     (notify)))
                                 2)
                  chart-interop/apply-persisted-visible-range!
                  (expose-arity! (fn [_ _ opts]
                                   (swap! restore-opts* conj opts)
                                   (js/Promise.resolve false))
                                 3)
                  chart-interop/subscribe-visible-range-persistence!
                  (expose-arity! (fn [_ _ opts]
                                   (reset! subscribe-opts* opts)
                                   (fn [] nil))
                                 3)]
      (f))))

(def ^:private step-gen
  (gen/one-of [(gen/fmap (fn [k] [:prepend k]) (gen/choose 1 40))
               (gen/fmap (fn [k] [:append k]) (gen/choose 1 40))
               (gen/return [:interact])]))

(defn- next-window
  [{:keys [oldest count*]} [kind k]]
  (case kind
    :prepend {:oldest (- oldest k) :count* (+ count* k)}
    :append {:oldest oldest :count* (+ count* k)}
    {:oldest oldest :count* count*}))

(defn- restore!
  [model {:keys [oldest count*]}]
  (assoc model
         :defaults (conj (:defaults model) count*)
         :restore-count count*
         :restore-oldest oldest
         :interacted? false))

(defn- next-model
  [model window [kind]]
  (cond
    (= :interact kind) (assoc model :interacted? true)
    (and (< (:restore-count model) threshold-bars)
         (< (:oldest window) (:restore-oldest model))) (restore! model window)
    :else model))

(defn- runtime-matches-model?
  [node {:keys [defaults* subscribe-opts* restore-opts*]} model window]
  (let [allow-persist? (:allow-persist-fn @subscribe-opts*)
        allow-apply? (:allow-apply-fn (peek @restore-opts*))]
    (and (= (:defaults model) @defaults*)
         (= (count (:defaults model)) (count @restore-opts*))
         (= (:restore-count model) (count (:candles (peek @restore-opts*))) (peek @defaults*))
         (fn? allow-persist?)
         (= (>= (:count* window) threshold-bars) (allow-persist?))
         (fn? allow-apply?)
         (= (not (:interacted? model)) (allow-apply?))
         (= (:restore-count model)
            (:visible-range-restore-candle-count (chart-runtime/get-state node))))))

(defn- run-scenario
  [seed-count steps]
  (let [node #js {}
        recorders {:defaults* (atom []) :subscribe-opts* (atom nil) :restore-opts* (atom [])}]
    (with-recording-chart-runtime
     recorders
     (fn []
       (try
         (let [seed {:oldest 0 :count* seed-count}]
           (render! node :replicant.life-cycle/mount (daily-candles 0 seed-count))
           (loop [model (restore! {:defaults []} seed)
                  window seed
                  [step & more] steps
                  ok? (runtime-matches-model? node recorders model seed)]
             (if (or (not ok?) (nil? step))
               ok?
               (let [window* (next-window window step)
                     model* (next-model model window* step)]
                 (if (= :interact (first step))
                   ((:on-visible-range-change! @(:subscribe-opts* recorders)))
                   (render! node :replicant.life-cycle/update
                            (daily-candles (:oldest window*) (:count* window*))))
                 (recur model* window* more (runtime-matches-model? node recorders model* window*))))))
         (finally
           (chart-runtime/clear-state! node)))))))

(deftest restore-reruns-only-when-history-lands-before-a-partial-seed-and-seed-ranges-never-persist-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [seed-count (gen/choose 1 60)
                               steps (gen/vector step-gen 1 6)]
                  (run-scenario seed-count steps)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
