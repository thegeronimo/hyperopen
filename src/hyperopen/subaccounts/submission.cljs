(ns hyperopen.subaccounts.submission
  "Which subaccount dialog waits for the answer to which request."
  (:require [hyperopen.account.requests :as account-requests]))

(def ^:private root-path
  [:account-context :subaccounts])

(defn- path
  [k]
  (conj root-path k))

(defn- value
  [state k]
  (get-in state (path k)))

(defn creating?
  "True until a new subaccount has an answer and the list has been read again, which is
  waited for only a few seconds."
  [state]
  (or (true? (value state :creating?))
      (account-requests/under-way? state :create-subaccount)))

(defn transferring?
  "True until a transfer of the subaccount at `address` has an answer. Where no wallet
  asks, true until the list has been read again as well, for a few seconds at most."
  [state address]
  (or (and (true? (value state :transfer-submitting?))
           (= address (value state :transferring-address)))
      (account-requests/under-way? state :subaccount-transfer address)))

(defn shown-subaccounts
  "The state of the page's dialogs. One that was opened again while its request is still
  on its way shows that."
  [state]
  (let [subaccounts (get-in state root-path)]
    (assoc subaccounts
           :creating? (creating? state)
           :transfer-submitting? (transferring? state (:transferring-address subaccounts)))))

(defn let-go-of-transfer-writes
  "What opening or closing the transfer dialog saves besides its fields: the dialog no
  longer waits for a transfer it has sent before, so a wallet prompt that is never
  answered does not block it for good."
  [state]
  (when (or (value state :transfer-submitting?)
            (value state :awaited-transfer))
    [[(path :transfer-submitting?) false]
     [(path :awaited-transfer) nil]]))

(defn- note
  [state k request]
  (assoc-in state (path k) request))

(defn- awaited?
  [state k request]
  (identical? request (value state k)))

(defn note-creation
  [state request]
  (note state :awaited-creation request))

(defn note-transfer
  [state request]
  (note state :awaited-transfer request))

(defn- update-dialogs
  [state changes]
  (update-in state root-path merge changes))

(defn creation-answered
  "The state after the answer to the creation `request`. The form that waits for it is
  freed, and closed unless `keep-form?`."
  [state request {:keys [keep-form?]}]
  (cond-> state
    (awaited? state :awaited-creation request)
    (update-dialogs (cond-> {:creating? false
                             :awaited-creation nil}
                      (not keep-form?) (assoc :create-popover-open? false
                                              :create-name ""
                                              :error nil)))))

(defn rename-answered
  [state address]
  (cond-> state
    (= address (value state :renaming-address))
    (update-dialogs {:renaming-address nil
                     :rename-name ""
                     :error nil})))

(defn transfer-answered
  "The state after the answer to the transfer `request`. Only the dialog that sent it is
  closed."
  [state request]
  (cond-> state
    (awaited? state :awaited-transfer request)
    (update-dialogs {:transferring-address nil
                     :transfer-submitting? false
                     :awaited-transfer nil
                     :transfer-amount ""
                     :transfer-direction :deposit
                     :transfer-account :trading
                     :transfer-account-menu-open? false
                     :transfer-token "USDC"
                     :transfer-token-menu-open? false
                     :error nil})))

(defn show-message
  [state message]
  (assoc-in state (path :error) message))

(defn show-transfer-message
  "Leaves the message to the toast while the dialog of another transfer is open."
  [state message]
  (cond-> state
    (nil? (value state :transferring-address))
    (show-message message)))
