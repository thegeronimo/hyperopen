(ns hyperopen.schema.chart-interop-contracts-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.schema.chart-interop-contracts :as chart-contracts]
            [hyperopen.views.trading-chart.derived-cache :as derived-cache]
            [hyperopen.views.trading-chart.utils.indicators :as indicators]))

(def ^:private indicator-ids
  (mapv :id (indicators/get-available-indicators)))

(def ^:private candle-step-gen
  (gen/tuple (gen/choose 1 1000)
             (gen/choose 0 50)
             (gen/choose 0 50)
             (gen/choose -50 50)
             (gen/choose 0 100000)))

(defn- steps->candles
  [start base steps]
  (reduce (fn [acc [dt up down drift volume]]
            (let [prev (peek acc)
                  open (if prev (:close prev) base)
                  close (max 1 (+ open drift))
                  high (+ (max open close) up)
                  low (max 0.5 (- (min open close) down))]
              (conj acc {:time (+ (if prev (:time prev) start) dt)
                         :open open
                         :high high
                         :low low
                         :close close
                         :volume volume})))
          []
          steps))

(def ^:private candles-gen
  (gen/let [start (gen/choose 1 1000000)
            base (gen/choose 50 500)
            steps (gen/one-of [(gen/vector candle-step-gen 0 3)
                               (gen/vector candle-step-gen 0 60)])]
    (steps->candles start base steps)))

(defn- passes-contract?
  [indicator]
  (= [indicator]
     (chart-contracts/assert-indicators! [indicator] {:boundary :test/regression-properties})))

(deftest calculated-indicators-satisfy-the-indicator-contract-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [indicator-id (gen/elements indicator-ids)
                               candles candles-gen]
                  (let [indicator (indicators/calculate-indicator indicator-id candles nil)]
                    (or (nil? indicator)
                        (passes-contract? indicator)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest sma-over-short-histories-satisfies-the-indicator-contract-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [period (gen/choose 2 3)
                               candles (gen/fmap (fn [steps] (steps->candles 1 100 steps))
                                                 (gen/vector candle-step-gen 4 12))]
                  (let [indicator (indicators/calculate-indicator :sma candles {:period period})]
                    (and (some? indicator)
                         (passes-contract? indicator)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest memoized-indicator-outputs-match-uncached-computation-and-validate-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [ids (gen/set (gen/elements indicator-ids) {:max-elements 3})
                               candles candles-gen
                               timeframe (gen/elements [:1m :1h :1d])]
                  (let [active (into {} (map (fn [id] [id nil])) ids)
                        calls (atom 0)
                        counting-calc (fn [id data config]
                                        (swap! calls inc)
                                        (indicators/calculate-indicator id data config))]
                    (derived-cache/reset-derived-cache!)
                    (binding [derived-cache/*calculate-indicator* counting-calc]
                      (let [first-out (derived-cache/memoized-indicator-outputs candles timeframe active true)
                            calls-after-first @calls
                            second-out (derived-cache/memoized-indicator-outputs candles timeframe active true)
                            expected (->> (sort-by name ids)
                                          (keep #(indicators/calculate-indicator % candles nil))
                                          vec)]
                        (and (= expected (:indicators-data first-out))
                             (= (vec (mapcat :series expected)) (:indicator-series first-out))
                             (= first-out second-out)
                             (= calls-after-first @calls)
                             (= expected (chart-contracts/assert-indicators!
                                          (:indicators-data first-out)
                                          {:boundary :test/regression-properties}))))))))]
    (derived-cache/reset-derived-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
