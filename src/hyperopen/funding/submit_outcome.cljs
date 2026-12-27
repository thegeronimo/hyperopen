(ns hyperopen.funding.submit-outcome
  "What an error says about the request it ended: the sentence for the user, and
  whether pressing the same button again could carry the request out twice."
  (:require [clojure.string :as str]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading.signed-post :as signed-post]))

(def tells-outcome? account-requests/tells-outcome?)

(defn nothing-sent?
  "True when the sender did not let the request leave the computer: the wallet did not
  sign it, or there is no connection. It says the same of a request whose twin is on its
  way or was sent, which does not count here."
  [err]
  (contains? #{:not-prepared :offline} (:reason (ex-data err))))

(defn error-sentence
  "The text for `err`, whose own message is `text`. After an error that is not of the
  sender the request never left, so it gets `prefix`."
  [prefix text err]
  (let [text* (str/trim (str text))]
    (cond
      (str/blank? text*) (str prefix "Unknown runtime error")
      (tells-outcome? err) text*
      :else (str prefix text*))))

(defn lasting-toast
  "The toast for an error that no dialog shows."
  [message]
  (account-requests/lasting-notice "Your last request" message))

(defn held-by-sender?
  "True when the sender still holds the signed request and posts that when the identical
  one is sent again."
  [err]
  (signed-post/may-be-posted-again? err))

(defn same-again-is-safe?
  "True when the identical wallet-signed request can be sent again after `err` without
  being carried out twice: it never left, or the sender still holds the signed one and
  posts that."
  [err]
  (or (not (tells-outcome? err))
      (nothing-sent? err)
      (held-by-sender? err)))
