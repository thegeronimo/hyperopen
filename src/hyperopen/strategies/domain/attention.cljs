(ns hyperopen.strategies.domain.attention
  "What a run records for the user's mailbox, and the rule that stops a
  closing step from resuming on its own once it is too late. Pure.

  An entry is `{:id :kind :at-ms :message}`, one per kind per run, kept on
  the run under `:attention` so it is journaled with it. A missed exit
  resumes by itself while it is less than `resume-ttl-ms` late; past that
  the run holds under `:held-step` until the user confirms, and the step id
  goes into `:confirmed-steps` so the hold is not raised again."
  (:require [clojure.string :as str]))

(def resume-ttl-ms
  "How late a missed exit may be and still resume without the user."
  (* 24 60 60 1000))

(defn format-lateness
  "\"14h 12m\" or \"3d 2h\" for a duration in ms."
  [ms]
  (let [minutes (js/Math.floor (/ (max 0 ms) 60000))
        hours (js/Math.floor (/ minutes 60))
        days (js/Math.floor (/ hours 24))]
    (cond
      (pos? days) (str days "d " (mod hours 24) "h")
      (pos? hours) (str hours "h " (mod minutes 60) "m")
      :else (str minutes "m"))))

(defn entry-id
  [run kind at-ms]
  (str (:id run) "/" (name kind) "/" at-ms))

(defn note
  "Append an entry of `kind` to the run unless it already has one."
  [run kind now-ms message]
  (if (some #(= kind (:kind %)) (:attention run))
    run
    (update run :attention (fnil conj []) {:id (entry-id run kind now-ms) :kind kind :at-ms now-ms :message message})))

(defn overdue-ms
  "How far past the step's window `now-ms` is; 0 inside it."
  [step now-ms]
  (max 0 (- now-ms (or (:window-end-ms step) now-ms))))

(defn late?
  [step now-ms]
  (pos? (overdue-ms step now-ms)))

(defn resume-expired?
  [step now-ms]
  (> (overdue-ms step now-ms) resume-ttl-ms))

(defn confirmed?
  [run step]
  (contains? (or (:confirmed-steps run) #{}) (:id step)))

(defn held?
  [run]
  (some? (:held-step run)))

(defn needs-hold?
  "A missed exit that is past the automatic resume and not yet confirmed. One
  that the runner has given up has nothing to confirm."
  [run step status now-ms]
  (and (= :exit (:kind step))
       (= :missed status)
       (not= :fills-lost (:runner-health run))
       (resume-expired? step now-ms)
       (not (confirmed? run step))
       (not (held? run))))

(defn- log
  [run step-id outcome now-ms note-text]
  (update run :step-log (fnil conj []) {:step-id step-id :at-ms now-ms :outcome outcome :note note-text}))

(defn hold-for-confirmation
  "Hold the run at `step` until the user confirms the closes."
  [run step now-ms]
  (let [overdue (overdue-ms step now-ms)
        text (str "The exit is " (format-lateness overdue) " late, past the "
                  (format-lateness resume-ttl-ms) " automatic resume. Confirm to close the positions now.")]
    (-> run
        (assoc :held-step {:step-id (:id step) :since-ms now-ms :overdue-ms overdue})
        (note :held-exit now-ms text)
        (log (:id step) :held now-ms text))))

(defn confirm-resume
  "The user confirmed: lift the hold and remember the step as confirmed."
  [run now-ms]
  (if-let [{:keys [step-id]} (:held-step run)]
    (-> run
        (dissoc :held-step)
        (update :confirmed-steps (fnil conj #{}) step-id)
        (log step-id :confirmed now-ms "The user confirmed the late closes"))
    run))

(defn note-late-exit
  "Record that the exit resumed after its window, with how late."
  [run step now-ms]
  (if (late? step now-ms)
    (note run :late-exit now-ms
          (str "The exit ran " (format-lateness (overdue-ms step now-ms)) " late; the positions were closed when the browser came back."))
    run))

(defn note-missed-entry
  [run step now-ms]
  (note run :missed-entry now-ms
        (str "The " (name (:id step)) " window was missed while the browser was away; this weekend's run was skipped and nothing was entered.")))

(defn note-earlier-orders
  [run now-ms]
  (note run :unreadable-records now-ms
        "Earlier records show that this run may have sent orders. Check the account for open positions, the run will not close them."))

(defn note-unrecorded
  "Name the `markets` whose positions stay open because the records do not
  say whether the run opened them."
  [run markets now-ms]
  (cond-> run
    (seq markets)
    (note :unreadable-records now-ms
          (str "Some records of this run cannot be read, so it is not certain which positions it opened. These were left open: "
               (str/join ", " markets) ". Close them yourself if you do not want to keep them."))))

(defn note-flatten-exhausted
  [run now-ms limit]
  (note run :flatten-exhausted now-ms
        (str "Flatten stopped after " limit " passes with something still open. Press Flatten again.")))

(def flatten-lapses-after-ms
  "How long after its press or its last pass a Flatten still goes on. A page
  that was closed or a computer that slept takes it up much later, and what
  is open by then may be the user's own."
  (* 10 60 1000))

(defn flatten-lapsed?
  [run now-ms]
  (let [active-at-ms (or (:flatten-active-at-ms run) (:flatten-requested-at-ms run) now-ms)]
    (> (- now-ms active-at-ms) flatten-lapses-after-ms)))

(defn end-lapsed-flatten
  "No further pass until the user presses Flatten again."
  [run now-ms]
  (let [text "Flatten was interrupted before it was done. Press Flatten again to close what is still open."]
    (-> run
        (assoc :flatten-requested? false :flatten-passes (max 1 (or (:flatten-passes run) 0)))
        (note :flatten-exhausted now-ms text)
        (log :flatten :lapsed now-ms text))))
