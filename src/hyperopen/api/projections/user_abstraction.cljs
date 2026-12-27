(ns hyperopen.api.projections.user-abstraction
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.errors :as api-errors]))

(defn- shown-address?
  [state requested-address]
  (= requested-address
     (some-> (account-context/effective-account-address state)
             str
             str/lower-case)))

(defn apply-user-abstraction-snapshot
  [state requested-address snapshot]
  (if (shown-address? state requested-address)
    (assoc state :account snapshot)
    state))

(defn apply-user-abstraction-error
  [state requested-address err]
  (if (shown-address? state requested-address)
    (assoc-in state [:account :error] (:message (api-errors/normalize-error err)))
    state))
