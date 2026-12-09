(ns hyperopen.vaults.detail.transfer
  (:require [clojure.string :as str]
            [hyperopen.funding.domain.availability :as funding-availability]
            [hyperopen.i18n.locale :as i18n-locale]
            [hyperopen.utils.formatting :as fmt]
            [hyperopen.vaults.application.transfer-state :as transfer-state]
            [hyperopen.vaults.domain.identity :as vault-identity]
            [hyperopen.vaults.domain.transfer-policy :as vault-transfer-policy]))

(def ^:private ms-per-day
  (* 24 60 60 1000))

(defn- optional-number
  [value]
  (cond
    (number? value)
    (when (js/isFinite value)
      value)

    (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed)
        (let [parsed (js/Number trimmed)]
          (when (js/isFinite parsed)
            parsed))))

    :else nil))

(defn- optional-int
  [value]
  (some-> value optional-number js/Math.round))

(defn- non-blank-text
  [value]
  (let [text (some-> value str str/trim)]
    (when (seq text)
      text)))

(defn- format-usdc-display
  [value]
  (let [n (max 0 (or (optional-number value) 0))]
    (fmt/format-fixed-number n 2)))

(defn- format-usdc-input
  [value locale]
  (let [amount (max 0 (or (optional-number value) 0))
        formatter (js/Intl.NumberFormat.
                   (i18n-locale/coalesce-locale locale)
                   #js {:useGrouping false
                        :numberingSystem "latn"
                        :minimumFractionDigits 0
                        :maximumFractionDigits 2})]
    (.format formatter amount)))

(defn- default-deposit-lockup-days
  [vault-name]
  (vault-transfer-policy/deposit-lockup-days nil vault-name))

(defn- follower-lockup-days
  [details]
  (let [entry-ms (optional-int (get-in details [:follower-state :vault-entry-time-ms]))
        lockup-ms (optional-int (get-in details [:follower-state :lockup-until-ms]))]
    (when (and (number? entry-ms)
               (number? lockup-ms)
               (> lockup-ms entry-ms))
      (let [days (js/Math.round (/ (- lockup-ms entry-ms) ms-per-day))]
        (when (pos? days)
          days)))))

(defn- vault-deposit-lockup-days
  [details vault-name]
  (or (follower-lockup-days details)
      (default-deposit-lockup-days vault-name)))

(defn- vault-transfer-deposit-max-usdc
  [state]
  (vault-transfer-policy/floor-to-usdc-cents
   (or (optional-number (vault-transfer-policy/deposit-available-usdc state))
       (optional-number (funding-availability/withdrawable-usdc state))
       0)))

(defn read-model
  [state {:keys [vault-address vault-name details]}]
  (let [vault-name* (or (non-blank-text vault-name)
                        "Vault")
        deposit-max-usdc (vault-transfer-deposit-max-usdc state)
        deposit-lockup-days (vault-deposit-lockup-days details vault-name*)
        raw-vault-transfer-modal (get-in state [:vaults-ui :vault-transfer-modal])
        vault-transfer-modal* (merge (transfer-state/default-vault-transfer-modal-state)
                                     (if (map? raw-vault-transfer-modal)
                                       raw-vault-transfer-modal
                                       {}))
        vault-transfer-vault-address (or (vault-identity/normalize-vault-address
                                          (:vault-address vault-transfer-modal*))
                                         vault-address)
        vault-transfer-mode (vault-transfer-policy/normalize-vault-transfer-mode
                             (:mode vault-transfer-modal*))
        vault-transfer-open? (and (true? (:open? vault-transfer-modal*))
                                  (= vault-transfer-vault-address vault-address))
        vault-transfer-preview (vault-transfer-policy/vault-transfer-preview
                                state
                                (assoc vault-transfer-modal*
                                       :vault-address vault-transfer-vault-address
                                       :mode vault-transfer-mode))
        vault-transfer-submitting? (true? (:submitting? vault-transfer-modal*))
        vault-transfer-submit-disabled? (or vault-transfer-submitting?
                                            (not (:ok? vault-transfer-preview)))
        vault-transfer-confirm-label (if vault-transfer-submitting?
                                      (if (= vault-transfer-mode :deposit)
                                        "Depositing..."
                                        "Withdrawing...")
                                      (if (= vault-transfer-mode :deposit)
                                        "Deposit"
                                        "Withdraw"))
        deposit-allowed? (vault-transfer-policy/vault-transfer-deposit-allowed? state vault-address)]
    {:can-open-deposit? deposit-allowed?
     :can-open-withdraw? true
     :open? vault-transfer-open?
     :mode vault-transfer-mode
     :vault-address vault-transfer-vault-address
     :deposit-max-usdc deposit-max-usdc
     :deposit-max-display (format-usdc-display deposit-max-usdc)
     :deposit-max-input (format-usdc-input deposit-max-usdc (get-in state [:ui :locale]))
     :deposit-lockup-days deposit-lockup-days
     :deposit-lockup-copy (str "Deposit funds to "
                               vault-name*
                               ". The deposit lock-up period is "
                               deposit-lockup-days
                               " "
                               (if (= 1 deposit-lockup-days)
                                 "day."
                                 "days."))
     :amount-input (:amount-input vault-transfer-modal*)
     :withdraw-all? (true? (:withdraw-all? vault-transfer-modal*))
     :submitting? vault-transfer-submitting?
     :error (:error vault-transfer-modal*)
     :preview-ok? (:ok? vault-transfer-preview)
     :preview-message (:display-message vault-transfer-preview)
     :title (if (= vault-transfer-mode :deposit)
              "Deposit"
              "Withdraw")
     :confirm-label vault-transfer-confirm-label
     :submit-disabled? vault-transfer-submit-disabled?}))
