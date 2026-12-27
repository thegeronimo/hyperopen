(ns hyperopen.strategies.run-actions
  "Run-cycle action handlers (HO-SPEC-015 sections 7 and 10, Milestone 3).

  The watcher dispatches `strategies-tick` on an interval, on visibility
  changes, after the stored runs load and after the development clock moves.
  The tick is pure: for every armed sleeve not already busy it asks the cycle
  state machine which step is due and emits one io effect per sleeve, either
  a venue read (`:read-step`) or a journal commit (`:commit-run`) of the run
  advanced by a step that needs no read. The sleeve is marked busy until the
  commit (or failure) comes back, so a second tick, tab or reload cannot run
  the same step twice. The journal is written before the projection: the
  `:runs` map only changes in `run-committed`.

  Async adapters dispatch back only what they read or were given; every
  handler re-reads the sleeve, document and run from the current state."
  (:require [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.holdings :as holdings]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.schedule :as schedule]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.strategies.domain.unentered :as unentered]
            [hyperopen.strategies.actions :as actions]))

(def busy-path (conj contracts/state-path :busy))
(def replay-path (conj contracts/state-path :replay))
(def watcher-path (conj contracts/state-path :watcher))
(def ^:private persisted-path (conj contracts/ui-path :persisted?))

(def default-replay-weeks 8)

(defn busy
  [state]
  (or (get-in state busy-path) #{}))

(defn busy-write
  [state f sleeve-id]
  [busy-path (f (busy state) sleeve-id)])

(defn runs
  [state]
  (or (get-in state contracts/runs-path) {}))

(defn runs-write
  [state run]
  [contracts/runs-path (assoc (runs state) (:id run) run)])

(defn provenance-for
  "`:live` only for a live sleeve whose document version may place live
  orders (HO-SPEC-015 section 13.3); every other run is paper."
  [state sleeve]
  (if (and (= :live (:mode sleeve)) (sleeves/live-eligible? state sleeve)) :live :paper))

(defn- flatten-pending?
  [run]
  (and (live-cycle/live-run? run)
       (true? (:flatten-requested? run))
       (not (contracts/terminal-run-state? (:state run)))))

(defn- new-run-unless-finished
  "A scheduled run for the cycle at `anchor-ms`, or nil when that cycle's run
  already exists (a finished run is never re-run)."
  [state document sleeve anchor-ms]
  (let [candidate (cycle/new-run document sleeve anchor-ms (provenance-for state sleeve))]
    (when-not (contains? (runs state) (:id candidate))
      candidate)))

(defn- refreshed
  "A run that has done no step yet takes the sleeve's current document
  version, parameters and allocation, so a change made after the run was
  opened (a settings edit, a move to a new strategy version) applies to it."
  [document sleeve run]
  (if (and (= :scheduled (:state run)) (empty? (:steps-done run)))
    (assoc run
           :strategy-version (:version document)
           :parameters (cycle/resolved-parameters document sleeve)
           :allocated-usd (or (:allocated-usd sleeve) 0))
    run))

(defn open-or-new-run
  "The sleeve's open run (refreshed while it has done no step), else a
  scheduled run for the zone week of `now-ms`, or nil once that week's run
  has finished."
  [state document sleeve now-ms]
  (or (some->> (sleeves/current-run state (:id sleeve)) (refreshed document sleeve))
      (some-> (new-run-unless-finished state document sleeve
                                       (schedule/week-anchor-ms (get-in document [:schedule :zone]) now-ms))
              (assoc :created-at-ms now-ms))))

(defn universe-coins
  "Coins a read for the run should cover: the universe frozen on the run by
  its first snapshot, else the `:universe-coins` parameter when the document
  declares one, else nil (the read then selects the dex's markets with the
  document's universe filter)."
  [run]
  (or (:universe-coins run)
      (let [coins (get-in run [:parameters :universe-coins])]
        (when (sequential? coins) (vec coins)))))

(defn- held-coins
  [run]
  (vec (sort (keep (fn [[coin size]] (when (and (number? size) (not (zero? size))) coin))
                   (:positions run)))))

(defn- read-effect
  "A paper exit reads only the books of the markets it holds; every other
  read covers the run's universe, chosen by the universe filter on the first
  snapshot."
  [document run step mode now-ms]
  (let [exit? (= :exit (:kind step))
        coins (if exit? (held-coins run) (universe-coins run))]
    [:effects/strategies-io :read-step
     (cond-> {:sleeve-id (:sleeve-id run)
              :run-id (:id run)
              :cycle-start-ms (:cycle-start-ms run)
              :step-id (:id step)
              :kind (:kind step)
              :at-ms (:at-ms step)
              :mode mode
              :dex (get-in document [:universe :dex])
              :coins coins
              :books-only? exit?
              :depth-window-bps (or (:depth-window-bps (cycle/resolved-policy document (:parameters run))) 10)
              :now-ms now-ms}
       (nil? coins) (assoc :universe-filter (get-in document [:universe :filter])
                           :parameters (:parameters run))
       (cycle/prior-window document (:cycle-start-ms run) step)
       (assoc :prior-volume (cycle/prior-window document (:cycle-start-ms run) step)))]))

(defn commit-effect
  [run step-id]
  [:effects/strategies-io :commit-run {:run run :step-id step-id}])

(defn execution-params
  "What every execute effect carries about the run's venue account."
  [document sleeve run]
  (let [policy (cycle/resolved-policy document (:parameters run))]
    {:sleeve-id (:id sleeve)
     :run-id (:id run)
     :account (select-keys (sleeves/run-account sleeve run) [:address :kind :vault-address])
     :dex (get-in document [:universe :dex])
     :cap-bps (or (:slippage-cap-bps policy) 10)
     :depth-window-bps (or (:depth-window-bps policy) 10)}))

(defn- paper-work
  [document sleeve run {:keys [status step]} now-ms]
  (let [resolution (if (= :missed status) (cycle/missed-resolution step) :live)]
    (case resolution
      :skip (commit-effect (cond-> (cycle/skip-run run step now-ms (str "The " (name (:id step)) " window was missed."))
                             (< (or (:created-at-ms run) 0) (:window-end-ms step)) (attention/note-missed-entry step now-ms))
                           (:id step))
      :reconstruct (read-effect document run step :reconstruct now-ms)
      (if (cycle/needs-read? step)
        (read-effect document run step :live now-ms)
        (commit-effect (cycle/apply-step document sleeve run step nil now-ms) (:id step))))))

(defn- live-work
  "A live run's entry, exit and reconcile go through the executor; its
  snapshots and hold step share the paper path. Nil while a step waits
  (approval, a child's scheduled instant)."
  [document sleeve run {:keys [status step] :as due} now-ms]
  (let [run-state (:state run)
        params (execution-params document sleeve run)]
    (case (:kind step)
      :enter
      (cond
        (= :signal-taken run-state)
        (if (= :missed status)
          (paper-work document sleeve run due now-ms)
          (commit-effect (live-cycle/begin-entry document sleeve run step now-ms) :entry))

        (= :entry-pending run-state)
        (let [expired (live-cycle/expire-unapproved run step now-ms)]
          (when (not= expired run) (commit-effect expired :entry)))

        (contains? #{:entry-approved :entering} run-state)
        (let [trims (live-cycle/due-intents run :trim now-ms)
              children (live-cycle/due-intents run :entry now-ms)]
          (cond
            (seq trims) [:effects/strategies-io :execute-entry
                         (assoc params :intents trims :kind :trim :reduce-only? true)]
            (seq children) [:effects/strategies-io :execute-entry
                            (assoc params :intents children :kind :entry :reduce-only? false)]
            (live-cycle/entry-complete? run now-ms)
            (commit-effect (live-cycle/finish-entry document run step (:entry-books run) now-ms) :entry)
            :else nil))

        :else nil)

      :exit
      (cond
        (= :holding run-state) (commit-effect (-> (live-cycle/begin-exit run step now-ms)
                                                  (attention/note-late-exit step now-ms))
                                              :exit)
        (= :fills-lost (:runner-health run)) nil
        (= :exit-submitted run-state) [:effects/strategies-io :execute-exit
                                       (assoc params :document document :run run :now-ms now-ms)]
        :else (paper-work document sleeve run due now-ms))

      :reconcile
      (if (= :flat run-state)
        [:effects/strategies-io :read-fills
         (assoc params :address (get-in params [:account :address])
                :start-ms (:cycle-start-ms run) :end-ms now-ms)]
        (paper-work document sleeve run due now-ms))

      (paper-work document sleeve run due now-ms))))

(def flatten-cap-bps
  "Closes from the kill switch cross up to this far from the mid."
  50)

(defn flatten-effect
  "The executor call that cancels and closes everything of a live run."
  [document sleeve run now-ms]
  [:effects/strategies-io :flatten
   (assoc (execution-params document sleeve run)
          :run run :cap-bps flatten-cap-bps :now-ms now-ms)])

(defn- sleeve-work
  "Effects for one sleeve at `now-ms`, or nil when nothing is due. A live run
  whose last flatten pass left something open gets another pass before any
  scheduled step, unless that pass was too long ago, and one that never
  entered ends."
  [state document sleeve now-ms]
  (when-let [run (open-or-new-run state document sleeve now-ms)]
    (cond
      (flatten-pending? run) (if (and (holdings/flatten-may-close? run) (attention/flatten-lapsed? run now-ms))
                               (commit-effect (attention/end-lapsed-flatten run now-ms) :flatten)
                               (flatten-effect document sleeve run now-ms))
      (unentered/unentered? run) (commit-effect (unentered/end-run run now-ms) :exit)
      (attention/held? run) nil
      :else
      (when-let [{:keys [step status] :as due} (cycle/due-step document run now-ms)]
        (cond
          (attention/needs-hold? run step status now-ms)
          (commit-effect (attention/hold-for-confirmation run step now-ms) (:id step))

          (live-cycle/live-run? run)
          (live-work document sleeve run due now-ms)

          :else
          (paper-work document sleeve run due now-ms))))))

(defn tick
  "Advance every armed, idle sleeve whose next step is due at the Strategies
  clock; a disarmed sleeve still gets its pending flatten passes. Nothing
  happens before the stored runs have loaded."
  ([state] (tick state nil))
  ([state fallback-ms]
   (if-not (true? (get-in state persisted-path))
     []
     (let [now-ms (actions/now-ms state fallback-ms)
           idle (remove #(contains? (busy state) (:id %)) (vals (sleeves/sleeves state)))
           work (keep (fn [sleeve]
                        (when (or (settings/active? sleeve)
                                  (some-> (sleeves/current-run state (:id sleeve)) flatten-pending?))
                          (when-let [document (sleeves/document-for-sleeve state sleeve)]
                            (when-let [effect (sleeve-work state document sleeve now-ms)]
                              [(:id sleeve) effect]))))
                      idle)]
       (if (empty? work)
         [[:effects/save (conj watcher-path :last-tick-ms) now-ms]]
         (into [[:effects/save-many [[busy-path (into (busy state) (map first) work)]
                                     [(conj watcher-path :last-tick-ms) now-ms]]]]
               (map second work)))))))

(defn- expected-step
  [document run step-id]
  (some #(when (= step-id (:id %)) %)
        (cycle/timed-steps (:schedule document) (:cycle-start-ms run))))

(defn apply-read
  "A venue read for `step-id` came back. Advance the run from the current
  state (re-created for its cycle when it is not open yet) and commit it. A
  read for a step already done, or for a sleeve no longer present, releases
  the sleeve and changes nothing."
  [state sleeve-id step-id {:keys [cycle-start-ms] :as payload}]
  (let [sleeve (sleeves/sleeve state sleeve-id)
        document (sleeves/document-for-sleeve state sleeve)
        run (or (sleeves/current-run state sleeve-id)
                (when (and document cycle-start-ms)
                  (new-run-unless-finished state document sleeve cycle-start-ms)))
        step (when run (expected-step document run step-id))
        now-ms (actions/now-ms state (:read-at-ms payload))]
    (if (or (nil? sleeve) (nil? step) (contains? (:steps-done run) step-id))
      [[:effects/save-many [(busy-write state disj sleeve-id)]]]
      (let [advanced (cond-> (cycle/apply-step document sleeve run step
                                               (select-keys payload [:markets :snapshots :provenance :read-at-ms])
                                               now-ms)
                       (= :exit (:kind step)) (attention/note-late-exit step now-ms))]
        [(commit-effect advanced step-id)]))))

(defn read-failed
  "A venue read failed: release the sleeve and record the failure on the
  open run's health so the screen says why nothing moved."
  [state sleeve-id step-id message]
  (let [run (sleeves/current-run state sleeve-id)]
    [[:effects/save-many (cond-> [(busy-write state disj sleeve-id)]
                           run (conj (runs-write state (assoc run
                                                              :runner-health :read-error
                                                              :runner-note (str (name step-id) ": " message)))))]]))

(defn confirm-resume
  "The user confirmed the late closes of a held run: lift the hold and
  commit; the watcher ticks once the commit lands."
  [state sleeve-id]
  (let [run (sleeves/current-run state sleeve-id)]
    (if (and run (attention/held? run) (not (contains? (busy state) sleeve-id)))
      [[:effects/save-many [(busy-write state conj sleeve-id)]]
       (commit-effect (attention/confirm-resume run (actions/now-ms state)) (get-in run [:held-step :step-id]))]
      [])))

(defn run-committed
  "The journal accepted `run`: publish it to the projection and release its sleeve."
  [state run]
  [[:effects/save-many [(runs-write state run)
                        (busy-write state disj (:sleeve-id run))]]])

(defn commit-failed
  "The journal rejected a run: release the sleeve and keep the failure visible
  on the open run. The projection is not advanced, so the step is retried."
  [state sleeve-id message]
  (let [run (sleeves/current-run state sleeve-id)]
    [[:effects/save-many (cond-> [(busy-write state disj sleeve-id)]
                           run (conj (runs-write state (assoc run
                                                              :runner-health :journal-error
                                                              :runner-note (str message)))))]]))

(defn start-replay
  "Replay the sleeve's document over the last `weeks` zone weeks from hourly
  candles. Runs arrive through `apply-replay` with provenance `:replay`."
  ([state sleeve-id] (start-replay state sleeve-id default-replay-weeks))
  ([state sleeve-id weeks]
   (let [sleeve (sleeves/sleeve state sleeve-id)
         document (sleeves/document-for-sleeve state sleeve)
         weeks* (if (and (number? weeks) (pos? weeks)) (js/Math.floor weeks) default-replay-weeks)]
     (if-not (and sleeve document (not= :running (get-in state (conj replay-path sleeve-id :status))))
       []
       [[:effects/save-many [[replay-path (assoc (get-in state replay-path)
                                                 sleeve-id {:status :running :weeks weeks*})]]]
        [:effects/strategies-io :replay
         {:sleeve-id sleeve-id
          :weeks weeks*
          :now-ms (actions/now-ms state)
          :dex (get-in document [:universe :dex])
          :coins (universe-coins {:parameters (cycle/resolved-parameters document sleeve)})
          :universe-filter (get-in document [:universe :filter])
          :parameters (cycle/resolved-parameters document sleeve)}]]))))

(defn apply-replay
  "Commit the replayed runs for `sleeve-id`."
  [state sleeve-id {:keys [runs]}]
  (if-not (sleeves/sleeve state sleeve-id)
    []
    [[:effects/save-many [[replay-path (assoc (get-in state replay-path)
                                              sleeve-id {:status :committing :count (count runs)})]]]
     [:effects/strategies-io :commit-runs {:sleeve-id sleeve-id :runs (vec runs)}]]))

(defn runs-committed
  "Replayed runs are in the journal: publish them and finish the replay."
  [state sleeve-id committed]
  [[:effects/save-many [[contracts/runs-path (into (runs state) (map (juxt :id identity)) committed)]
                        [replay-path (assoc (get-in state replay-path)
                                            sleeve-id {:status :done :count (count committed)})]]]])

(defn replay-failed
  [state sleeve-id message]
  [[:effects/save-many [[replay-path (assoc (get-in state replay-path)
                                            sleeve-id {:status :error :message (str message)})]]]])
