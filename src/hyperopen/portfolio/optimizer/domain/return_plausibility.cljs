(ns hyperopen.portfolio.optimizer.domain.return-plausibility
  "Physical bounds on a single period return, and on an estimated annualized
  volatility.

  Nothing between a served price bar and the covariance matrix used to bound
  the MAGNITUDE of a return - only its finiteness. One corrupt bar therefore
  reached the estimator intact, and under the default Ledoit-Wolf model it did
  not merely inflate its own asset: full shrinkage collapsed the covariance to
  a scaled identity and broadcast the poisoned variance onto every diagonal, so
  a levered crypto book reported 8,697.7% annualized volatility with every
  asset - equities and metals included - reading the same ~7,200%.

  The bounds here are measured, not guessed. Across 60 Hyperliquid perpetuals
  and 51,900 daily observations served by the production history backend on
  2026-08-23:

    median |r| 2.66% | p99 19.49% | p99.9 42.44% | p99.99 86.54% | max 126.1%
    observations over 100%: 4 | over 200%: 0 | over 1000%: 0
    per-asset annualized volatility: min 47%, median 110%, p95 188%, max 390%

  So `rejection-bound` clears every real bar in three years of data, while the
  corruption that prompted this namespace (a return near +300, i.e. +30,000%)
  sits 150x above it. `implausible-volatility-bound` sits 14x below the 7,200%
  that shipped and comfortably above the largest real asset.

  Policy, matching `domain.rebalance`'s treatment of an implausible favorable
  fill: a value past the rejection bound is DISCARDED and named, never rescaled
  or clamped. A clamped return is a plausible-looking number derived from data
  the system knows is wrong - the same dishonesty as the number this namespace
  exists to prevent. Values past `advisory-bound` are real (BOME did move 126%
  in a day) and are KEPT, with disclosure.

  All magnitudes are decimal fractions, matching the engine: 2.0 is +200%."
  (:require [hyperopen.portfolio.optimizer.domain.math :as math]))

(def rejection-bound
  "A single period simple return at or beyond this magnitude is treated as a
  data error and discarded. 2.0 = +/-200% in one bar."
  2.0)

(def advisory-bound
  "A single period simple return at or beyond this magnitude is kept but
  disclosed. 1.0 = +/-100% in one bar."
  1.0)

(def implausible-volatility-bound
  "An estimated ANNUALIZED volatility at or beyond this magnitude cannot be a
  market number and indicates a broken estimate. 5.0 = 500% annualized."
  5.0)

(defn implausible-return?
  "True when `value` is a finite return past `rejection-bound`. A non-finite
  value is NOT implausible here - existing finiteness guards own that case, and
  answering true would silently widen their behavior."
  [value]
  (and (math/finite-number? value)
       (>= (js/Math.abs value) rejection-bound)))

(defn extreme-return?
  "True when `value` is a finite return past `advisory-bound` but still inside
  `rejection-bound` - a real but remarkable move worth disclosing."
  [value]
  (and (math/finite-number? value)
       (>= (js/Math.abs value) advisory-bound)
       (not (implausible-return? value))))

(defn usable-return?
  "True when `value` is finite and inside `rejection-bound`. This is the
  predicate that replaces a bare finiteness check at every seam where returns
  enter a risk or return model."
  [value]
  (and (math/finite-number? value)
       (not (implausible-return? value))))

(defn implausible-volatility?
  "True when `value`, an annualized volatility, is finite and past
  `implausible-volatility-bound`."
  [value]
  (and (math/finite-number? value)
       (>= value implausible-volatility-bound)))

(defn- chainable?
  [value]
  (and (math/finite-number? value) (> value -1)))

(defn- off-level?
  [relative-level]
  (or (>= relative-level (+ 1 rejection-bound))
      (<= relative-level (/ 1 (+ 1 rejection-bound)))))

(defn- run-indices
  "Indices of the steps a corrupt run spans, walking from the flagged step at
  `idx` in direction `step` (1 forward, -1 backward) for as long as the chained
  level stays off the level on the far side of the flagged step. Nil unless the
  level comes back within the bound: an implausible jump that never reverts
  leaves no evidence of which side is the bad one, so only the immediate
  neighbours go."
  [returns idx step]
  (let [n (count returns)]
    (loop [k (+ idx step)
           level (if (pos? step) (+ 1 (nth returns idx)) (/ 1 (+ 1 (nth returns idx))))
           acc []]
      (cond
        (not (off-level? level)) acc
        (or (neg? k) (>= k n) (not (chainable? (nth returns k)))) nil
        :else (recur (+ k step)
                     (if (pos? step) (* level (+ 1 (nth returns k))) (/ level (+ 1 (nth returns k))))
                     (conj acc k))))))

(defn contaminated-indices
  "Indices to discard from a sequence of returns in which consecutive returns
  share a price: return i and return i+1 meet at one price, whether the
  sequence is [previous current] price pairs or a served return series.

  A single corrupt price produces TWO bad returns, not one: the move into it
  and the move back out. Only one of them breaks the bound - a price jumping to
  400x gives +40000% (rejected) and then -99.75% coming back, which is inside
  any sane bound yet just as poisonous to a variance; a price collapsing to
  near zero gives -99.99% first (kept on its own) and then +10000% (rejected).
  We cannot tell which side of a rejected return holds the bad price, so every
  return touching either side goes: i-1, i and i+1.

  A corrupt print can last several bars. From each rejected return the chained
  level is followed forward (a spike) and backward (a collapse) until it comes
  back within the bound of the level on the other side of the jump, and every
  return in between goes too. Nil, non-finite and total-loss values end a
  chain.

  One rejected return is one corrupt run, on one side of it. When the level
  comes back in both directions, a run whose closing step belongs to ANOTHER
  corrupt print is clean data that merely ends at that print, and is kept: two
  collapses ten bars apart must not take the nine clean bars between them. A
  closing step belongs to another print when it sits in another rejected
  return's i-1, i, i+1 sweep, or - for a print lasting several bars - inside
  the run that print keeps once the sweep has settled its own sides. When
  neither or both runs close that way the evidence does not pick a side, and
  both go. A run's closing step - the jump back to level - always goes: it is
  corrupt whichever level is the true one, so a run kept as clean never lets
  the jump into the next print through."
  [returns]
  (let [returns (vec returns)
        rejected (filterv #(implausible-return? (nth returns %)) (range (count returns)))
        runs-by-idx (into {}
                          (keep (fn [idx]
                                  (when (chainable? (nth returns idx))
                                    [idx {:forward (run-indices returns idx 1)
                                          :backward (run-indices returns idx -1)}])))
                          rejected)
        kept-runs (fn [stray?]
                    (into {}
                          (map (fn [[idx {:keys [forward backward]}]]
                                 (let [forward-stray? (and forward backward (stray? idx (peek forward)))
                                       backward-stray? (and forward backward (stray? idx (peek backward)))]
                                   [idx (cond
                                          (and forward-stray? (not backward-stray?)) backward
                                          (and backward-stray? (not forward-stray?)) forward
                                          :else (concat forward backward))])))
                          runs-by-idx))
        in-other-sweep? (fn [idx closing]
                          (and (some? closing)
                               (some #(and (not= % idx) (<= (dec %) closing (inc %))) rejected)))
        settled (kept-runs in-other-sweep?)
        in-other-print? (fn [idx closing]
                          (or (in-other-sweep? idx closing)
                              (some (fn [[other run]]
                                      (and (not= other idx) (some #{closing} run)))
                                    settled)))]
    (into #{}
          (concat (mapcat (fn [idx] [(dec idx) idx (inc idx)]) rejected)
                  (mapcat val (kept-runs in-other-print?))
                  (mapcat (fn [{:keys [forward backward]}]
                            (keep peek [forward backward]))
                          (vals runs-by-idx))))))

(defn contaminated-return-indices
  "Indices to discard from a sequential return series in which the return at
  index i was computed from the price at i and the price at i-1. See
  `contaminated-indices`."
  [returns]
  (contaminated-indices returns))

(defn contaminated-pair-indices
  "Indices to discard from a sequence of [previous current] price pairs, where
  pair i spans rows i and i+1. See `contaminated-indices`."
  [pair-returns]
  (contaminated-indices pair-returns))

(defn rejected-observation-warning
  "Warning for one discarded observation. `time-ms` may be nil when the seam
  has no timestamp (a per-instrument series with no shared calendar)."
  [instrument-id time-ms value]
  (cond-> {:code :implausible-return-observation
           :instrument-id instrument-id
           :return value
           :bound rejection-bound
           :message (str "A "
                         (.toFixed (* 100 value) 1)
                         "% single-bar return is not a market move. That bar "
                         "and the ones adjoining it were discarded before "
                         "estimating risk, because a corrupt price poisons "
                         "both the move into it and the move back out. Returns "
                         "beyond +/-"
                         (.toFixed (* 100 rejection-bound) 0)
                         "% are treated as bad data.")}
    (math/finite-number? time-ms)
    (assoc :time-ms time-ms)))

(defn extreme-observation-warning
  "Warning for one kept-but-remarkable observation."
  [instrument-id time-ms value]
  (cond-> {:code :extreme-return-observation
           :instrument-id instrument-id
           :return value
           :bound advisory-bound
           :message (str "A "
                         (.toFixed (* 100 value) 1)
                         "% single-bar return was kept as real, but it "
                         "dominates the risk estimate for this asset.")}
    (math/finite-number? time-ms)
    (assoc :time-ms time-ms)))
