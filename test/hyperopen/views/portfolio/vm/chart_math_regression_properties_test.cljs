(ns hyperopen.views.portfolio.vm.chart-math-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.chart.d3.model :as chart-model]
            [hyperopen.views.chart.tooltip-core :as tooltip-core]
            [hyperopen.views.portfolio.vm.chart :as vm-chart]
            [hyperopen.views.portfolio.vm.chart-math :as chart-math]
            [hyperopen.views.portfolio.vm.history :as vm-history]))

(def ^:private ratio-gen
  (gen/fmap #(/ % 1000) (gen/choose 0 1000)))

(def ^:private ratio-point-gen
  (gen/fmap (fn [[x y]] {:x-ratio x :y-ratio y})
            (gen/tuple ratio-gen ratio-gen)))

(defn- approx=
  [a b]
  (< (js/Math.abs (- a b)) 1e-9))

(defn- path-tokens
  [path]
  (str/split path #" "))

(deftest chart-line-path-is-direct-segments-through-each-point-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [points (gen/vector ratio-point-gen 2 30)]
                  (let [tokens (path-tokens (chart-math/chart-line-path points))
                        triples (partition 3 tokens)]
                    (and (= (* 3 (count points)) (count tokens))
                         (= "M" (ffirst triples))
                         (every? #(= "L" %) (map first (rest triples)))
                         (every? true?
                                 (map (fn [{:keys [x-ratio y-ratio]} [_ x y]]
                                        (and (< (js/Math.abs (- (js/parseFloat x) (* 100 x-ratio))) 5.1e-4)
                                             (< (js/Math.abs (- (js/parseFloat y) (* 100 y-ratio))) 5.1e-4)))
                                      points
                                      triples))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-line-path-single-point-extends-to-right-edge-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [point ratio-point-gen]
                  (let [tokens (path-tokens (chart-math/chart-line-path [point]))]
                    (and (= 6 (count tokens))
                         (= ["M" "L" "100"] [(nth tokens 0) (nth tokens 3) (nth tokens 4)])
                         (= (nth tokens 2) (nth tokens 5))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-line-path-is-nil-for-no-points-test
  (is (nil? (chart-math/chart-line-path [])))
  (is (nil? (chart-math/chart-line-path nil))))

(def ^:private time-series-gen
  (gen/bind (gen/set (gen/choose 0 100000) {:min-elements 1 :max-elements 30})
            (fn [times]
              (gen/fmap (fn [values]
                          (mapv (fn [t v] {:time-ms t :has-time-ms? true :value v})
                                (sort times)
                                values))
                        (gen/vector (gen/choose -500 500) (count times))))))

(def ^:private many-series-gen
  (gen/vector time-series-gen 2 4))

(deftest shared-time-domain-x-ratios-depend-only-on-time-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [series many-series-gen]
                  (let [all-points (vec (mapcat identity series))
                        times (map :time-ms all-points)
                        t-min (apply min times)
                        t-max (apply max times)
                        span (if (= t-min t-max) 1 (- t-max t-min))
                        y-domain (chart-math/chart-domain (map :value all-points))
                        time-domain (chart-math/shared-time-domain all-points)
                        normalized (mapv #(chart-math/normalize-chart-points % y-domain time-domain)
                                         series)]
                    (and (= {:min t-min :max t-max} time-domain)
                         (every? (fn [{:keys [time-ms x-ratio]}]
                                   (and (approx= x-ratio (/ (- time-ms t-min) span))
                                        (<= 0 x-ratio 1)))
                                 (mapcat identity normalized))
                         (every? (fn [pts]
                                   (apply <= (map :x-ratio pts)))
                                 normalized)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalized-points-at-equal-time-share-x-across-series-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [series many-series-gen]
                  (let [all-points (vec (mapcat identity series))
                        y-domain (chart-math/chart-domain (map :value all-points))
                        time-domain (chart-math/shared-time-domain all-points)
                        x-by-time (->> series
                                       (mapcat #(chart-math/normalize-chart-points % y-domain time-domain))
                                       (group-by :time-ms)
                                       vals
                                       (map #(set (map :x-ratio %))))]
                    (every? #(= 1 (count %)) x-by-time))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rows-of
  [series]
  (mapv (fn [{:keys [time-ms value]}] [time-ms value]) series))

(deftest portfolio-chart-model-places-every-series-on-one-time-axis-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [strategy time-series-gen
                               benchmark time-series-gen]
                  (let [model (vm-chart/build-chart-model
                               {:portfolio-ui {:chart-tab :returns}}
                               nil
                               :all
                               :month
                               {:selected-coins ["SPY"]}
                               {:strategy-cumulative-rows (rows-of strategy)
                                :benchmark-cumulative-rows-by-coin {"SPY" (rows-of benchmark)}})
                        times (map :time-ms (concat strategy benchmark))
                        t-min (apply min times)
                        t-max (apply max times)
                        span (if (= t-min t-max) 1 (- t-max t-min))
                        points (mapcat :points (:series model))]
                    (and (= 2 (count (:series model)))
                         (seq points)
                         (every? (fn [{:keys [time-ms x-ratio]}]
                                   (approx= x-ratio (/ (- time-ms t-min) span)))
                                 points)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hover-index-picks-point-with-nearest-x-ratio-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [x-ratios (gen/vector ratio-gen 2 30)
                               pointer ratio-gen
                               left (gen/choose 0 500)
                               width (gen/choose 50 2000)]
                  (let [points (mapv (fn [x] {:x-ratio x}) (sort x-ratios))
                        client-x (+ left (* pointer width))
                        idx (chart-model/hover-index client-x left width points)
                        distance #(js/Math.abs (- (:x-ratio %) pointer))
                        best (apply min (map distance points))]
                    (and (some? idx)
                         (<= (distance (nth points idx)) (+ best 1e-9))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest tooltip-benchmark-value-is-latest-point-at-or-before-hover-time-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [points time-series-gen
                               hover-time (gen/choose 0 100000)
                               hovered-index (gen/elements [nil 0])]
                  (let [prior (last (filter #(<= (:time-ms %) hover-time) points))
                        rows (tooltip-core/benchmark-rows
                              {:metric-kind :returns
                               :hover-time-ms hover-time
                               :hovered-index hovered-index
                               :series [{:id :benchmark-0 :coin "SPY" :points points}]}
                              {:format-benchmark-value identity})
                        expected (cond
                                   prior [(:value prior)]
                                   hovered-index [(:value (nth points hovered-index))]
                                   :else [])]
                    (= expected (mapv :value rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest tooltip-without-hover-index-or-hover-time-has-no-benchmark-rows-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [points time-series-gen
                               hover-time (gen/elements [nil js/NaN js/Infinity])]
                  (= []
                     (tooltip-core/benchmark-rows
                      {:metric-kind :returns
                       :hover-time-ms hover-time
                       :hovered-index nil
                       :series [{:id :benchmark-0 :coin "SPY" :points points}]}
                      {:format-benchmark-value identity}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private candle-points-gen
  (gen/bind (gen/set (gen/choose 0 200) {:min-elements 1 :max-elements 25})
            (fn [times]
              (gen/fmap (fn [closes]
                          (mapv (fn [t c] {:time-ms (* t 1000) :value c})
                                (sort times)
                                closes))
                        (gen/vector (gen/choose 1 1000) (count times))))))

(deftest benchmark-market-return-rows-are-anchored-percent-changes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [points candle-points-gen
                               anchor-pick (gen/choose 0 24)
                               end-pick (gen/choose 0 24)]
                  (let [anchor-point (nth points (mod anchor-pick (count points)))
                        anchor-ms (:time-ms anchor-point)
                        end-ms (+ anchor-ms (* 1000 end-pick))
                        rows (vm-history/benchmark-market-return-rows
                              points
                              {:anchor-time-ms anchor-ms :end-time-ms end-ms})
                        expected-later (filter #(and (> (:time-ms %) anchor-ms)
                                                     (<= (:time-ms %) end-ms))
                                               points)]
                    (and (= {:time-ms anchor-ms :value 0} (first rows))
                         (= (map :time-ms expected-later) (map :time-ms (rest rows)))
                         (every? true?
                                 (map (fn [{:keys [value]} row]
                                        (approx= (:value row)
                                                 (* 100 (- (/ value (:value anchor-point)) 1))))
                                      expected-later
                                      (rest rows)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- hover-tooltip-for
  [strategy benchmark hovered-index]
  (tooltip-core/build-hover-tooltip
   {:time-range :month
    :metric-kind :returns
    :hover-point (nth strategy hovered-index)
    :hovered-index hovered-index
    :series [{:id :strategy :points strategy}
             {:id :benchmark-0 :coin "SPY" :points benchmark}]}
   {:format-date identity
    :format-time identity
    :format-metric-value (fn [_metric-kind value] value)
    :format-benchmark-value identity}))

(defn- expected-benchmark-values-at
  [benchmark hover-time-ms hovered-index]
  (if-let [prior (last (filter #(<= (:time-ms %) hover-time-ms) benchmark))]
    [(:value prior)]
    (if-let [same-index-point (get benchmark hovered-index)]
      [(:value same-index-point)]
      [])))

(deftest hover-tooltip-reads-benchmark-at-hovered-strategy-time-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [strategy time-series-gen
                               benchmark time-series-gen
                               pick gen/nat]
                  (let [hovered-index (mod pick (count strategy))
                        hover-time-ms (:time-ms (nth strategy hovered-index))
                        tooltip (hover-tooltip-for strategy benchmark hovered-index)]
                    (= (expected-benchmark-values-at benchmark hover-time-ms hovered-index)
                       (mapv :value (:benchmark-values tooltip))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
