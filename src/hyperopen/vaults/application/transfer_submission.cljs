(ns hyperopen.vaults.application.transfer-submission
  "Whether the transfer dialog waits for an answer, and what an answer does to it."
  (:require [hyperopen.account.requests :as account-requests]))

(def ^:private modal-path
  [:vaults-ui :vault-transfer-modal])

(def ^:private request-path
  (conj modal-path :awaited-request))

(defn waiting?
  "True while the open dialog waits for the answer to its own request."
  [state]
  (true? (get-in state (conj modal-path :submitting?))))

(defn sent-before?
  "True while a transfer of this vault is on its way that the open dialog did not send."
  [state vault-address]
  (and (not (waiting? state))
       (account-requests/under-way? state :vault-transfer vault-address)))

(defn note-request
  "The dialog waits for `request` and belongs to the account that it is for."
  [state request]
  (-> state
      (update-in modal-path #(account-requests/opened-for-this-account state %))
      (assoc-in request-path request)))

(defn- awaited?
  [state request]
  (identical? request (get-in state request-path)))

(defn succeeded
  "The state after a transfer that was carried out. Only the dialog that waits for it is
  closed."
  [state request closed-dialog]
  (cond-> state
    (awaited? state request)
    (assoc-in modal-path closed-dialog)))

(defn not-carried-out
  "Frees the dialog that waits for `request` and tells it why nothing was carried out."
  [state request message]
  (cond-> state
    (awaited? state request)
    (update-in modal-path #(-> %
                               (dissoc :awaited-request)
                               (assoc :submitting? false
                                      :error message)))))

(defn outcome-unknown
  "Like `not-carried-out`, for a transfer that may have been carried out. The amount is
  taken away, so another one has to be a new decision."
  [state request message]
  (cond-> (not-carried-out state request message)
    (awaited? state request)
    (update-in modal-path assoc :amount-input "" :withdraw-all? false)))
