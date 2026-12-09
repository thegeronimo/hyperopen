(ns hyperopen.portfolio.optimizer.domain.history-series
  (:require [hyperopen.portfolio.metrics.history :as metrics-history]
            [hyperopen.portfolio.optimizer.domain.math :as math]
            [hyperopen.portfolio.optimizer.domain.return-plausibility :as plausibility]))

(def year-days
  365.2425)

(def ^:private sparse-density-threshold
  0.5)

(def ^:private sparse-median-dt-days-threshold
  3)

(def ^:private base-risk-estimation
  {:dense-block-calendar :daily
   :sparse-policy :pairwise-interval-aggregation
   :sparse-correlation-shrinkage true})

(defn- pair-return
  "Simple return implied by a [previous current] row pair, or nil when either
  close is unusable."
  [[previous current]]
  (let [previous-close (:close previous)
        current-close (:close current)]
    (when (and (math/finite-number? previous-close)
               (math/finite-number? current-close)
               (pos? previous-close)
               (pos? current-close))
      (- (/ current-close previous-close) 1))))

(defn- contaminated-pairs
  "Set of pair indices to discard because an implausible return implicates one
  of their prices. Expected returns and their intervals come from one pass over
  the pairs (`return-observations`), so they always pair up index by index."
  [pairs]
  (plausibility/contaminated-pair-indices (mapv pair-return pairs)))

(defn implausible-observations
  "[{:time-ms t :return r} ...] for every pair of `rows` whose implied return
  breaks the plausibility bound. This is the EVIDENCE - the bars that actually
  exceeded the bound - not the full discard set, which also covers the adjoining
  pairs that share a suspect price. Reported so a caller can name what happened
  instead of shortening the series silently."
  [rows]
  (->> (partition 2 1 rows)
       (keep (fn [[_ current :as pair]]
               (let [value (pair-return pair)]
                 (when (plausibility/implausible-return? value)
                   {:time-ms (:time-ms current)
                    :return value}))))
       vec))

(declare pair-interval)

(defn return-intervals
  [rows]
  (let [pairs (partition 2 1 rows)
        contaminated (contaminated-pairs pairs)]
    (->> pairs
         (keep-indexed (fn [idx pair] (when-not (contaminated idx) pair)))
         (keep pair-interval)
         vec)))

(defn pair-return-vector
  "One entry per [previous current] pair of `rows`: the pair's simple return, or
  nil when a close is unusable or the pair shares a price with an implausible
  return. Aligned with the pairs, so several series sampled on the same times
  can keep only the pairs every one of them can use."
  [rows]
  (let [pairs (partition 2 1 rows)
        contaminated (contaminated-pairs pairs)]
    (into []
          (map-indexed (fn [idx pair] (when-not (contaminated idx) (pair-return pair))))
          pairs)))

(defn simple-return-series
  [rows]
  (filterv some? (pair-return-vector rows)))

(defn- pair-interval
  [[previous current]]
  (let [start-ms (:time-ms previous)
        end-ms (:time-ms current)
        dt-days (when (and (number? start-ms) (number? end-ms))
                  (/ (- end-ms start-ms) metrics-history/day-ms))
        dt-years (when (math/finite-number? dt-days) (/ dt-days year-days))]
    (when (and (math/finite-number? dt-years) (pos? dt-years))
      {:start-ms start-ms :end-ms end-ms :dt-days dt-days :dt-years dt-years})))

(defn return-observations
  "[{:return r :interval {...}} ...] for the pairs of `rows` that carry both a
  usable return and a positive time step, so each expected-return observation
  is annualized over the interval it was earned in."
  [rows]
  (let [pairs (vec (partition 2 1 rows))]
    (into []
          (keep-indexed (fn [idx value]
                          (when (some? value)
                            (when-let [interval (pair-interval (nth pairs idx))]
                              {:return value :interval interval}))))
          (pair-return-vector rows))))

(defn- expected-return-intervals?
  [intervals]
  (and (seq intervals)
       (<= 1 (reduce + 0 (map :dt-days intervals)))
       (every? (fn [{:keys [dt-days]}]
                 (and (math/finite-number? dt-days)
                      (pos? dt-days)))
               intervals)))

(defn- median
  [values]
  (when (seq values)
    (let [sorted (vec (sort values))
          n (count sorted)
          mid (quot n 2)]
      (if (odd? n)
        (nth sorted mid)
        (/ (+ (nth sorted (dec mid))
              (nth sorted mid))
           2)))))

(defn cadence-summary
  [rows]
  (let [rows* (vec rows)
        intervals (return-intervals rows*)
        interval-days (mapv :dt-days intervals)
        observations (count rows*)
        interval-count (count intervals)
        elapsed-days (when (> observations 1)
                       (/ (- (:time-ms (last rows*))
                             (:time-ms (first rows*)))
                          metrics-history/day-ms))
        density-vs-daily (cond
                           (and (math/finite-number? elapsed-days)
                                (pos? elapsed-days))
                           (/ interval-count elapsed-days)

                           (pos? interval-count)
                           1

                           :else
                           0)
        median-dt-days (median interval-days)
        max-dt-days (when (seq interval-days)
                      (apply max interval-days))
        sparse? (and (pos? interval-count)
                     (or (> (or median-dt-days 0)
                            sparse-median-dt-days-threshold)
                         (< density-vs-daily
                            sparse-density-threshold)))]
    {:observations observations
     :interval-count interval-count
     :elapsed-days elapsed-days
     :median-dt-days median-dt-days
     :max-dt-days max-dt-days
     :density-vs-daily density-vs-daily
     :sparse? sparse?
     :kind (if sparse? :sparse :dense)}))

(defn risk-estimation
  [cadence-by-instrument]
  (when (seq cadence-by-instrument)
    (assoc base-risk-estimation
           :kind (if (some (fn [[_ cadence]]
                             (:sparse? cadence))
                           cadence-by-instrument)
                   :mixed-frequency
                   :aligned-frequency))))

(defn native-history-metadata
  ([rows-by-instrument]
   (native-history-metadata rows-by-instrument nil))
  ([rows-by-instrument expected-rows-by-instrument]
   (let [raw-price-series-by-instrument (into {}
                                             (keep (fn [[instrument-id rows]]
                                                     (when (seq rows)
                                                       [instrument-id (vec rows)])))
                                             rows-by-instrument)
         cadence-by-instrument (into {}
                                     (map (fn [[instrument-id rows]]
                                            [instrument-id (cadence-summary rows)]))
                                     raw-price-series-by-instrument)
         expected-return-rows-by-instrument
         (into {}
               (map (fn [[instrument-id raw-rows]]
                      [instrument-id
                       (let [expected-rows (get expected-rows-by-instrument instrument-id)]
                         (if (seq expected-rows)
                           (vec expected-rows)
                           raw-rows))]))
               raw-price-series-by-instrument)
         observations-by-instrument
         (into {}
               (keep (fn [[instrument-id rows]]
                       (let [observations (return-observations rows)]
                         (when (expected-return-intervals? (mapv :interval observations))
                           [instrument-id observations]))))
               expected-return-rows-by-instrument)
         expected-return-series-by-instrument
         (into {} (map (fn [[id observations]] [id (mapv :return observations)])) observations-by-instrument)
         expected-return-intervals-by-instrument
         (into {} (map (fn [[id observations]] [id (mapv :interval observations)])) observations-by-instrument)]
     {:raw-price-series-by-instrument raw-price-series-by-instrument
      :cadence-by-instrument cadence-by-instrument
     :expected-return-series-by-instrument expected-return-series-by-instrument
     :expected-return-intervals-by-instrument expected-return-intervals-by-instrument
     :risk-estimation (risk-estimation cadence-by-instrument)})))

(defn native-history-metadata-for-series
  [eligible-series]
  (native-history-metadata
   (into {}
         (keep (fn [{:keys [instrument-id series]}]
                 (when (seq (:points series))
                   [instrument-id (:points series)])))
         eligible-series)))
