(ns hyperopen.portfolio.optimizer.application.execution-account
  "The account that a plan, the ledger of a run and an order still working belong
  to. Each notes it as `:account-address`; what notes none is not judged. Orders
  are charged to the trading account, which need not be the account shown."
  (:require [hyperopen.account.context :as account-context]))

(def other-accounts-plan-message
  "This plan was not made for the account shown. Open the Execution tab again to plan for that account.")

(def other-accounts-orders-message
  "These orders were sent for another account and can't be resumed, reverted or updated here. Switch back to that account to go on with them.")

(defn other-account?
  "True when `noted` belongs to another account than `address`."
  [address noted]
  (and (some? address)
       (contains? noted :account-address)
       (not= address (:account-address noted))))

(defn not-traded?
  "True when `noted` belongs to another account than orders are charged to now."
  [state noted]
  (other-account? (account-context/active-trading-account-address state) noted))

(defn not-shown?
  "True when `noted` belongs to another account than the one shown."
  [state noted]
  (other-account? (account-context/effective-account-address state) noted))

(defn sized-for
  "The account whose holdings `last-successful-run` was worked out from. The shown
  account for a run that did not note any."
  [state last-successful-run]
  (get-in last-successful-run
          [:request-signature :request :current-portfolio :address]
          (account-context/effective-account-address state)))

(defn- disabled-message
  "Why nothing of `plan` must be sent, whatever is shown. That it was made in a
  read-only view is no such reason: the view may have been left since."
  [plan]
  (when (and (:execution-disabled? plan)
             (not= :read-only (:disabled-reason plan)))
    (or (:disabled-message plan)
        "Execution is disabled for this scenario.")))

(defn disabled?
  "True when `plan` was made as one that must not be sent, and that still holds."
  [state plan]
  (boolean (and (:execution-disabled? plan)
                (or (disabled-message plan)
                    (account-context/mutations-blocked-message state)))))

(defn send-refusal
  "Why nothing of `plan` must be sent now, nor of `ledger`, the run it goes on
  from. Nil when it may be. `stale-message` says that the recommendation is out of
  date, where that matters."
  [state {:keys [plan ledger stale-message]}]
  (or (disabled-message plan)
      (account-context/mutations-blocked-message state)
      (when (not-traded? state ledger)
        other-accounts-orders-message)
      stale-message
      (when (not-traded? state plan)
        other-accounts-plan-message)))
