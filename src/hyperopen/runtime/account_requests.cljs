(ns hyperopen.runtime.account-requests
  "Keeps one decision of the user from being sent twice.

  A guarded effect is not started again while the same one is still on its way for the
  same account and subject. The note about it lives in the store, so closing, reopening
  or replacing a dialog does not lose it. It counts as on its way until its own answer
  comes or, with a few exceptions, for two minutes. Where the form stays filled in, the
  note is kept after the answer: when something was carried out, clicking on sends nothing
  either. When nobody knows how it ended, the next one is held back once."
  (:require [hyperopen.account.guarded-effects :as guarded-effects]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]))

(def ^:private longest-request-ms 120000)

(defonce ^:private last-token (atom 0))

(defn- hold-back!
  [store kind message]
  (order-adapters/show-order-feedback-toast! store kind message)
  nil)

(defn- give-up-waiting!
  [store {:keys [asks-again?]} token]
  (swap! store
         (if asks-again?
           account-requests/leave-unconfirmed
           account-requests/finish)
         token))

(defn- end-note!
  [store {:keys [stays-filled-in?]} token answer]
  (cond
    (= account-requests/unconfirmed answer)
    (swap! store account-requests/leave-unconfirmed token)

    stays-filled-in?
    (swap! store account-requests/note-answer token (platform/now-ms)
           (= account-requests/carried-out answer))

    :else
    (swap! store account-requests/finish token)))

(defn- change-notes!
  "Replaces the notes by what `change`, one of the functions `notes-after-…`, makes of
  them after a click at `now-ms`."
  [store change {:keys [kind subject]} now-ms]
  (swap! store #(assoc % :account-requests (change % kind subject now-ms))))

(defn- answer-of-one-that-broke-off
  "An effect shows a failure itself. One that throws did so on the way there, when its
  request may long have been carried out."
  [{:keys [asks-again?]}]
  (if asks-again?
    account-requests/unconfirmed
    account-requests/carried-out))

(defn- send-noted!
  [store {:keys [kind subject typed-in may-take-long?] :as guard} send!]
  (let [token (swap! last-token inc)
        timer (when-not may-take-long?
                (platform/set-timeout! #(give-up-waiting! store guard token)
                                       longest-request-ms))
        stop-waiting! #(some-> timer platform/clear-timeout!)
        nothing-sent! (fn []
                        (stop-waiting!)
                        (swap! store account-requests/finish token))]
    (swap! store account-requests/begin kind subject
           {:token token :since-ms (platform/now-ms) :typed-in typed-in})
    (try
      (let [result (send!)]
        (if (fn? (some-> result .-then))
          (.then result
                 (fn [answer]
                   (stop-waiting!)
                   (end-note! store guard token answer)
                   answer)
                 (fn [err]
                   (stop-waiting!)
                   (end-note! store guard token (answer-of-one-that-broke-off guard))
                   (throw err)))
          (do
            (nothing-sent!)
            result)))
      (catch :default err
        (nothing-sent!)
        (throw err)))))

(defn- verdict-on
  [state {:keys [only-in-dialog?] :as guard} now-ms]
  (let [verdict (account-requests/verdict state guard now-ms)]
    (when-not (and only-in-dialog? (not= :under-way verdict))
      verdict)))

(defn run-once!
  "Runs `send!` and notes it until the promise it returns has settled. Until then a
  second call with the same kind and subject does nothing. A `send!` that answers
  `account-requests/unconfirmed` holds the next call back, once, and one that answers
  `account-requests/carried-out` those that come of clicking on and on."
  [store {:keys [kind subject] :as guard} send!]
  (let [state @store
        now-ms (platform/now-ms)]
    (case (verdict-on state guard now-ms)
      :under-way
      (when (> (- now-ms (account-requests/under-way-since-ms state kind subject))
               account-requests/double-press-ms)
        (hold-back! store :info account-requests/under-way-message))

      :same-press
      (do
        (change-notes! store account-requests/notes-after-same-press guard now-ms)
        (when (account-requests/waits-for-another? state kind subject)
          (hold-back! store :info account-requests/pause-message)))

      :unconfirmed
      (do
        (change-notes! store account-requests/notes-after-asking guard now-ms)
        (hold-back! store :error (account-requests/lasting-notice
                                  "Nothing was sent"
                                  account-requests/unconfirmed-message)))

      (send-noted! store guard send!))))

(defn wrap-effect-handler
  [effect-id handler]
  (if (contains? guarded-effects/guarded-effects effect-id)
    (fn [ctx store & args]
      (let [send! #(apply handler ctx store args)]
        (if-let [guard (guarded-effects/guard-for @store effect-id (first args))]
          (run-once! store guard send!)
          (send!))))
    handler))
