(ns hyperopen.portfolio.optimizer.domain.optimizer-estimation-integrity-test
  "The estimates the solve reads match what was earned and what is shown: a
  return over a multi-day gap annualizes linearly, a calendar with gaps has
  fewer periods a year, the preview's expected returns are the solve's, a
  view naming an excluded asset is dropped rather than truncated, and a
  dragged exposure target reads back as dragged."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.metrics.history :as metrics-history]
            [hyperopen.portfolio.optimizer.application.engine.context :as engine-context]
            [hyperopen.portfolio.optimizer.application.history-loader.calendar :as calendar]
            [hyperopen.portfolio.optimizer.domain.black-litterman :as bl]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as policy]
            [hyperopen.portfolio.optimizer.domain.returns :as returns]
            [hyperopen.portfolio.optimizer.domain.risk :as risk]))

(def ^:private day-ms metrics-history/day-ms)

(defn- close? [a b]
  (and (number? a) (number? b)
       (<= (js/Math.abs (- a b)) (* 1e-9 (max 1 (js/Math.abs a) (js/Math.abs b))))))

(defn- calendar-history [series day-offsets]
  (let [cal (mapv #(* % day-ms) day-offsets)]
    {:return-series-by-instrument {"A" series}
     :return-intervals (calendar/return-intervals-for-calendar cal (vec (rest cal)))}))

(defn- ew-return-component [history]
  (get-in (returns/estimate-expected-returns {:return-model {:kind :ew-mean}
                                              :periods-per-year 365
                                              :history history})
          [:decomposition-by-instrument "A" :return-component]))

(deftest a-return-over-a-gap-annualizes-linearly-test
  (testing "+5% over two days is about +913% a year, not compounded to +7,400%"
    (let [component (ew-return-component (calendar-history [0.05] [0 2]))]
      (is (close? (/ (* 0.05 365.2425) 2) component))))
  (testing "one missing day barely moves a long daily estimate"
    (let [returns (vec (take 60 (cycle [-0.045 0.05])))
          offsets (vec (concat (range 0 31) (range 32 62)))
          with-gap (ew-return-component (calendar-history returns offsets))
          no-gap (ew-return-component (calendar-history returns (vec (range 61))))]
      (is (< (js/Math.abs (- with-gap no-gap)) 1)))))

(defn- interval [dt-days]
  {:dt-days dt-days :dt-years (/ dt-days 365.2425)})

(defn- wave [n phase amp]
  (mapv #(* amp (js/Math.sin (+ phase (* 1.7 %)))) (range n)))

(defn- sample-var [xs]
  (let [n (count xs)
        m (/ (reduce + xs) n)]
    (/ (reduce + (map #(* (- % m) (- % m)) xs)) (dec n))))

(defn- sample-covariance [history]
  (:covariance (risk/estimate-risk-model {:risk-model {:kind :sample-covariance}
                                          :periods-per-year 365
                                          :history history})))

(deftest a-calendar-with-gaps-has-fewer-periods-a-year-test
  (let [xs (wave 100 0.0 0.02)
        ys (wave 100 1.0 0.03)
        series {"a" xs "b" ys}]
    (testing "every tenth step spans two days: variance is per mean step, not per day"
      (let [intervals (mapv #(interval (if (zero? (mod % 10)) 2 1)) (range 100))
            mean-dt (/ (reduce + (map :dt-days intervals)) 100)]
        (is (close? (* (sample-var xs) (/ 365 mean-dt))
                    (get-in (sample-covariance {:return-series-by-instrument series
                                                :return-intervals intervals})
                            [0 0])))))
    (testing "a daily calendar is unchanged"
      (is (= (sample-covariance {:return-series-by-instrument series})
             (sample-covariance {:return-series-by-instrument series
                                 :return-intervals (mapv (fn [_] (interval 1)) (range 100))}))))))

(def ^:private series-abc
  {"A" [0.01 -0.02 0.03 0.01 -0.01 0.02]
   "B" [0.02 0.01 -0.01 0.00 0.01 -0.02]
   "C" [-0.01 0.02 0.01 -0.03 0.02 0.01]})

(def ^:private relative-view
  {:id "v1" :kind :relative :instrument-id "A" :comparator-instrument-id "C"
   :weights {"A" 1 "C" -1} :return 0.05 :confidence 0.8})

(defn- base-request [overrides]
  (merge {:universe [{:instrument-id "A"} {:instrument-id "B"} {:instrument-id "C"}]
          :risk-model {:kind :sample-covariance}
          :objective {:kind :minimum-variance}
          :constraints {:long-only? true :max-asset-weight 1.0}
          :periods-per-year 365
          :history {:return-series-by-instrument series-abc}
          :black-litterman-prior {:source :market-cap
                                  :weights-by-instrument {"A" 0.4 "B" 0.3 "C" 0.3}}}
         overrides))

(defn- shown-and-solved [request]
  (let [shown (engine-context/expected-return-inputs-by-instrument request)
        ctx (engine-context/optimization-context request)
        ids (get-in ctx [:risk-result :instrument-ids])]
    [ids (mapv #(get shown %) ids) (:expected-returns ctx)]))

(defn- same-returns? [shown solved]
  (and (= (count shown) (count solved)) (every? true? (map close? shown solved))))

(deftest the-preview-shows-the-solves-expected-returns-test
  (testing "a view on a blocklisted asset"
    (let [[ids shown solved] (shown-and-solved
                              (base-request {:return-model {:kind :black-litterman :views [relative-view]}
                                             :constraints {:long-only? true :max-asset-weight 1.0 :blocklist ["C"]}}))]
      (is (= ["A" "B"] ids))
      (is (same-returns? shown solved))))
  (testing "a view on an asset that has only a conservative assumption"
    (let [[ids shown solved] (shown-and-solved
                              (base-request {:return-model {:kind :black-litterman :views [relative-view]}
                                             :history {:return-series-by-instrument (dissoc series-abc "C")}
                                             :history-assumptions {"C" {:behavior :conservative :volatility 1.2
                                                                        :correlation-floor 0.75 :expected-return 0}}}))]
      (is (= ["A" "B" "C"] ids))
      (is (same-returns? shown solved))))
  (testing "a stated return under the historical mean"
    (let [[_ shown solved] (shown-and-solved
                            (base-request {:return-model {:kind :historical-mean}
                                           :history {:return-series-by-instrument (dissoc series-abc "C")}
                                           :history-assumptions {"C" {:behavior :conservative :volatility 1.2
                                                                      :correlation-floor 0.75 :expected-return 0.3}}}))]
      (is (same-returns? shown solved))
      (is (close? 0.3 (last shown))))))

(deftest a-view-naming-an-excluded-asset-is-dropped-test
  (let [inputs {:instrument-ids ["A" "B"]
                :covariance [[0.04 0.01] [0.01 0.09]]
                :prior-returns [0.1 0.05]}
        without-views (bl/posterior-returns (assoc inputs :views []))
        straddling (bl/posterior-returns (assoc inputs :views [relative-view]))]
    (is (= (:expected-returns without-views) (:expected-returns straddling))
        "a relative view is never read as an absolute view on A")
    (is (= [{:code :black-litterman-view-names-excluded-instrument :view-id "v1" :instrument-ids ["C"]}]
           (mapv #(select-keys % [:code :view-id :instrument-ids])
                 (filter #(= :black-litterman-view-names-excluded-instrument (:code %)) (:warnings straddling)))))))

(defn- drag [constraints gross-target]
  (policy/apply-point constraints {:gross-target gross-target :net-target 0}))

(deftest a-dragged-exposure-target-reads-back-as-dragged-test
  (let [banded {:gross-min 1.5 :gross-max 2.5 :net-min 0 :net-max 0 :net-band-pct 0}]
    (testing "dragging below the gross band narrows the band to the target"
      (let [low (drag banded 0.2)]
        (is (= 0.2 (:gross-target (policy/constraints->policy low))))
        (is (= {:gross-min 0.0 :gross-max 0.4} (select-keys low [:gross-min :gross-max])))
        (testing "and dragging back up keeps the narrowed band"
          (is (= {:gross-target 2.0 :gross-band 0.2}
                 (select-keys (policy/constraints->policy (drag low 2.0)) [:gross-target :gross-band]))))))
    (testing "dragging to zero leaves a ceiling, not a pin"
      (let [zero (drag banded 0)]
        (is (= 0.0 (:gross-max zero)))
        (is (not (contains? zero :gross-min)))
        (is (not (contains? (drag zero 2.0) :gross-min)))))
    (testing "a pinned gross stays pinned"
      (is (= {:gross-min 0.5 :gross-max 0.5}
             (select-keys (drag {:gross-min 1.0 :gross-max 1.0} 0.5) [:gross-min :gross-max])))))
  (testing "an off-grid net spread keeps the net target where it was put"
    (is (= 0.0 (:net-target (policy/constraints->policy
                             (drag {:gross-max 1 :net-min 0 :net-max 0.0001} 1)))))))
