(ns hyperopen.strategies.domain.run-commits
  "What the journal takes from a tab's copy of a run, given everything it
  holds about that run: the run row and the send attempts. Pure."
  (:require [hyperopen.strategies.domain.attempts :as attempts]
            [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.holdings :as holdings]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]))

(defn- unknown? [record] (= :unknown (:status record)))

(defn- without-answered
  "`run` without the unknown records that `incoming` has the answer for, so
  that an answer which comes late is stored."
  [run incoming]
  (cond-> run
    (seq (:orders run))
    (update :orders (fn [orders]
                      (into {}
                            (remove (fn [[cloid record]]
                                      (when-let [answer (get-in incoming [:orders cloid])]
                                        (and (unknown? record) (not (unknown? answer))))))
                            orders)))))

(defn- blind?
  "True for a decision about the entry made by a tab that does not know about
  an attempt. A commit that brings answers is never one: they must be kept."
  [{:keys [run unanswered]} incoming step-id]
  (let [news (vals (apply dissoc (:orders incoming) (keys (:orders run))))]
    (and (= :entry step-id)
         (every? unknown? news)
         (some? (seq (apply dissoc unanswered (keys (:orders incoming))))))))

(def ^:private states-after-approval #{:entry-approved :entering :holding :exit-submitted})

(defn- skips-an-entry?
  "True for a live run about to end as skipped although the journal shows
  that it may have sent an entry order."
  [known incoming]
  (and (live-cycle/live-run? incoming)
       (= :skipped (:state incoming))
       (holdings/entry-sent? known)))

(defn- on-its-account
  "`run` on the account the journal has for it: an approved run stays there."
  [run {:keys [account]}]
  (cond-> run account (assoc :account account)))

(defn settle
  "`{:run run}` to store, or `{:refused reason :run run}` with the journal's
  own copy for the tab. `journaled` is what `journal/load-run!` returns,
  `press?` marks the user's Flatten. A run that may have entered is not
  skipped; when the journal's run was never approved, so that nothing would
  close its positions, the mailbox says so."
  [journaled incoming now-ms {:keys [step-id press?]}]
  (let [known (attempts/with-attempts (:run journaled) journaled)
        entered? (skips-an-entry? known incoming)
        incoming (cond-> incoming entered? (attention/note-earlier-orders now-ms))
        settled (cond
                  (and (not press?) (blind? journaled incoming step-id))
                  {:refused :run/stale}

                  (and entered? (contains? states-after-approval (:state known)))
                  {:refused :run/entered}

                  :else
                  (live-cycle/reconcile-commit (without-answered (:run journaled) incoming) incoming now-ms (true? press?)))]
    (assoc settled :run (if (:refused settled)
                          known
                          (-> (:run settled)
                              (on-its-account (:run journaled))
                              (attempts/with-attempts journaled))))))
