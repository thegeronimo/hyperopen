(ns hyperopen.wallet.agent-safety-policy
  "Decides whether the exchange is told to cancel the open orders in case this page stops
  renewing that, and for which accounts."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.trading-settings :as trading-settings]))

(def extended-ahead-ms
  (* 4 60 60 1000))

(def extended-refresh-ms
  (* 15 60 1000))

(defn mode
  [state]
  (trading-settings/open-order-safety-mode state))

(defn policy
  [state {:keys [strict-ahead-ms strict-refresh-ms]}]
  (case (mode state)
    :off
    {:mode :off
     :enabled? false
     :ahead-ms nil
     :refresh-ms nil}

    :extended
    {:mode :extended
     :enabled? true
     :ahead-ms extended-ahead-ms
     :refresh-ms extended-refresh-ms}

    {:mode :strict
     :enabled? true
     :ahead-ms strict-ahead-ms
     :refresh-ms strict-refresh-ms}))

(def ^:private repeat-ms
  4000)

(def ^:private quick-repeats
  "As many as fit into what is left of the shortest time when a renewal fails."
  6)

(defn wait-ms
  "How long to wait before an account is told again: `refresh-ms` after an answer, much less
  after `failures` in a row, so that a short break in the connection does not use up the
  time that was set last. An account that goes on failing is asked for ever more rarely."
  [refresh-ms failures]
  (if (zero? failures)
    refresh-ms
    (min (or refresh-ms extended-refresh-ms)
         (* repeat-ms (js/Math.pow 2 (max 0 (- failures quick-repeats)))))))

(defn signing-owner
  "The connected wallet while its trading key can sign, or nil."
  [{:keys [wallet]}]
  (let [{:keys [address connected? agent]} wallet]
    (when (and connected?
               (seq address)
               (= :ready (:status agent)))
      address)))

(defn account-in-use
  "The account that orders go to now, or nil while nobody can sign for one or while it is
  not known yet whether the saved subaccount belongs to the wallet."
  [state]
  (when-let [owner (signing-owner state)]
    (when-not (account-context/selected-subaccount-unavailable? state)
      {:owner-address owner
       :vault-address (account-context/exchange-vault-address state)})))

(defn accounts-to-tell
  "The accounts whose timer is to be set or cleared now: the one in use and, of `armed`,
  the accounts for which this page has set a timer, those that the wallet can sign for.
  Selecting another account does not end the promise that was made for the last one."
  [state armed]
  (let [owner (signing-owner state)
        in-use (account-in-use state)]
    (cond-> (into [] (filter #(and (= owner (:owner-address %))
                                   (not= in-use %)))
                  armed)
      in-use (conj in-use))))

(defn fingerprint
  "Changes whenever the timers have to be set or cleared anew."
  [state]
  [(signing-owner state)
   (get-in state [:wallet :agent :agent-address])
   (account-in-use state)
   (mode state)])

(defn same-inputs?
  "True when the two states cannot differ in their fingerprint. Market data changes the
  state many times a second."
  [state other]
  (every? #(identical? (get state %) (get other %))
          [:wallet :account-context :trading-settings]))
