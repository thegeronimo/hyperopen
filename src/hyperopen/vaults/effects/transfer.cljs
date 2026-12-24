(ns hyperopen.vaults.effects.transfer
  "Sends a deposit to a vault or a withdrawal from it and tells how it ended."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.route-modules :as route-modules]
            [hyperopen.vaults.application.transfer-state :as transfer-state]
            [hyperopen.vaults.application.transfer-submission :as submission]
            [hyperopen.vaults.domain.identity :as vault-identity]
            [hyperopen.vaults.effects.user-equities :as user-equities]))

(defn- fallback-exchange-response-error
  [resp]
  (or (:error resp)
      (:message resp)
      (:response resp)
      "Unknown exchange error"))

(defn- fallback-runtime-error-message
  [err]
  (or (some-> err .-message)
      (str err)))

(defn- text-or
  [fallback value]
  (or (not-empty (str/trim (str value)))
      fallback))

(defn- report-not-carried-out!
  [{:keys [store request show-toast!]} message]
  (swap! store submission/not-carried-out request message)
  (show-toast! store :error message))

(defn- report-unknown-outcome!
  [{:keys [store request show-toast!]} mode-label message]
  (swap! store submission/outcome-unknown request message)
  (show-toast! store :error (account-requests/unconfirmed-notice mode-label message)))

(defn- fetch-and-consume-rejection!
  [fetch! & args]
  (when (fn? fetch!)
    (when-let [request (apply fetch! args)]
      (when (instance? js/Promise request)
        (.catch request (fn [_] nil))))))

(defn- read-vaults-again!
  [{:keys [store dispatch! fetch-user-vault-equities!]} vault-address account-address]
  (when (and (fn? dispatch!) (string? vault-address))
    (route-modules/dispatch-route-actions-after-load! store dispatch! (str "/vaults/" vault-address)
                                                      [[:actions/load-vault-detail vault-address]])
    (route-modules/dispatch-route-actions-after-load! store dispatch! "/vaults"
                                                      [[:actions/load-vaults]]))
  (when (and (not= :unified (get-in @store [:account :mode]))
             (user-equities/requested-account-active? store account-address))
    (fetch-and-consume-rejection! fetch-user-vault-equities!
                                  store
                                  account-address
                                  {:priority :high
                                   :force-refresh? true})))

(defn- not-ready-message
  [state mode-label]
  (let [agent-status (get-in state [:wallet :agent :status])
        transfer (str/lower-case mode-label)]
    (or (not-empty (account-context/mutations-blocked-message state))
        (account-context/main-account-only-message state :vault-transfer)
        (when (nil? (get-in state [:wallet :address]))
          (str "Connect your wallet before submitting a " transfer "."))
        (case agent-status
          :ready nil
          :locked (str "Unlock trading before submitting a " transfer ".")
          :unlocking (str "Awaiting passkey before submitting a " transfer ".")
          (str "Enable trading before submitting a " transfer ".")))))

(defn api-submit-vault-transfer!
  "Resolves to the answer of the exchange, to {:delivery :unknown} when the transfer may
  have been carried out, and to nil when it was not."
  [{:keys [store
           request
           submit-vault-transfer!
           exchange-response-error
           runtime-error-message
           show-toast!
           default-vault-transfer-modal-state]
    :or {submit-vault-transfer! trading-api/submit-vault-transfer!
         exchange-response-error fallback-exchange-response-error
         runtime-error-message fallback-runtime-error-message
         show-toast! (fn [_store _kind _message] nil)
         default-vault-transfer-modal-state transfer-state/default-vault-transfer-modal-state}
    :as deps}]
  (let [state @store
        deps* (assoc deps :show-toast! show-toast!)
        action (:action request)
        account-address (account-context/effective-account-address state)
        vault-address (or (vault-identity/normalize-vault-address (:vault-address request))
                          (vault-identity/normalize-vault-address (:vaultAddress action)))
        mode-label (if (true? (:isDeposit action)) "Deposit" "Withdraw")]
    (swap! store submission/note-request request)
    (if-let [message (not-ready-message state mode-label)]
      (report-not-carried-out! deps* message)
      (.then (submit-vault-transfer! store (get-in state [:wallet :address]) action)
             (fn [resp]
               (if (= "ok" (:status resp))
                 (do
                   (swap! store submission/succeeded request (default-vault-transfer-modal-state))
                   (show-toast! store :success (str mode-label " submitted."))
                   (read-vaults-again! deps* vault-address account-address))
                 (report-not-carried-out! deps*
                                          (str mode-label " failed: "
                                               (text-or "Unknown exchange error"
                                                        (exchange-response-error resp)))))
               resp)
             (fn [err]
               (let [message (account-requests/failure-text
                              (str mode-label " failed: ")
                              (text-or "Unknown runtime error" (runtime-error-message err))
                              err)]
                 (if (account-requests/outcome-unknown? err)
                   (do
                     (report-unknown-outcome! deps* mode-label message)
                     (read-vaults-again! deps* vault-address account-address)
                     {:delivery :unknown})
                   (do
                     (report-not-carried-out! deps* message)
                     nil))))))))
