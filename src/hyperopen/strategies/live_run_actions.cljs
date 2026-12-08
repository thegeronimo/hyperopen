(ns hyperopen.strategies.live-run-actions
  "Action handlers for a live run's execution (HO-SPEC-015 section 6,
  Milestone 4). The tick in `run-actions` emits the execute effects; the
  executor's results come back here and are folded into the run by the pure
  `live-cycle` functions, then committed journal-first like every other step.
  A refused or failed send releases the sleeve and leaves the reason on the
  run; the next tick decides what to do."
  (:require [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.run-actions :as run-actions]))

(def flatten-cap-bps
  "Closes from the kill switch cross up to this far from the mid."
  50)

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
  "The user approved the basket shown on This weekend."
  [state sleeve-id]
  (if-let [{:keys [run now-ms]} (context state sleeve-id)]
    (let [approved (live-cycle/approve-entry run now-ms)]
      (if (= approved run)
        []
        [(run-actions/commit-effect approved :entry)]))
    []))

(defn- refusal-note [kind {:keys [refused error phase]}]
  (str (name kind) ": "
       (cond refused (str "refused (" (if (keyword? refused) (name refused) refused) ")")
             error error
             phase (str "not sent (" (name phase) ")")
             :else "not sent")))

(defn placement-applied
  "Entry or trim children came back from the executor."
  [state sleeve-id kind {:keys [outcomes books] :as result}]
  (let [kind (keyword kind)]
    (if-let [{:keys [run now-ms]} (context state sleeve-id)]
      (if (empty? outcomes)
        (release-with-note state sleeve-id :send-refused (refusal-note kind result))
        (let [advanced (cond-> (live-cycle/apply-placement run kind outcomes now-ms)
                         (seq books) (assoc :entry-books books)
                         true (assoc :runner-health :ok :runner-note nil))]
          [(run-actions/commit-effect advanced :entry)]))
      (release state sleeve-id))))

(defn exit-pass-applied
  "One closing pass came back: record its closes and judge flatness from the
  fresh read that followed them."
  [state sleeve-id {:keys [intents outcomes read] :as result}]
  (if-let [{:keys [document run now-ms]} (context state sleeve-id)]
    (if (nil? read)
      (release-with-note state sleeve-id :send-refused (refusal-note :exit result))
      (let [step (step-of document run :exit)
            advanced (-> run
                         (update-in [:intents :exit] (fnil into []) intents)
                         (live-cycle/apply-placement :exit outcomes now-ms)
                         (live-cycle/apply-exit-read step read now-ms)
                         (assoc :runner-health :ok :runner-note nil))]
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
  "The kill switch. A live run cancels and closes through the executor; a
  paper run is simply aborted."
  [state sleeve-id]
  (if-let [{:keys [sleeve document run now-ms]} (context state sleeve-id)]
    (if (live-cycle/live-run? run)
      [[:effects/save-many [(run-actions/busy-write state conj sleeve-id)]]
       [:effects/strategies-io :flatten
        (assoc (run-actions/execution-params document sleeve run)
               :run run :cap-bps flatten-cap-bps :now-ms now-ms)]]
      [(run-actions/commit-effect (live-cycle/abort run now-ms "Flattened by the user") :flatten)])
    []))

(defn flattened
  [state sleeve-id {:keys [intents outcomes read refused error]}]
  (if-let [{:keys [run now-ms]} (context state sleeve-id)]
    (let [note (cond refused (str "Flatten refused (" (name refused) ")")
                     error (str "Flatten failed: " error)
                     :else "Flattened by the user")
          advanced (-> run
                       (update-in [:intents :flatten] (fnil into []) intents)
                       (live-cycle/apply-placement :flatten outcomes now-ms)
                       (cond-> read (assoc :venue-positions (:positions read) :open-orders (:open-orders read)))
                       (live-cycle/abort now-ms note))]
      [(run-actions/commit-effect advanced :flatten)])
    (release state sleeve-id)))
