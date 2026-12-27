(ns hyperopen.account.requests
  "The requests of an account that are on their way, noted outside the dialogs that
  started them, and the account a stored request was made for."
  (:require [hyperopen.account.context :as account-context]))

(def under-way-message
  "This is still being sent. Wait for the answer.")

(def unconfirmed-message
  "The last one was not confirmed and may have gone through. Check your account, then press again to send another one.")

(def pause-message
  "Sent once. Pause a moment to send another one.")

(def account-changed-message
  "The account was changed. Nothing was sent.")

(def unconfirmed
  "The answer of an effect whose request may have been carried out."
  ::unconfirmed)

(def carried-out
  "The answer of an effect whose request was carried out, if only in part."
  ::carried-out)

(def double-press-ms
  "Clicks on the same thing that follow each other faster are one press: a double click,
  or somebody who clicks until something happens."
  500)

(def ^:private clicks-before-the-hint
  "Fewer are a habit or impatience. Whoever goes on may be waiting for another request."
  3)

(def ^:private kinds-of-the-main-account
  "Requests that the main account makes, whichever subaccount is selected."
  #{:claim-referral-rewards :create-subaccount :funding-deposit :register-referrer
    :rename-subaccount :set-referrer :subaccount-transfer :vault-transfer})

(defn- note-key
  [state kind subject]
  [kind
   (account-context/owner-address state)
   (when-not (contains? kinds-of-the-main-account kind)
     (account-context/exchange-vault-address state))
   subject])

(defn- note
  [state kind subject]
  (get-in state [:account-requests (note-key state kind subject)]))

(defn under-way-since-ms
  [state kind subject]
  (:since-ms (note state kind subject)))

(defn under-way?
  "True while a request of this kind about this subject has no answer yet."
  ([state kind]
   (under-way? state kind nil))
  ([state kind subject]
   (some? (under-way-since-ms state kind subject))))

(defn moments-ago?
  "True when a click at `now-ms` follows on what was at `at-ms` too fast to be a press of
  its own."
  [at-ms now-ms]
  (<= 0 (- now-ms at-ms) (dec double-press-ms)))

(defn verdict
  "What stands in the way of a press at `now-ms` that would send a request of this kind
  about this subject, or nil. `typed-in` is what the user has filled in for it, where the
  form can ask for something else about the same subject.

  :under-way    the last one has no answer yet
  :same-press   the click follows on the last one, or nobody can have read yet what the
                user was asked
  :unconfirmed  nobody knows whether the last one was carried out, and the user has not
                been told so yet"
  [state {:keys [kind subject typed-in]} now-ms]
  (let [{:keys [since-ms answered-at-ms unconfirmed? asked-at-ms] :as last-one}
        (note state kind subject)]
    (cond
      (some? since-ms) :under-way
      (and (some-> answered-at-ms (moments-ago? now-ms))
           (= typed-in (:typed-in last-one))) :same-press
      (not unconfirmed?) nil
      (nil? asked-at-ms) :unconfirmed
      (moments-ago? asked-at-ms now-ms) :same-press)))

(defn begin
  [state kind subject {:keys [token since-ms typed-in]}]
  (assoc-in state
            [:account-requests (note-key state kind subject)]
            (cond-> {:token token :since-ms since-ms}
              typed-in (assoc :typed-in typed-in))))

(defn finish
  [state token]
  (update state :account-requests
          (fn [notes]
            (into {} (remove #(= token (:token (val %)))) notes))))

(defn- change-note
  [state token note]
  (update state :account-requests
          update-vals #(if (= token (:token %))
                         (merge note (select-keys % [:token :typed-in]))
                         %)))

(defn note-answer
  "Notes when the request of `token` got its answer and whether it was carried out."
  [state token at-ms carried-out?]
  (change-note state token {:answered-at-ms at-ms :carried-out? carried-out?}))

(defn leave-unconfirmed
  "Ends the request of `token` with an outcome that nobody knows."
  [state token]
  (change-note state token {:unconfirmed? true}))

(defn notes-after-asking
  "The notes of `state` once the user was told at `now-ms` that the last request of this
  kind about this subject was not confirmed. Its note stays, so that the second click of
  the same press does not pass for the answer."
  [state kind subject now-ms]
  (assoc-in (:account-requests state)
            [(note-key state kind subject) :asked-at-ms]
            now-ms))

(defn notes-after-same-press
  "The notes of `state` after a click at `now-ms` that is no press of its own. The next
  one is measured from here, so that clicking on and on stays one press. After a refusal
  it is not: nothing was carried out, and whoever has to close a position can go on."
  [state kind subject now-ms]
  (let [{:keys [carried-out? unconfirmed?]} (note state kind subject)
        measured-from (cond
                        carried-out? :answered-at-ms
                        unconfirmed? :asked-at-ms)]
    (cond-> (:account-requests state)
      measured-from (update (note-key state kind subject)
                            #(-> %
                                 (assoc measured-from now-ms)
                                 (update :clicks-held-back (fnil inc 0)))))))

(defn waits-for-another?
  "True for the click of the same press after which the user is to be told, once, how to
  send another request like the last one."
  [state kind subject]
  (let [{:keys [carried-out? clicks-held-back]} (note state kind subject)]
    (and (true? carried-out?)
         (= clicks-before-the-hint (inc (or clicks-held-back 0))))))

(defn- charged-account
  [state]
  {:owner (account-context/owner-address state)
   :vault (account-context/exchange-vault-address state)})

(defn for-this-account
  "Stamps a request that will be kept for a while with the account it is made for."
  [state request]
  (cond-> request
    (map? request) (assoc :charged-account (charged-account state))))

(defn opened-for-this-account
  "Stamps a dialog with the account it belongs to, for good: the one it is opened for or,
  when no wallet was connected by then, the first one it is used with."
  [state dialog]
  (if (or (some? (:charged-account dialog))
          (nil? (account-context/owner-address state)))
    dialog
    (for-this-account state dialog)))

(defn for-this-wallet
  "Reduces the stamp of a dialog that acts for the main account, whichever subaccount is
  selected, to the wallet."
  [dialog]
  (cond-> dialog
    (some? (:charged-account dialog)) (update :charged-account select-keys [:owner])))

(defn account-changed?
  "True when what the stamp of `request` names is another account by now."
  [state request]
  (let [charged (:charged-account request)]
    (and (some? charged)
         (not= charged (select-keys (charged-account state) (keys charged))))))

(defn refusal
  "Why a stored request must not be sent now, or nil."
  [state request]
  (when (account-changed? state request)
    account-changed-message))

(defn dialog-refusal
  "Why `dialog`, stamped with the account it was opened for, must not send anything,
  or nil."
  [state dialog]
  (when (account-changed? state dialog)
    (str account-changed-message " Close this window and open it again.")))

(defn outcome-unknown?
  "True for the error of a request that may have been carried out."
  [err]
  (= :unknown (:delivery (ex-data err))))

(defn tells-outcome?
  "True for an error of the sender whose own words say what became of the request."
  [err]
  (let [{:keys [delivery reason]} (ex-data err)]
    (and (some? delivery)
         (not= :not-prepared reason))))

(defn failure-text
  "The text for a request that ended with `err`. What the sender says about where the
  request got to stands for itself, because it may still be under way or have been
  carried out."
  [prefix error-text err]
  (if (tells-outcome? err)
    error-text
    (str prefix error-text)))

(defn lasting-notice
  "A toast that shows `text` whole and stays until it is dismissed. A toast that is only
  a text is cut after one line and gone after seconds."
  [headline text]
  {:headline headline
   :detail text
   :message text
   :auto-timeout? false})

(defn unconfirmed-notice
  "The toast for a request that may have been carried out. It lasts, because the dialog
  that asked for it may be gone. `what` names the request."
  [what text]
  (lasting-notice (str what " not confirmed") text))

(defn failure-notice
  "The toast for a request that ended with `err`, about which `text` is to be said."
  [what text err]
  (if (outcome-unknown? err)
    (unconfirmed-notice what text)
    text))
