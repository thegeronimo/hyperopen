(ns hyperopen.outcomes.application.merge-submission
  "Which merge ticket waits for an answer, and what an answer does to it.

  The ticket is replaced when the trader looks at Buy and comes back. An answer
  therefore belongs to the open ticket while that is about the same shares of the same
  account, whichever of the two sent the merge."
  (:require [hyperopen.account.requests :as account-requests]
            [hyperopen.utils.parse :as parse-utils]))

(def ^:private ticket-path
  [:outcome-ticket :merge])

(defn account-refusal
  "Why the pairs of the open ticket, chosen for another account, must not be merged, or
  nil."
  [state]
  (some-> (account-requests/refusal state (get-in state ticket-path))
          (str " Choose Merge pairs again.")))

(defn under-way?
  "True while a merge of this outcome has no answer yet."
  [state outcome-id]
  (or (true? (get-in state (conj ticket-path :submitting?)))
      (account-requests/under-way? state :outcome-merge outcome-id)))

(defn market-outcome-id
  "The number of the outcome whose shares the ticket of `market` is about, or nil."
  [market]
  (parse-utils/parse-int-value (or (:outcome-option-id market) (:outcome-id market))))

(defn shown-ticket
  "The ticket state for a view that is given neither the notes of the account nor the
  selected account: an open merge ticket says itself that its merge is under way."
  [state]
  (cond-> (:outcome-ticket state)
    (and (some? (get-in state ticket-path))
         (under-way? state (market-outcome-id (:active-market state))))
    (assoc-in [:merge :submitting?] true)))

(defn for-open-ticket
  "The request together with the account and the shares it is about."
  [state request]
  (assoc (account-requests/for-this-account state request)
         :coins (get-in state (conj ticket-path :coins))))

(defn note-request
  [state request]
  (cond-> state
    (some? (get-in state ticket-path))
    (assoc-in (conj ticket-path :awaited-request) request)))

(defn- answers-open-ticket?
  [state {:keys [coins] :as request}]
  (when-let [ticket (get-in state ticket-path)]
    (or (identical? request (:awaited-request ticket))
        (and (= coins (:coins ticket))
             (not (account-requests/account-changed? state request))))))

(defn succeeded
  "Closes the ticket: its pairs were counted before the merge."
  [state request]
  (cond-> state
    (answers-open-ticket? state request)
    (assoc-in ticket-path nil)))

(defn not-carried-out
  [state request message]
  (cond-> state
    (answers-open-ticket? state request)
    (update-in ticket-path #(-> %
                                (dissoc :awaited-request)
                                (assoc :submitting? false
                                       :error message)))))

(defn outcome-unknown
  "Like `not-carried-out`, for a merge that may have been carried out. The pairs are
  taken away, so another merge has to be a new decision."
  [state request message]
  (cond-> (not-carried-out state request message)
    (answers-open-ticket? state request)
    (assoc-in (conj ticket-path :pairs) "")))
