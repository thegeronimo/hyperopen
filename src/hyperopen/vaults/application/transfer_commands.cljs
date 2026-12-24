(ns hyperopen.vaults.application.transfer-commands
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.vaults.application.transfer-state :as transfer-state]
            [hyperopen.vaults.application.transfer-submission :as submission]
            [hyperopen.vaults.domain.identity :as identity]
            [hyperopen.vaults.domain.transfer-policy :as transfer-policy]))

(def ^:private vault-transfer-modal-path
  [:vaults-ui :vault-transfer-modal])

(defn- vault-transfer-modal
  "The dialog, tied to its account. Every command that saves the dialog starts from here."
  [state]
  (account-requests/opened-for-this-account
   state
   (merge (transfer-state/default-vault-transfer-modal-state)
          (if (map? (get-in state vault-transfer-modal-path))
            (get-in state vault-transfer-modal-path)
            {}))))

(defn open-vault-transfer-modal
  [state vault-address mode]
  (if-let [vault-address* (identity/normalize-vault-address vault-address)]
    [[:effects/save vault-transfer-modal-path
      (account-requests/opened-for-this-account
       state
       (assoc (transfer-state/default-vault-transfer-modal-state)
              :open? true
              :mode (transfer-policy/normalize-vault-transfer-mode mode)
              :vault-address vault-address*))]]
    []))

(defn close-vault-transfer-modal
  [_state]
  [[:effects/save vault-transfer-modal-path
    (transfer-state/default-vault-transfer-modal-state)]])

(defn handle-vault-transfer-modal-keydown
  [state key]
  (if (= key "Escape")
    (close-vault-transfer-modal state)
    []))

(defn set-vault-transfer-amount
  [state amount]
  (let [modal (vault-transfer-modal state)
        amount* (if (string? amount)
                  amount
                  (str (or amount "")))
        mode* (transfer-policy/normalize-vault-transfer-mode (:mode modal))
        next-modal (-> modal
                       (assoc :amount-input amount*
                              :error nil)
                       (cond->
                         (and (= mode* :withdraw)
                              (seq (str/trim amount*)))
                         (assoc :withdraw-all? false)))]
    [[:effects/save vault-transfer-modal-path next-modal]]))

(defn set-vault-transfer-withdraw-all
  [state withdraw-all?]
  (let [modal (vault-transfer-modal state)
        mode* (transfer-policy/normalize-vault-transfer-mode (:mode modal))
        enabled? (= mode* :withdraw)
        withdraw-all?* (and enabled?
                            (true? withdraw-all?))
        next-modal (cond-> (assoc modal
                                  :withdraw-all? withdraw-all?*
                                  :error nil)
                     withdraw-all?* (assoc :amount-input ""))]
    [[:effects/save vault-transfer-modal-path next-modal]]))

(defn- refusal-effects
  [message]
  [[:effects/save-many [[(conj vault-transfer-modal-path :submitting?) false]
                        [(conj vault-transfer-modal-path :error) message]]]])

(defn submit-vault-transfer
  [{:keys [route-vault-address-fn]} state]
  (let [blocked-message (or (account-context/mutations-blocked-message state)
                            (account-requests/dialog-refusal state (vault-transfer-modal state)))
        preview (transfer-policy/vault-transfer-preview
                 {:route-vault-address-fn route-vault-address-fn}
                 state
                 (vault-transfer-modal state))]
    (cond
      (submission/waiting? state)
      []

      (some? blocked-message)
      (refusal-effects blocked-message)

      (not (:ok? preview))
      (refusal-effects (:display-message preview))

      (submission/sent-before? state (:vault-address preview))
      []

      :else
      [[:effects/save-many [[(conj vault-transfer-modal-path :submitting?) true]
                            [(conj vault-transfer-modal-path :error) nil]]]
       [:effects/api-submit-vault-transfer (:request preview)]])))
