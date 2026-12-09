(ns hyperopen.strategies.application.replay
  "Replay of a sleeve's document over past zone weeks from hourly candles
  (HO-SPEC-015 section 10), pure.

  Each replayed run walks the document's schedule step by step through the
  same `cycle/apply-step` the live runner uses; snapshot and exit steps read
  the candle that opens at the step's instant, marked `:reconstructed`. The
  caller supplies the candles, the normalized markets and the instant."
  (:require [hyperopen.strategies.application.snapshots :as snapshots]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.schedule :as schedule]))

(def ^:private day-ms 86400000)
(def ^:private half-day-ms 43200000)

(defn week-anchors
  "The last `weeks` complete zone-week anchors strictly before the week
  containing `now-ms`, oldest first. Each is re-anchored from an instant half
  a day into its week, so a daylight-saving change never shifts a week."
  [document now-ms weeks]
  (let [zone (get-in document [:schedule :zone])
        current (schedule/week-anchor-ms zone now-ms)]
    (mapv (fn [i] (schedule/week-anchor-ms zone (+ (- current (* i 7 day-ms)) half-day-ms)))
          (range weeks 0 -1))))

(defn- step-payload
  "Reconstructed snapshots at the step's instant; a step declaring
  `:prior-volume` also gets each market's traded notional over that window of
  the previous week, from the same candles."
  [{:keys [document candles markets now-ms]} anchor step]
  (when (cycle/needs-read? step)
    (let [window (cycle/prior-window document anchor step)]
      {:markets markets
       :snapshots (into {}
                        (keep (fn [coin]
                                (when-let [snapshot (snapshots/candle->snapshot (get candles coin) (:at-ms step))]
                                  [coin (cond-> snapshot
                                          window (assoc :prior-volume-usd
                                                        (snapshots/candles->prior-volume
                                                         (get candles coin) (:from-ms window) (:to-ms window))))])))
                        (keys markets))
       :provenance :reconstructed
       :read-at-ms now-ms})))

(defn replay-run
  "One run of `sleeve` for the zone week at `anchor`, provenance `:replay`,
  advanced through every step of the schedule until it is terminal."
  [{:keys [document sleeve] :as inputs} anchor]
  (reduce (fn [run step]
            (if (contracts/terminal-run-state? (:state run))
              (reduced run)
              (cycle/apply-step document sleeve run step (step-payload inputs anchor step) (:at-ms step))))
          (cycle/new-run document sleeve anchor :replay)
          (cycle/timed-steps (:schedule document) anchor)))

(def reference-allocated-usd
  "What a replay sizes at when the sleeve has no allocation yet, so the bps
  column says what the strategy would have done rather than reading zero."
  10000)

(defn replay-sleeve
  "`sleeve` as the replay sizes it: its own allocation when it has one, the
  reference allocation otherwise."
  [sleeve]
  (if (pos? (or (:allocated-usd sleeve) 0))
    sleeve
    (assoc sleeve :allocated-usd reference-allocated-usd)))

(defn replay-runs
  "One replayed run per anchor in `week-anchors`. `candles` is `{coin [raw
  hourly candleSnapshot rows]}`, `markets` `{coin market}` normalized."
  [{:keys [week-anchors] :as inputs}]
  (let [inputs (update inputs :sleeve replay-sleeve)]
    (mapv #(replay-run inputs %) week-anchors)))
