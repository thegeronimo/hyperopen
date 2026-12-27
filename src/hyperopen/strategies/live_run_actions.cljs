(ns hyperopen.strategies.live-run-actions
  "Action handlers for a live run's execution (HO-SPEC-015 section 6,
  Milestone 4). The tick in `run-actions` emits the execute effects; the
  executor's results come back here and are folded into the run by the pure
  `live-cycle` functions, then committed journal-first like every other step.
  A refused or failed send releases the sleeve and leaves the reason on the
  run; the next tick decides what to do."
  (:require [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.settlement :as settlement]
            [hyperopen.strategies.domain.unentered :as unentered]
            [hyperopen.strategies.run-actions :as run-actions]))

(defn- release
  [state sleeve-id]
  [[:effects/save-many [(run-actions/busy-write state disj sleeve-id)]]])

(defn- release-with-note
  [state sleeve-id health note]
  (let [run (sleeves/current-run state sleeve-id)]
    [[:effects/save-many (cond-> [(run-actions/busy-write state disj sleeve-id)]
                           run (conj (run-actions/runs-write state (assoc run :runner-health health
                                                                         :runner-note (str note)))))]]))

(defn- step-of
  [document run step-id]
  (some #(when (= step-id (:id %)) %)
        (cycle/timed-steps (:schedule document) (:cycle-start-ms run))))

(defn- context
  [state sleeve-id]
  (let [sleeve (sleeves/sleeve state sleeve-id)
        document (sleeves/document-for-sleeve state sleeve)
        run (sleeves/current-run state sleeve-id)]
    (when (and sleeve document run)
      {:sleeve sleeve :document document :run run :now-ms (actions/now-ms state)})))

(defn approve-entry
  "The user approved the basket shown on This weekend, on the account the
  sleeve has now."
  [state sleeve-id]
  (if-let [{:keys [sleeve run now-ms]} (context state sleeve-id)]
    (let [approved (live-cycle/approve-entry run now-ms (sleeves/run-account sleeve run))]
      (if (= approved run)
        []
        [(assoc-in (run-actions/commit-effect approved :entry) [2 :approval?] true)]))
    []))

(def ^:private refusal-texts
  {:entry/not-approved "Placing orders is switched off. The entry was not approved."
   :run/too-late "The time for these orders had passed. Nothing was sent."
   :run/unreadable "Some records of this run cannot be read. No further entry order is sent."
   :sleeve/account-changed "The account of this strategy was changed in another tab. Reload the page, then approve again."
   :sleeve/missing "The settings of this strategy could not be read. Nothing was sent."
   :sleeve/paper "This strategy was switched to paper. Nothing was sent."
   :sleeve/paused "This strategy was paused. Nothing was sent."})

(defn- refusal-note [kind {:keys [refused error phase]}]
  (or (get refusal-texts refused)
      (str (name kind) ": "
           (cond refused (str "refused (" (if (keyword? refused) (name refused) refused) ")")
                 error error
                 phase (str "not sent (" (name phase) ")")
                 :else "not sent"))))

(defn placement-applied
  "Entry or trim children came back from the executor."
  [state sleeve-id kind {:keys [outcomes books] :as result}]
  (let [kind (keyword kind)]
    (if-let [{:keys [run now-ms]} (context state sleeve-id)]
      (if (empty? outcomes)
        (release-with-note state sleeve-id :send-refused (refusal-note kind result))
        (let [stopped? (= :not-sent (:delivery result))
              advanced (cond-> (live-cycle/apply-placement run kind outcomes now-ms)
                         (seq books) (assoc :entry-books books)
                         true (assoc :runner-health (if stopped? :send-refused :ok)
                                     :runner-note (when stopped? (refusal-note kind result))))]
          [(run-actions/commit-effect advanced :entry)]))
      (release state sleeve-id))))

(defn exit-pass-applied
  "One closing pass came back: record its closes and what earlier orders did,
  and judge flatness from the fresh read that followed them."
  [state sleeve-id {:keys [intents outcomes read read-error known-orders] :as result}]
  (if-let [{:keys [document run now-ms]} (context state sleeve-id)]
    (cond
      (= :run/nothing-entered (:refused result))
      [(run-actions/commit-effect (unentered/end-run run now-ms) :exit)]

      (= :run/awaiting-answers (:refused result))
      (release-with-note state sleeve-id :ok settlement/awaiting-answers-text)

      (= :run/fills-lost (:refused result))
      (release-with-note state sleeve-id :fills-lost settlement/fills-lost-text)

      (and (nil? read) (empty? outcomes))
      (release-with-note state sleeve-id :send-refused (refusal-note :exit result))

      (nil? read)
      (let [advanced (-> run
                         (settlement/with-answers known-orders)
                         (live-cycle/record-closes intents outcomes now-ms)
                         (update :exit-attempt (fnil inc 0))
                         (assoc :runner-health :read-error
                                :runner-note (str "exit: closes sent but the account could not be read"
                                                  (when read-error (str " (" read-error ")")))))]
        [(run-actions/commit-effect advanced :exit)])

      :else
      (let [step (step-of document run :exit)
            stopped? (or (:refused result) (and (seq intents) (= :not-sent (:delivery result))))
            advanced (-> run
                         (settlement/with-answers known-orders)
                         (live-cycle/record-closes intents outcomes now-ms)
                         (live-cycle/apply-exit-read step read now-ms)
                         (assoc :runner-health (if stopped? :send-refused :ok)
                                :runner-note (when stopped? (refusal-note :exit result))))]
        [(run-actions/commit-effect advanced :exit)]))
    (release state sleeve-id)))

(defn fills-read
  "The venue's fills for the run window arrived: reconcile."
  [state sleeve-id fills]
  (if-let [{:keys [document run now-ms]} (context state sleeve-id)]
    (let [step (step-of document run :reconcile)
          exit-at-ms (:at-ms (step-of document run :exit))]
      [(run-actions/commit-effect (live-cycle/apply-reconcile run step (vec fills) exit-at-ms now-ms) :reconcile)])
    (release state sleeve-id)))

(defn execution-failed
  [state sleeve-id message]
  (release-with-note state sleeve-id :send-error message))

(defn flatten-sleeve
  "The kill switch. A live run latches the request in the journal first; the
  next tick then cancels and closes through the executor, pass after pass,
  until the venue shows it flat; pressing again while passes are pending
  changes nothing, unless they lapsed. A paper run is simply aborted; a run
  already flat only needs its reconcile and is left alone."
  [state sleeve-id]
  (if-let [{:keys [run now-ms]} (context state sleeve-id)]
    (cond
      (= :flat (:state run)) []
      (and (true? (:flatten-requested? run)) (not (attention/flatten-lapsed? run now-ms))) []
      (live-cycle/live-run? run) [(assoc-in (run-actions/commit-effect (live-cycle/request-flatten run now-ms) :flatten) [2 :press?] true)]
      :else [(run-actions/commit-effect (live-cycle/abort run now-ms "Flattened by the user") :flatten)])
    []))

(defn flattened
  "A flatten pass came back. The run records the pass, a refusal or failure
  included (each counts towards the pass limit), and ends only once the venue
  shows it flat."
  [state sleeve-id result]
  (if-let [{:keys [run now-ms]} (context state sleeve-id)]
    [(run-actions/commit-effect (live-cycle/apply-flatten run result now-ms "Flattened by the user") :flatten)]
    (release state sleeve-id)))
