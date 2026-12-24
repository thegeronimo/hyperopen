(ns hyperopen.funding.dialog-claim
  "Ties a request to the dialog it was sent from, so that its answer closes or frees
  that dialog only, never one that was opened since.

  `path` leads to the state of the dialog. Whatever closes or opens a dialog, or shows
  another form in it, takes the id of the request away that was claimed in it."
  (:require [hyperopen.account.requests :as account-requests]))

(defonce ^:private last-request-id
  (atom 0))

(defn claim!
  "Notes a new request in the open dialog and returns its id. The dialog then belongs to
  the account that the request is for; `of-its-account` ties it to that."
  ([store path]
   (claim! store path account-requests/opened-for-this-account))
  ([store path of-its-account]
   (let [request-id (swap! last-request-id inc)]
     (swap! store
            (fn [state]
              (let [dialog (get-in state path)]
                (cond-> state
                  (map? dialog)
                  (assoc-in path (assoc (of-its-account state dialog)
                                        :request-id request-id))))))
     request-id)))

(defn holds?
  [state path request-id]
  (and (some? request-id)
       (= request-id (:request-id (get-in state path)))))

(defn settle!
  "Ends the request in its own dialog and merges `changes` into it. Any other dialog is
  left alone."
  [store path request-id changes]
  (swap! store
         (fn [state]
           (if (holds? state path request-id)
             (update-in state path #(-> % (dissoc :request-id) (merge changes)))
             state))))
