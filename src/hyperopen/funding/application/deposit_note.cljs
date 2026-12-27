(ns hyperopen.funding.application.deposit-note
  "The deposit that a wallet is busy with, noted outside the dialog. A wallet has one at
  a time, whichever subaccount is selected: all of them spend from the wallet itself and
  are credited to its main account."
  (:require [hyperopen.account.requests :as account-requests]))

(def under-way-message
  (str "Your last deposit is not finished. Answer it in your wallet, or wait until it is "
       "confirmed. If your wallet shows nothing, reload this page."))

(defn under-way?
  [state]
  (account-requests/under-way? state :funding-deposit))

(defn begin
  [state token now-ms]
  (account-requests/begin state :funding-deposit nil {:token token :since-ms now-ms}))

(defn finish
  [state token]
  (account-requests/finish state token))
