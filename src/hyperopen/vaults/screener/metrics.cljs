(ns hyperopen.vaults.screener.metrics
  "Screener metrics for one vault, computed through the same pipeline as the
  vault detail page's tear sheet so the numbers match what a user sees when
  they open the vault."
  (:require [hyperopen.portfolio.metrics :as portfolio-metrics]
            [hyperopen.vaults.detail.performance :as performance]
            [hyperopen.vaults.screener.model :as model]))

(def cached-portfolio-keys
  "vaultDetails only carries day/week/month/all-time windows; 3M/6M/1Y are
  derived from all-time exactly as the detail page derives them."
  [:day :week :month :all-time])

(defn cacheable-portfolio
  [portfolio]
  (into {}
        (keep (fn [k]
                (when-let [summary (get portfolio k)]
                  [k (select-keys summary [:accountValueHistory :pnlHistory])])))
        cached-portfolio-keys))

(defn strategy-cumulative-rows
  [details window]
  (let [returns-context (performance/returns-history-context nil details window)
        summary (performance/portfolio-summary details window)
        points (:returns (performance/chart-series-data nil summary (:summary returns-context)))]
    (performance/cumulative-rows points)))

(defn- never-under-water?
  "True when the daily-compounded return series the tear-sheet engine measures
  drawdowns on never falls below its peak. The engine reports such a series as
  a 0% drawdown under its reliability gate; a screen reads it as a firm 0%,
  since there is no drawdown whose size the gate could doubt.
  An intraday dip that recovers within the same UTC day is not a drawdown to
  the engine, so it is not one here either."
  [rows]
  (and (>= (count rows) 2)
       (let [daily-returns (map :return (portfolio-metrics/daily-compounded-returns rows))]
         (and (seq daily-returns)
              (not-any? neg? (portfolio-metrics/to-drawdown-series daily-returns))))))

(defn- with-zero-drawdown
  [values rows]
  (if (and (map? values)
           (contains? #{nil 0} (:max-drawdown values))
           (never-under-water? rows))
    (-> values
        (assoc :max-drawdown 0 :longest-dd-days 0)
        (update :metric-status assoc :max-drawdown :ok :longest-dd-days :ok))
    values))

(defn window-metrics
  "`details` is `{:portfolio {...}}` (normalized vaultDetails). Returns the
  screenable metric values, their tear-sheet statuses and the number of return
  points in the window."
  [details window]
  (let [rows (strategy-cumulative-rows details window)
        values (when (seq rows)
                 (-> (performance/compute-metrics-sync
                      (performance/build-metrics-request-data rows {} []))
                     :portfolio-values
                     (with-zero-drawdown rows)))]
    {:point-count (count rows)
     :values (select-keys (or values {}) model/metric-keys)
     :statuses (select-keys (or (:metric-status values) {}) model/metric-keys)}))
