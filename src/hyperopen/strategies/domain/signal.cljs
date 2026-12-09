(ns hyperopen.strategies.domain.signal
  "The signal table and the assumed-cost model of a run (HO-SPEC-015
  sections 4 to 6), pure.

  `build-signal-table` turns a run's universe and snapshots into the table a
  screen shows and the entry trades: eligibility (with failed reads given
  their own reason), targets under the document's weighting and optional
  per-market cap, contract sizes, the minimum-order drop, the margin
  ceiling and executable size at visible depth. `signal-skip-reason` says
  why a table must not be traded. The cost model charges each market half
  its signal spread, half its exit spread and a round-trip fee by growth
  mode when a document declares `:assumed-fee-bps`; otherwise the flat
  `:assumed-cost-bps` applies."
  (:require [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.expressions :as expressions]
            [hyperopen.strategies.domain.schedule :as schedule]
            [hyperopen.strategies.domain.sizing :as sizing]))

(def ^:private bps 10000)

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(def max-read-failure-fraction
  "A run whose snapshot reads failed for more than this share of its
  universe is skipped: excluding those markets would quietly shift the peer
  average every other signal is measured against."
  0.1)

(defn- resolve-map
  "Evaluate every expression-valued entry of `m` against `params`; literal
  entries pass through. An excluded value reads as nil."
  [m params]
  (into {}
        (map (fn [[k v]]
               (let [value (expressions/evaluate v {:row nil :params params})]
                 [k (if (expressions/excluded? value) nil value)])))
        m))

(defn resolved-policy
  [document params]
  (resolve-map (:order-policy document) params))

(defn resolved-risk-controls
  [document params]
  (resolve-map (:risk-controls document) params))

(defn snapshot-steps-before-entry
  "Ids of the snapshot steps listed before the entry step, in order."
  [document]
  (->> (schedule/steps-in-order (:schedule document))
       (take-while #(not= :enter (:kind %)))
       (filter #(= :snapshot (:kind %)))
       (mapv :id)))

(defn- ln-bps [a b]
  (when (and (finite? a) (finite? b) (pos? a) (pos? b))
    (* bps (js/Math.log (/ a b)))))

(defn frozen-universe
  "Coins of `markets` (`{coin market}`) in the document's universe, sorted."
  [document markets params]
  (vec (sort (map :coin (expressions/evaluate-universe document (vals markets) params)))))

(defn- universe-rows
  "One row per market in the run's universe, with the snapshots taken so far
  keyed by step id."
  [document run params]
  (let [markets (if-let [coins (:universe-coins run)]
                  (keep #(get (:markets run) %) coins)
                  (vals (:markets run)))
        universe (expressions/evaluate-universe document markets params)]
    (mapv (fn [market]
            {:coin (:coin market)
             :market market
             :snapshots (into {}
                              (keep (fn [[step-id by-coin]]
                                      (when-let [snapshot (get by-coin (:coin market))]
                                        [step-id snapshot])))
                              (:snapshots run))})
          universe)))

(defn- step-mid
  [row step-id]
  (get-in row [:snapshots step-id :mid]))

(defn- prior-volume-step
  "Id of the first snapshot step declaring `:prior-volume`, or nil."
  [document]
  (some #(when (and (= :snapshot (:kind %)) (:prior-volume %)) (:id %))
        (schedule/steps-in-order (:schedule document))))

(defn spread-bps
  "Quoted spread of a snapshot in bps of its mid, nil without both sides."
  [{:keys [bid ask mid]}]
  (when (and (finite? bid) (finite? ask) (finite? mid) (pos? mid) (>= ask bid))
    (* bps (/ (- ask bid) mid))))

(defn- read-failure
  "The first read error among the row's snapshots at `step-ids`, or nil. A
  market the venue no longer lists is not a read failure."
  [row step-ids]
  (some (fn [step-id]
          (let [snapshot (get-in row [:snapshots step-id])]
            (cond
              (and (:error snapshot) (not (:unlisted? snapshot))) (:error snapshot)
              (:prior-volume-error snapshot) (:prior-volume-error snapshot)
              :else nil)))
        step-ids))

(defn- table-row
  [reference-id signal-id volume-id row]
  (let [reference-mid (step-mid row reference-id)
        signal-mid (step-mid row signal-id)]
    (cond-> {:coin (:coin row)
             :market (:market row)
             :reference-mid reference-mid
             :signal-mid signal-mid
             :mid signal-mid
             :own-move-bps (ln-bps signal-mid reference-mid)
             :spread-bps (spread-bps (get-in row [:snapshots signal-id]))
             :book (get-in row [:snapshots signal-id])}
      volume-id (assoc :prior-volume-usd (get-in row [:snapshots volume-id :prior-volume-usd])))))

(defn- with-targets
  [rows targets]
  (mapv (fn [row target]
          (if (:excluded target)
            (assoc row :eligible? false :exclusion-reason (:excluded target) :target-usd 0)
            (assoc row
                   :eligible? true
                   :score (:score target)
                   :relative-move-bps (* bps (or (:transformed target) 0))
                   :share-uncapped (:share-uncapped target)
                   :share (:share target)
                   :target-usd (:target-usd target))))
        rows
        targets))

(defn- sized
  [row]
  (let [size (sizing/contracts-for-target (or (:target-usd row) 0) (:mid row) (get-in row [:market :sz-decimals]))]
    (assoc row :size size)))

(defn- executable
  [{:keys [size book] :as row} policy]
  (let [depth (if (pos? (or size 0)) (:ask-depth-within-bps book) (:bid-depth-within-bps book))
        cap (when (and (finite? depth) (pos? depth) (finite? (:depth-cap-fraction policy)))
              (* depth (:depth-cap-fraction policy)))
        magnitude (js/Math.abs (or size 0))
        executable-size (if cap (min magnitude cap) magnitude)]
    (assoc row :executable-size (if (neg? (or size 0)) (- executable-size) executable-size))))

(defn- finish-row
  [row]
  (cond-> (dissoc row :book)
    (:dropped row) (assoc :eligible? false :exclusion-reason (:dropped row) :size 0 :executable-size 0)))

(defn round-trip-fee-bps
  "Round-trip fee assumed for `market` in bps of notional: `:assumed-fee-bps`
  on a growth-mode market, `:fee-bps-without-growth-mode` elsewhere (falling
  back to `:assumed-fee-bps` when that is not declared)."
  [params market]
  (let [growth-fee (get params :assumed-fee-bps 0)]
    (if (or (:growth-mode? market) (not (finite? (get params :fee-bps-without-growth-mode))))
      growth-fee
      (get params :fee-bps-without-growth-mode))))

(defn- spread-or-fallback
  [params spread]
  (if (finite? spread) spread (get params :fallback-spread-bps 0)))

(defn per-market-cost?
  "True when the run's parameters choose the per-market cost model."
  [params]
  (finite? (get params :assumed-fee-bps)))

(defn expected-cost-bps
  "Expected round-trip cost of `rows` in bps of their gross target, weighting
  each market's spread at the signal snapshot plus its round-trip fee by its
  absolute target. nil without the per-market cost model or any target."
  [params rows]
  (when (per-market-cost? params)
    (let [weighted (keep (fn [{:keys [target-usd spread-bps market]}]
                           (let [w (js/Math.abs (or target-usd 0))]
                             (when (pos? w)
                               [w (+ (spread-or-fallback params spread-bps) (round-trip-fee-bps params market))])))
                         rows)
          total (reduce + 0 (map first weighted))]
      (when (pos? total)
        (/ (reduce + 0 (map (fn [[w c]] (* w c)) weighted)) total)))))

(defn build-signal-table
  "The signal table for the run's snapshots: `{:rows :eligible-count
  :minimum-count :enough? :excluded :read-failed-count :universe-count
  :gross-usd :cap :expected-cost-bps :projected-margin-usd :margin-scaled?
  :margin-factor}`. Rows carry `:coin :market :reference-mid :signal-mid
  :own-move-bps :relative-move-bps :prior-volume-usd :spread-bps
  :share-uncapped :share :target-usd :size :executable-size :eligible?
  :exclusion-reason`. A market whose snapshot read failed is excluded as
  `:read-failed`, never by the predicate its missing value would fail. Rows
  for markets excluded by eligibility or below the minimum order value stay
  in the table with their reason. Projected initial margin is each notional
  over the market's own maxLeverage, so at 1x a book uses about a tenth of
  equity and the margin ceiling binds only at high leverage."
  [document sleeve run]
  (let [params (:parameters run)
        [reference-id signal-id] (snapshot-steps-before-entry document)
        volume-id (prior-volume-step document)
        rows (universe-rows document run params)
        snapshot-ids (snapshot-steps-before-entry document)
        failed (into {} (keep (fn [row] (when-let [e (read-failure row snapshot-ids)] [(:coin row) e]))) rows)
        readable (remove #(contains? failed (:coin %)) rows)
        {:keys [eligible excluded minimum-count enough?]} (expressions/evaluate-eligibility document readable params)
        gross (contracts/sleeve-gross-usd sleeve (:allocated-usd run))
        {:keys [targets cap]} (expressions/evaluate-target-set document eligible gross params)
        policy (resolved-policy document params)
        risk (resolved-risk-controls document params)
        eligible-rows (->> (with-targets (mapv #(table-row reference-id signal-id volume-id %) eligible) targets)
                           (mapv sized)
                           sizing/drop-below-minimum)
        scaled (sizing/scale-to-margin-ceiling eligible-rows (:allocated-usd run)
                                               (:margin-ceiling-fraction risk))
        scaled-rows (mapv #(finish-row (executable % policy)) (:rows scaled))
        excluded* (into (mapv (fn [[coin e]] {:coin coin :reason :read-failed :error e}) failed) excluded)
        reasons (into {} (map (juxt :coin :reason)) excluded*)
        excluded-rows (mapv (fn [row]
                              (-> (table-row reference-id signal-id volume-id row)
                                  (dissoc :book)
                                  (assoc :eligible? false
                                         :exclusion-reason (get reasons (:coin row))
                                         :target-usd 0 :size 0 :executable-size 0)
                                  (cond-> (contains? failed (:coin row)) (assoc :read-error (get failed (:coin row))))))
                            (filter #(contains? reasons (:coin %)) rows))]
    {:rows (vec (sort-by :coin (into scaled-rows excluded-rows)))
     :eligible-count (count eligible)
     :minimum-count minimum-count
     :enough? enough?
     :excluded excluded*
     :universe-count (count rows)
     :read-failed-count (count failed)
     :gross-usd gross
     :cap cap
     :expected-cost-bps (expected-cost-bps params (filter :eligible? scaled-rows))
     :cost-ceiling-bps (:cost-ceiling-bps risk)
     :projected-margin-usd (if (:scaled? scaled)
                             (* (:factor scaled) (:projected-margin-usd scaled))
                             (:projected-margin-usd scaled))
     :margin-scaled? (:scaled? scaled)
     :margin-factor (:factor scaled)}))

(defn- fmt1 [x] (.toFixed x 1))

(defn signal-skip-reason
  "Why the run must not enter on this signal table, or nil: too many failed
  reads, too few eligible markets, or an expected round-trip cost above the
  cost ceiling (the fee check)."
  [{:keys [universe-count read-failed-count enough? eligible-count minimum-count
           expected-cost-bps cost-ceiling-bps]}]
  (cond
    (and (pos? (or universe-count 0))
         (> (/ (or read-failed-count 0) universe-count) max-read-failure-fraction))
    (str "Reads failed for " read-failed-count " of " universe-count
         " markets, more than " (js/Math.round (* 100 max-read-failure-fraction)) "%.")

    (not enough?)
    (str "Only " eligible-count " of the required " minimum-count " markets were eligible.")

    (and (finite? expected-cost-bps) (finite? cost-ceiling-bps) (> expected-cost-bps cost-ceiling-bps))
    (str "Expected round-trip cost " (fmt1 expected-cost-bps) " bps is above the ceiling of "
         (fmt1 cost-ceiling-bps) " bps.")

    :else nil))

(defn- position-cost-bps
  "Round-trip cost of one paper position in bps of its notional under the
  per-market model: half the signal spread, half the exit spread, the fee."
  [run signal-spreads {:keys [coin]}]
  (let [params (:parameters run)
        signal (get signal-spreads coin)
        exit (get-in run [:exit-spread-bps coin])
        market (get-in run [:markets coin])]
    (+ (/ (spread-or-fallback params signal) 2)
       (/ (spread-or-fallback params exit) 2)
       (round-trip-fee-bps params market))))

(defn paper-cost-usd
  "Assumed round-trip cost of a paper run's entries in USD."
  [run entries]
  (let [params (:parameters run)]
    (if (per-market-cost? params)
      (let [signal-spreads (into {} (map (juxt :coin :spread-bps)) (:signal-table run))]
        (reduce + 0 (map (fn [fill] (* (:usd fill) (/ (position-cost-bps run signal-spreads fill) bps))) entries)))
      (* (reduce + 0 (map :usd entries)) (/ (or (get params :assumed-cost-bps) 0) bps)))))
