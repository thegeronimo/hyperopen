(ns hyperopen.strategies.domain.cycle
  "The run state machine (HO-SPEC-015 sections 7 and 10), pure.

  A run is one pass of one sleeve through its document's schedule inside one
  zone week. Its record carries everything a screen or a reconciliation
  needs: `:steps-done`, a `:step-log`, the normalized `:markets`, one
  `:snapshots` map per snapshot step, the `:signal-table`, paper `:intents`,
  `:fills` and `:positions`, and the `:result`. The run id is derived from
  the sleeve id and the cycle id, so a reload or a second tab converges on
  the same run.

  `due-step` says which step the run should act on at an instant and whether
  it is live, missed or not yet due. The `apply-*` functions each take the
  run and return the run advanced by one step; none performs I/O. Steps of
  kind `:snapshot` and `:exit` need a payload read by the caller
  (`{:markets {coin market} :snapshots {coin snapshot} :provenance
  :read-at-ms}`); every other step is computed from the run itself.

  The universe is frozen on the run (`:universe-coins`) by the first snapshot
  that brings markets, so every later read, the signal and the exit work on
  the same markets even when the venue lists new ones mid-weekend.

  Paper fills: every intent fills in full at the step's mid. The assumed
  round-trip cost is charged at reconciliation, so a paper result is the
  rule's return net of the cost the research assumed, never a claim about
  fills on a live book. The signal table and the cost model live in
  `hyperopen.strategies.domain.signal`."
  (:require [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.orders :as orders]
            [hyperopen.strategies.domain.schedule :as schedule]
            [hyperopen.strategies.domain.signal :as signal]))

(def ^:private minute-ms 60000)
(def ^:private day-ms 86400000)
(def ^:private bps 10000)

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(defn run-id
  "Deterministic run id. Replay runs carry their own prefix so a replay of a
  week never overwrites, or blocks, the paper or live run of that week."
  ([sleeve-id cycle-id] (run-id sleeve-id cycle-id :paper))
  ([sleeve-id cycle-id provenance]
   (str (if (= :replay provenance) "replay-" "run-") sleeve-id "-" cycle-id)))

(defn resolved-parameters
  "Every declared parameter at the sleeve's value, else the document default."
  [document sleeve]
  (merge (into {} (map (fn [[k spec]] [k (:default spec)])) (:parameters document))
         (:parameters sleeve)))

(def resolved-policy
  "The document's order policy with every expression evaluated."
  signal/resolved-policy)

(def resolved-risk-controls
  "The document's risk controls with every expression evaluated."
  signal/resolved-risk-controls)

(def max-read-failure-fraction signal/max-read-failure-fraction)

(defn timed-steps
  "The schedule's steps in order with `:at-ms` and `:window-end-ms` for the
  zone week anchored at `week-anchor-ms`."
  [schedule week-anchor-ms]
  (mapv (fn [step]
          (let [at (schedule/step-instant-ms schedule week-anchor-ms step)]
            (assoc step
                   :at-ms at
                   :window-end-ms (+ at (* minute-ms (or (:window-minutes step) 0))))))
        (schedule/steps-in-order schedule)))

(defn prior-window
  "`{:from-ms :to-ms}` of `step`'s `:prior-volume` window: the instants of its
  `:from` and `:to` steps in the zone week before the one anchored at
  `week-anchor-ms`. nil when the step declares none or names unknown steps."
  [document week-anchor-ms step]
  (when-let [{:keys [from to]} (:prior-volume step)]
    (let [zone (get-in document [:schedule :zone])
          prior-anchor (schedule/week-anchor-ms zone (- week-anchor-ms (* 3.5 day-ms)))
          by-id (into {} (map (juxt :id identity)) (timed-steps (:schedule document) prior-anchor))]
      (when (and (get by-id from) (get by-id to))
        {:from-ms (:at-ms (get by-id from))
         :to-ms (:at-ms (get by-id to))}))))

(defn new-run
  "A scheduled run of `sleeve` for the zone week anchored at
  `week-anchor-ms`, with `provenance` `:paper`, `:live` or `:replay`."
  [document sleeve week-anchor-ms provenance]
  (let [cycle-id (:cycle-id (schedule/step-at (:schedule document) (+ week-anchor-ms minute-ms)))]
    {:id (run-id (:id sleeve) cycle-id provenance)
     :sleeve-id (:id sleeve)
     :strategy-id (:id document)
     :strategy-version (:version document)
     :provenance provenance
     :state :scheduled
     :cycle-id cycle-id
     :cycle-start-ms week-anchor-ms
     :allocated-usd (or (:allocated-usd sleeve) 0)
     :parameters (resolved-parameters document sleeve)
     :steps-done #{}
     :step-log []
     :markets {}
     :snapshots {}
     :runner-health :ok}))

(defn due-step
  "The first step not yet done whose instant is at or before `now-ms`:
  `{:status :live | :missed :step step}` with the step's `:at-ms`,
  `:window-end-ms` and `:missed` rule. nil when nothing is due."
  [document run now-ms]
  (let [done (or (:steps-done run) #{})]
    (some (fn [step]
            (when (and (not (contains? done (:id step)))
                       (<= (:at-ms step) now-ms))
              {:status (if (<= now-ms (:window-end-ms step)) :live :missed)
               :step step}))
          (timed-steps (:schedule document) (:cycle-start-ms run)))))

(defn needs-read?
  "True for steps whose application needs a venue read."
  [step]
  (contains? #{:snapshot :exit} (:kind step)))

(defn log-step
  [run step-id outcome now-ms note]
  (update run :step-log conj (cond-> {:step-id step-id :at-ms now-ms :outcome outcome}
                               note (assoc :note note))))

(defn done
  [run step]
  (update run :steps-done (fnil conj #{}) (:id step)))

(defn skip-run
  "Jump the run to `:skipped` with `reason`. A run already terminal is returned unchanged."
  [run step now-ms reason]
  (if (contracts/terminal-run-state? (:state run))
    run
    (-> run
        (assoc :state :skipped :skip-reason reason)
        (log-step (:id step) :skipped now-ms reason))))

(defn- snapshot-state
  [run]
  (let [taken (count (:snapshots run))]
    (cond
      (>= taken 2) :signal-taken
      (= taken 1) :reference-taken
      :else :scheduled)))

(defn- maybe-signal
  "When every snapshot step before the entry step is done, compute the signal
  table; skip the run when too few markets are eligible."
  [document sleeve run step now-ms]
  (let [needed (signal/snapshot-steps-before-entry document)]
    (if (and (seq needed) (every? #(contains? (:steps-done run) %) needed) (nil? (:signal-table run)))
      (let [table (signal/build-signal-table document sleeve run)]
        (if-let [reason (signal/signal-skip-reason table)]
          (skip-run (assoc run :signal-table (:rows table) :signal (dissoc table :rows))
                    step now-ms reason)
          (assoc run
                 :signal-table (:rows table)
                 :signal (dissoc table :rows)
                 :gross-usd (:gross-usd table)
                 :projected-margin-usd (:projected-margin-usd table)
                 :state :signal-taken)))
      run)))

(defn- merge-markets
  "A later read's market rows over the run's. Reads after the universe is
  frozen do not fetch categories, so a row read without `:category` keeps
  the earlier value rather than dropping the market from its own universe."
  [markets later]
  (merge-with (fn [old new]
                (cond-> new
                  (and (nil? (:category new)) (some? (:category old)))
                  (assoc :category (:category old))))
              markets (or later {})))

(defn apply-snapshot
  "Record a snapshot step's payload and, once the last snapshot before entry
  is in, the signal table. `provenance` `:live` or `:reconstructed`."
  [document sleeve run step {:keys [markets snapshots provenance read-at-ms]} now-ms]
  (let [run* (-> run
                 (update :markets merge-markets markets)
                 (assoc-in [:snapshots (:id step)] (or snapshots {}))
                 (done step)
                 (log-step (:id step) (or provenance :live) now-ms
                           (when (seq snapshots) (str (count snapshots) " markets priced"))))
        run* (cond-> (assoc run* :state (snapshot-state run*))
               (and (nil? (:universe-coins run)) (seq markets))
               (assoc :universe-coins (signal/frozen-universe document markets (:parameters run))))]
    (maybe-signal document sleeve run* step now-ms)))

(defn signal-books
  [document run]
  (let [signal-id (last (signal/snapshot-steps-before-entry document))]
    (get-in run [:snapshots signal-id])))

(defn fill-at-mid
  [intent mid]
  {:coin (:coin intent)
   :side (:side intent)
   :size (:size intent)
   :px mid
   :usd (* (:size intent) mid)
   :cloid (:cloid intent)
   :kind (:kind intent)})

(defn positions-after
  [positions fills]
  (reduce (fn [acc {:keys [coin side size]}]
            (update acc coin (fnil + 0) (if (= side :buy) size (- size))))
          positions
          fills))

(defn apply-enter
  "Paper entry: IOC intents for the signal table's executable sizes, filled
  in full at the signal mid. Rows with no executable size are logged as
  dropped. The run ends `:holding`."
  [document _sleeve run step now-ms]
  (if (not= :signal-taken (:state run))
    (skip-run run step now-ms "Entry reached without a signal table.")
    (let [policy (resolved-policy document (:parameters run))
          books (signal-books document run)
          rows (into []
                     (comp (filter :eligible?)
                           (filter #(not (zero? (or (:executable-size %) 0))))
                           (map #(assoc % :size (:executable-size %))))
                     (:signal-table run))
          intents (orders/entry-intents rows books policy {:now-ms now-ms :run-id (:id run)})
          fills (mapv #(fill-at-mid % (get-in books [(:coin %) :mid])) intents)
          entry-px (into {} (map (fn [[coin snapshot]] [coin (:mid snapshot)])) books)]
      (-> run
          (assoc-in [:intents :entry] intents)
          (assoc-in [:fills :entry] fills)
          (assoc :positions (positions-after {} fills)
                 :entry-px (select-keys entry-px (map :coin fills))
                 :state :holding)
          (done step)
          (log-step (:id step) :paper-filled now-ms
                    (str (count intents) " intents filled at the signal mid"))))))

(defn apply-hold
  [_document _sleeve run step now-ms]
  (-> run (done step) (log-step (:id step) :held now-ms nil)))

(defn apply-exit
  "Paper exit: reduce-only intents for every open position at the exit
  snapshot's mids, filled in full there. Positions with no mid stay open and
  are listed under `:unpriced`. The run ends `:flat`."
  [document _sleeve run step {:keys [markets snapshots provenance]} now-ms]
  (let [policy (resolved-policy document (:parameters run))
        run* (-> run
                 (update :markets merge-markets markets)
                 (assoc-in [:snapshots (:id step)] (or snapshots {})))
        positions (into []
                        (keep (fn [[coin size]]
                                (when-not (zero? size)
                                  {:coin coin :size size :market (get (:markets run*) coin)})))
                        (:positions run*))
        intents (orders/exit-intents positions snapshots policy 0 {:now-ms now-ms :run-id (:id run)})
        fills (mapv #(fill-at-mid % (get-in snapshots [(:coin %) :mid])) intents)
        unpriced (into [] (comp (map :coin) (remove #(finite? (get-in snapshots [% :mid])))) positions)]
    (-> run*
        (assoc-in [:intents :exit] intents)
        (assoc-in [:fills :exit] fills)
        (assoc :positions (positions-after (:positions run*) fills)
               :exit-px (into {} (map (fn [{:keys [coin]}] [coin (get-in snapshots [coin :mid])])) positions)
               :exit-spread-bps (into {} (keep (fn [{:keys [coin]}]
                                                 (when-let [spread (signal/spread-bps (get snapshots coin))]
                                                   [coin spread])))
                                      positions)
               :unpriced unpriced
               :state :flat)
        (done step)
        (log-step (:id step) (or provenance :live) now-ms
                  (str (count fills) " paper closes at the exit mid"
                       (when (seq unpriced) (str "; unpriced: " (pr-str unpriced))))))))

(defn paper-result
  "Result of a flat paper run in basis points of allocated capital:
  `{:pnl-usd :gross-notional-usd :gross-return-bps :cost-bps :funding-bps
  :net-return-bps :realised-cost-bps :risk-intervention-bps :result-usd
  :allocated-usd}`. Cost is the assumed round-trip cost: per market when the
  run's parameters declare `:assumed-fee-bps`, else the flat
  `:assumed-cost-bps` on gross notional. `:realised-cost-bps` is that cost
  in bps of gross notional."
  [run]
  (let [allocated (:allocated-usd run)
        entries (get-in run [:fills :entry])
        pnl (reduce + 0 (map (fn [{:keys [coin side size px]}]
                              (let [exit-px (get-in run [:exit-px coin])
                                    signed (if (= side :buy) size (- size))]
                                (if (finite? exit-px) (* signed (- exit-px px)) 0)))
                            entries))
        gross-notional (reduce + 0 (map :usd entries))
        cost-usd (signal/paper-cost-usd run entries)
        to-bps (fn [usd] (if (and (finite? allocated) (pos? allocated)) (* bps (/ usd allocated)) 0))
        gross-bps (to-bps pnl)
        cost-bps (to-bps cost-usd)]
    {:pnl-usd pnl
     :gross-notional-usd gross-notional
     :gross-return-bps gross-bps
     :cost-bps cost-bps
     :funding-bps 0
     :net-return-bps (- gross-bps cost-bps)
     :realised-cost-bps (if (pos? gross-notional) (* bps (/ cost-usd gross-notional)) 0)
     :risk-intervention-bps 0
     :result-usd (- pnl cost-usd)
     :allocated-usd allocated}))

(defn apply-reconcile
  [_document _sleeve run step now-ms]
  (if (not= :flat (:state run))
    (skip-run run step now-ms "Reconcile reached before the run was flat.")
    (let [result (paper-result run)]
      (-> run
          (assoc :result result :result-usd (:result-usd result) :state :reconciled)
          (done step)
          (log-step (:id step) :reconciled now-ms
                    (str "net " (.toFixed (:net-return-bps result) 1) " bps"))))))

(defn apply-step
  "Advance `run` by `step` with `payload` (nil for steps that need no read).
  `provenance` in the payload marks a reconstructed snapshot."
  [document sleeve run step payload now-ms]
  (case (:kind step)
    :snapshot (apply-snapshot document sleeve run step payload now-ms)
    :enter (apply-enter document sleeve run step now-ms)
    :hold (apply-hold document sleeve run step now-ms)
    :exit (apply-exit document sleeve run step payload now-ms)
    :reconcile (apply-reconcile document sleeve run step now-ms)
    run))

(defn missed-resolution
  "What a missed step means for the run: `:reconstruct` (read candles and
  apply as reconstructed), `:resume` (apply now) or `:skip` (skip the run).
  An exit or reconcile step is always resumed, since positions may be open."
  [step]
  (case (:missed step)
    :reconstruct (if (= :snapshot (:kind step)) :reconstruct :resume)
    :skip-run (if (contains? #{:exit :reconcile} (:kind step)) :resume :skip)
    :resume))
