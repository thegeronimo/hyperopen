(ns hyperopen.portfolio.optimizer.domain.history-return-integrity-test
  "Returns reach the estimators intact and in step: each expected return is
   annualized over the interval it was earned in, dense columns pair returns
   from the same two timestamps, a corrupt print lasting several bars loses
   every return that touches it, wire points are read in time order, and a
   proxy basket is the one shown and is trusted only as far as it fits."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.metrics.history :as metrics-history]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2 :as api-v2]
            [hyperopen.portfolio.optimizer.application.history-loader.calendar :as calendar]
            [hyperopen.portfolio.optimizer.domain.history-assumption-proxy :as proxy]
            [hyperopen.portfolio.optimizer.domain.history-series :as history-series]
            [hyperopen.portfolio.optimizer.domain.return-plausibility :as plausibility]
            [hyperopen.portfolio.optimizer.domain.risk :as risk]
            [hyperopen.portfolio.optimizer.domain.risk-mixed-frequency :as mixed-frequency]))

(def ^:private day-ms metrics-history/day-ms)
(def ^:private d0 1748390400000)

(defn- day-rows [pairs]
  (mapv (fn [[t c]] {:time-ms (+ d0 (* t day-ms)) :close c}) pairs))

(defn- expected-observations [rows]
  (let [history (history-series/native-history-metadata {"X" rows})]
    [(get-in history [:expected-return-series-by-instrument "X"])
     (mapv #(/ (- (:end-ms %) d0) day-ms) (get-in history [:expected-return-intervals-by-instrument "X"]))]))

(deftest expected-returns-pair-with-their-own-intervals-test
  (testing "a zero close drops its pairs from the returns and the intervals alike"
    (let [[series ends] (expected-observations (day-rows [[0 100] [1 0] [2 101] [3 102]]))]
      (is (= 1 (count series) (count ends)))
      (is (= [3] ends))))
  (testing "a repeated timestamp: the return earned over no time is dropped, not shifted"
    (let [[series ends] (expected-observations (day-rows [[0 100] [0 101] [1 102] [2 nil]]))]
      (is (= [1] ends))
      (is (= [(- (/ 102 101) 1)] series)))))

(defn- dense-rows [corrupt-idx]
  (mapv (fn [idx] {:time-ms (+ d0 (* idx day-ms)) :close (if (= idx corrupt-idx) 40000 (+ 100 idx))})
        (range 12)))

(deftest dense-columns-span-the-same-timestamps-test
  (let [history (history-series/native-history-metadata
                 {"A" (dense-rows 3)
                  "B" (dense-rows 8)
                  "C" [{:time-ms d0 :close 50} {:time-ms (+ d0 (* 11 day-ms)) :close 51}]})
        {:keys [series-by-id]} (#'mixed-frequency/dense-native-return-series-by-id history ["A" "B"])
        result (risk/estimate-risk-model {:risk-model {:kind :ledoit-wolf-dense}
                                          :periods-per-year 365
                                          :history history})]
    (is (= ["A" "B"] (get-in result [:risk-estimation :dense-block-instrument-ids])))
    (is (= 5 (count (get series-by-id "A"))) "only the pairs both members can use")
    (is (= (get series-by-id "A") (get series-by-id "B"))
        "identical clean closes give identical columns: return k of each spans the same two days")))

(deftest a-corrupt-run-loses-every-return-it-touches-test
  (testing "a two-bar spike drops its exit leg"
    (is (= [] (history-series/simple-return-series (day-rows [[0 100] [1 40000] [2 40000] [3 100]])))))
  (testing "a longer spike drops every return through its exit leg and keeps the clean one after"
    (is (= [(- (/ 102 101) 1)]
           (history-series/simple-return-series
            (day-rows [[0 100] [1 101] [2 40000] [3 40400] [4 40000] [5 101] [6 102]])))))
  (testing "a run after an earlier print at the same bad level still drops its exit leg"
    (is (= [0]
           (history-series/simple-return-series
            (day-rows [[0 100] [1 100] [2 40000] [3 100] [4 100] [5 40000]
                       [6 40000] [7 40000] [8 40000] [9 100] [10 100]])))))
  (testing "two collapses several bars apart keep the clean returns between them"
    (is (= [(- (/ 101 100) 1) (- (/ 104 103) 1) (- (/ 105 104) 1)]
           (history-series/simple-return-series
            (day-rows [[0 100] [1 101] [2 0.25] [3 102] [4 103] [5 104] [6 105]
                       [7 0.26] [8 106] [9 107]]))))
    (is (= [(- (/ 101 100) 1) (- (/ 104 103) 1) (- (/ 105 104) 1)]
           (history-series/simple-return-series
            (day-rows [[0 100] [1 101] [2 0.25] [3 102] [4 103] [5 104] [6 105]
                       [7 0.26] [8 0.27] [9 0.26] [10 106] [11 107]])))
        "the second collapse lasting several bars"))
  (testing "a jump between two prints that each read the other's run as clean is still dropped"
    (let [returns (history-series/simple-return-series
                   (day-rows (map-indexed vector [40000 40000 40000 100 100 100 40000 40000 40000
                                                  100 100 100 40000 40000 40000 100 100])))]
      (is (not-any? #(>= (js/Math.abs %) 0.9) returns))))
  (testing "the point path drops the collapse leg before a rejected return"
    (let [points (mapv (fn [idx r] {:time-ms (inc idx) :return r}) (range) [0.01 -0.9999 9999.0 0.02 0.01])]
      (is (= {1 0.01 5 0.01} (calendar/point-return-map points)))))
  (testing "the point path drops both legs of a downward bar"
    (is (= {2 0.01} (calendar/point-return-map
                     [{:time-ms 1 :return nil} {:time-ms 2 :return 0.01} {:time-ms 3 :return -0.9975}
                      {:time-ms 4 :return 399} {:time-ms 5 :return 0.01}]))))
  (testing "a one-way crash that never reverts is kept"
    (is (= 3 (count (history-series/simple-return-series (day-rows [[0 100] [1 101] [2 30] [3 31]])))))
    (is (= #{} (plausibility/contaminated-indices [0.01 -0.7 0.02 0.01]))))
  (testing "an implausible jump with no revert drops only its neighbours"
    (is (= #{0 1 2} (plausibility/contaminated-indices [0.01 5.0 0.01 0.01 0.01])))))

(def ^:private btc-universe
  [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC" :optimizer-history/instrument-id "hl:perp:BTC"}])

(defn- normalized-btc [points]
  (api-v2/normalize-history-bundle
   {:universe btc-universe}
   {:contract_version "optimizer-history-api-v2" :request_id "rid" :dataset_version "dv" :status "partial"
    :series_by_instrument {"hl:perp:BTC" {:instrument_id "hl:perp:BTC" :lineage_kind "native"
                                          :series_kind "market_price" :points points
                                          :funding {:status "available" :annualized_carry 0}
                                          :warnings []}}
    :warnings []}))

(defn- daily-points [n]
  (mapv (fn [idx] {:time_ms (+ d0 (* idx day-ms)) :close (+ 100 idx)
                   :return (when (pos? idx) (/ 1 (+ 99 idx)))})
        (range n)))

(deftest wire-points-are-read-in-time-order-test
  (let [points (-> (daily-points 400) (update 0 dissoc :time_ms))
        aligned (api-v2/align-api-v2-history-inputs
                 {:universe btc-universe :api-v2-history (normalized-btc points) :min-observations 2})]
    (is (false? (get-in aligned [:cadence-by-instrument "perp:BTC" :sparse?]))
        "an untimed point no longer makes a daily series read as sparse")
    (is (= :aligned-frequency (get-in aligned [:risk-estimation :kind]))))
  (let [series-points (fn [points]
                        (->> (get-in (normalized-btc points) [:series-by-instrument])
                             vals first :points (mapv (juxt :time-ms :close))))]
    (is (= [[d0 100] [(+ d0 day-ms) 102] [(+ d0 (* 2 day-ms)) 103]]
           (series-points [{:time_ms (+ d0 (* 2 day-ms)) :close 103}
                           {:time_ms (+ d0 day-ms) :close 101}
                           {:time_ms d0 :close 100}
                           {:time_ms (+ d0 day-ms) :close 102}
                           {:time_ms "not-a-time" :close 999}]))
        "sorted, the later duplicate kept, the unparseable time dropped")))

(deftest a-duplicated-proxy-is-counted-once-test
  (let [ids ["perp:BTC" "perp:BTC" "perp:ETH"]]
    (is (= {"perp:BTC" 0.5 "perp:ETH" 0.5} (:weights (proxy/build-proxy-prior ids nil))))
    (is (= {"perp:BTC" 0.5 "perp:ETH" 0.5} (:final-beta (proxy/model-exposure {:proxy-ids ids}))))
    (let [prior (proxy/build-proxy-prior ids {"perp:BTC" 3 "perp:ETH" 1})]
      (is (= :user (:source prior)))
      (is (= [] (:warnings prior)))
      (is (= {"perp:BTC" 0.75 "perp:ETH" 0.25} (:weights prior))))))

(defn- alternating [n period] (mapv #(if (< (mod % (* 2 period)) period) 1 -1) (range n)))

(deftest confidence-describes-the-basket-blended-in-test
  (let [n 200
        x1 (alternating n 1)
        x2 (alternating n 2)
        hedged (proxy/model-exposure {:proxy-ids ["perp:A" "perp:B"]
                                      :regression-series {:x-returns (mapv (fn [a b] (- a (* 2 b))) x1 x2)
                                                          :proxy-returns-by-id {"perp:A" x1 "perp:B" x2}}})]
    (testing "a hedged fit clamped to a long-only basket is trusted only as far as the basket fits"
      (is (true? (get-in hedged [:regression :adjusted?])))
      (is (< 0.8 (get-in hedged [:regression :raw-r2])))
      (is (< (js/Math.abs (- 0.2 (get-in hedged [:regression :r2]))) 1e-9))
      (is (<= (:confidence-q hedged) (+ (proxy/confidence-q n 0.2) 1e-12))))
    (testing "a basket that only rescales the raw fit keeps its confidence"
      (let [levered (proxy/model-exposure {:proxy-ids ["perp:A" "perp:B"]
                                           :regression-series {:x-returns (mapv (fn [a b] (* 2 (+ a b))) x1 x2)
                                                               :proxy-returns-by-id {"perp:A" x1 "perp:B" x2}}})]
        (is (true? (get-in levered [:regression :adjusted?])))
        (is (= (get-in levered [:regression :raw-r2]) (get-in levered [:regression :r2])))))))
