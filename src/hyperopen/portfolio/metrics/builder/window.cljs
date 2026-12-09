(ns hyperopen.portfolio.metrics.builder.window
  (:require [hyperopen.portfolio.metrics.builder.core :as core]
            [hyperopen.portfolio.metrics.drawdown :as drawdown]
            [hyperopen.portfolio.metrics.history :as history]
            [hyperopen.portfolio.metrics.returns :as returns]))

(defn- geometric-factor-at
  [{t0 :time-ms f0 :factor} {t1 :time-ms f1 :factor} time-ms]
  (when (and (history/finite-number? f0)
             (history/finite-number? f1)
             (pos? f0)
             (pos? f1)
             (< t0 time-ms t1))
    (* f0 (js/Math.pow (/ f1 f0)
                       (/ (- time-ms t0) (- t1 t0))))))

(defn- boundary-row
  [anchor-row first-window-row threshold-ms]
  (if-let [factor (geometric-factor-at anchor-row first-window-row threshold-ms)]
    {:time-ms threshold-ms
     :percent (* 100 (- factor 1))
     :factor factor
     :base-gap-ms (- (:time-ms first-window-row) (:time-ms anchor-row))}
    anchor-row))

(def ^:private max-exact-base-gap-ms
  "The widest gap between the samples around a window's boundary for which the
  interpolated base still counts as observed: two days, so a daily series that
  misses a day is not flagged."
  (* 2 history/day-ms))

(defn- estimated-base?
  "True when a window's base was interpolated between samples further apart
  than `max-exact-base-gap-ms`, so its return depends on how the balance moved
  between them."
  [window-rows]
  (let [gap-ms (:base-gap-ms (first window-rows))]
    (and (number? gap-ms)
         (> gap-ms max-exact-base-gap-ms))))

(defn- window-status
  [window-rows status]
  (if (and (= :ok status) (estimated-base? window-rows))
    :low-confidence
    status))

(defn- window-reason
  [window-rows reason]
  (if (estimated-base? window-rows)
    :interpolated-window-base
    reason))

(defn- cumulative-rows-since-ms
  "The rows of a trailing window, led by its base. With `interpolate-base?`
  the base is the balance curve at the boundary, compounded geometrically
  between the samples on either side, so a sparse series does not count the
  return earned before the window. Otherwise the base is the last row before
  the boundary, as a daily row stands for its whole day."
  [rows threshold-ms interpolate-base?]
  (let [sorted-rows (->> rows
                         (filter (fn [{:keys [time-ms]}]
                                   (number? time-ms)))
                         (sort-by :time-ms)
                         vec)
        anchor-row (last (filter (fn [{:keys [time-ms]}]
                                   (< time-ms threshold-ms))
                                 sorted-rows))
        window-rows (filter (fn [{:keys [time-ms]}]
                              (>= time-ms threshold-ms))
                            sorted-rows)
        first-window-row (first window-rows)]
    (cond
      (and interpolate-base?
           anchor-row
           first-window-row
           (= threshold-ms (:time-ms first-window-row)))
      (vec window-rows)

      (and interpolate-base? anchor-row first-window-row)
      (vec (cons (boundary-row anchor-row first-window-row threshold-ms)
                 window-rows))

      (and anchor-row (seq window-rows))
      (vec (cons anchor-row window-rows))

      (seq window-rows)
      (vec window-rows)

      :else
      [])))

(defn- with-utc-months-offset
  [time-ms months]
  (let [date (js/Date. time-ms)]
    (.setUTCMonth date (+ (.getUTCMonth date) months))
    (.getTime date)))

(defn- with-utc-years-offset
  [time-ms years]
  (let [date (js/Date. time-ms)]
    (.setUTCFullYear date (+ (.getUTCFullYear date) years))
    (.getTime date)))

(defn- window-return-from-cumulative
  [rows]
  (when (>= (count rows) 2)
    (let [start-factor (:factor (first rows))
          end-factor (:factor (last rows))]
      (when (and (history/finite-number? start-factor)
                 (history/finite-number? end-factor)
                 (pos? start-factor))
        (- (/ end-factor start-factor) 1)))))

(defn- window-cagr-from-cumulative
  [rows]
  (returns/interval-cagr
   (history/cumulative-rows->irregular-intervals (core/cumulative-rows->pairs rows))))

(defn- window-span-days
  [rows]
  (if (>= (count rows) 2)
    (/ (- (:time-ms (last rows))
          (:time-ms (first rows)))
       history/day-ms)
    0))

(defn- window-anchor-ms
  [last-ms]
  (let [last-date (when (number? last-ms) (js/Date. last-ms))]
    {:month-start-ms (when last-date
                       (.getTime (js/Date. (.UTC js/Date
                                                (.getUTCFullYear last-date)
                                                (.getUTCMonth last-date)
                                                1))))
     :year-start-ms (when last-date
                      (.getTime (js/Date. (.UTC js/Date
                                               (.getUTCFullYear last-date)
                                               0
                                               1))))
     :m3-ms (when (number? last-ms) (with-utc-months-offset last-ms -3))
     :m6-ms (when (number? last-ms) (with-utc-months-offset last-ms -6))
     :y1-ms (when (number? last-ms) (with-utc-years-offset last-ms -1))
     :y3-ms (when (number? last-ms) (with-utc-months-offset last-ms -35))
     :y5-ms (when (number? last-ms) (with-utc-months-offset last-ms -59))
     :y10-ms (when (number? last-ms) (with-utc-years-offset last-ms -10))}))

(defn- cumulative-window
  [rows threshold-ms interpolate-base?]
  (if (number? threshold-ms)
    (cumulative-rows-since-ms rows threshold-ms interpolate-base?)
    []))

(defn build-window-context
  ([resolved-cumulative-rows gates]
   (build-window-context resolved-cumulative-rows gates {}))
  ([resolved-cumulative-rows gates {:keys [interpolate-base?]}]
   (let [window-since (fn [threshold-ms]
                        (cumulative-window resolved-cumulative-rows threshold-ms interpolate-base?))
         anchors (window-anchor-ms (some-> resolved-cumulative-rows last :time-ms))
         mtd-cumulative (window-since (:month-start-ms anchors))
         m3-cumulative (window-since (:m3-ms anchors))
         m6-cumulative (window-since (:m6-ms anchors))
         ytd-cumulative (window-since (:year-start-ms anchors))
         y1-cumulative (window-since (:y1-ms anchors))
         y3-cumulative (window-since (:y3-ms anchors))
         y5-cumulative (window-since (:y5-ms anchors))
         y10-cumulative (window-since (:y10-ms anchors))
         rolling-min-fraction (:rolling-min-fraction gates)]
     {:mtd-cumulative mtd-cumulative
      :m3-cumulative m3-cumulative
      :m6-cumulative m6-cumulative
      :ytd-cumulative ytd-cumulative
      :y1-cumulative y1-cumulative
      :y3-cumulative y3-cumulative
      :y5-cumulative y5-cumulative
      :y10-cumulative y10-cumulative
      :rolling-y3-ok? (>= (window-span-days y3-cumulative)
                          (* 3 365.2425 rolling-min-fraction))
      :rolling-y5-ok? (>= (window-span-days y5-cumulative)
                          (* 5 365.2425 rolling-min-fraction))
      :rolling-y10-ok? (>= (window-span-days y10-cumulative)
                           (* 10 365.2425 rolling-min-fraction))
      :all-time-cumulative-return (window-return-from-cumulative resolved-cumulative-rows)})))

(defn add-drawdown-and-window-metrics
  [acc {:keys [drawdown-stats
               drawdown-reliable?
               strategy-returns
               strategy-rows
               periods-per-year
               mtd-cumulative
               m3-cumulative
               m6-cumulative
               ytd-cumulative
               y1-cumulative
               y3-cumulative
               y5-cumulative
               y10-cumulative
               rolling-y3-ok?
               rolling-y5-ok?
               rolling-y10-ok?
               core-low-confidence?]}]
  (-> acc
      (core/assoc-metric-result :max-drawdown (:max-drawdown drawdown-stats)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :max-dd-date (:max-dd-date drawdown-stats)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :max-dd-period-start (:max-dd-period-start drawdown-stats)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :max-dd-period-end (:max-dd-period-end drawdown-stats)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :longest-dd-days (:longest-dd-days drawdown-stats)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :avg-drawdown (drawdown/avg-drawdown strategy-rows)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :avg-drawdown-days (drawdown/avg-drawdown-days strategy-rows)
                                (boolean drawdown-stats)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :recovery-factor (drawdown/recovery-factor strategy-returns)
                                (seq strategy-returns)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :ulcer-index (drawdown/ulcer-index strategy-returns)
                                (seq strategy-returns)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :serenity-index (drawdown/serenity-index strategy-returns)
                                (seq strategy-returns)
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-unavailable)
      (core/assoc-metric-result :calmar
                                (core/calmar strategy-returns periods-per-year)
                                drawdown-reliable?
                                (if drawdown-reliable? :ok :low-confidence)
                                :drawdown-reliability-gate-failed)
      (core/assoc-metric-result :mtd (window-return-from-cumulative mtd-cumulative)
                                (>= (count mtd-cumulative) 2)
                                (window-status mtd-cumulative :ok)
                                (window-reason mtd-cumulative :window-unavailable))
      (core/assoc-metric-result :m3 (window-return-from-cumulative m3-cumulative)
                                (>= (count m3-cumulative) 2)
                                (window-status m3-cumulative :ok)
                                (window-reason m3-cumulative :window-unavailable))
      (core/assoc-metric-result :m6 (window-return-from-cumulative m6-cumulative)
                                (>= (count m6-cumulative) 2)
                                (window-status m6-cumulative :ok)
                                (window-reason m6-cumulative :window-unavailable))
      (core/assoc-metric-result :ytd (window-return-from-cumulative ytd-cumulative)
                                (>= (count ytd-cumulative) 2)
                                (window-status ytd-cumulative :ok)
                                (window-reason ytd-cumulative :window-unavailable))
      (core/assoc-metric-result :y1 (window-return-from-cumulative y1-cumulative)
                                (>= (count y1-cumulative) 2)
                                (window-status y1-cumulative :ok)
                                (window-reason y1-cumulative :window-unavailable))
      (core/assoc-metric-result :y3-ann (window-cagr-from-cumulative y3-cumulative)
                                rolling-y3-ok?
                                (window-status y3-cumulative (core/core-status-token core-low-confidence?))
                                (if (and rolling-y3-ok? (not core-low-confidence?))
                                  (window-reason y3-cumulative :rolling-window-span-insufficient)
                                  :rolling-window-span-insufficient))
      (core/assoc-metric-result :y5-ann (window-cagr-from-cumulative y5-cumulative)
                                rolling-y5-ok?
                                (window-status y5-cumulative (core/core-status-token core-low-confidence?))
                                (if (and rolling-y5-ok? (not core-low-confidence?))
                                  (window-reason y5-cumulative :rolling-window-span-insufficient)
                                  :rolling-window-span-insufficient))
      (core/assoc-metric-result :y10-ann (window-cagr-from-cumulative y10-cumulative)
                                rolling-y10-ok?
                                (window-status y10-cumulative (core/core-status-token core-low-confidence?))
                                (if (and rolling-y10-ok? (not core-low-confidence?))
                                  (window-reason y10-cumulative :rolling-window-span-insufficient)
                                  :rolling-window-span-insufficient))))
