(ns hyperopen.hyperevm.domain.gas-topup
  "The HYPE that the Transfer dialog sends to a wallet's HyperEVM side for gas.

   HYPE that is on its way is not in the balance yet, so the dialog would offer
   the same top-up again. Closing the dialog forgets the status it shows, so
   `[:hyperevm :gas-topups <owner>]` keeps the last top-up that was or may have
   been carried out."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.hyperevm.domain.balances :as balances]))

(def arrival-ms
  "A balance read this long after a top-up shows it, if it was carried out."
  60000)

(defn under-way?
  "Whether a top-up with this status may be on its way."
  [{:keys [status maybe-sent?]}]
  (or (contains? #{:submitting :sent} status)
      (true? maybe-sent?)))

(defn- path
  [owner]
  [:hyperevm :gas-topups (account-context/normalize-address owner)])

(defn held-wei
  "What `owner` holds on HyperEVM as far as is known, or nil."
  [state owner]
  (:native-wei (balances/entry state owner)))

(defn remember
  "Keeps the `status` of a top-up that ended at `now-ms`. `held-before` is what `owner`
   held when it was pressed."
  [state owner status held-before now-ms]
  (assoc-in state (path owner) {:status status :held-before held-before :ended-at-ms now-ms}))

(defn- arrived?
  [held-before held-now]
  (boolean (and held-before
                held-now
                (> (js/BigInt held-now) (js/BigInt held-before)))))

(defn awaited
  "The status of `owner`'s last top-up until the balance shows it, or was read so late
   that it would, else nil."
  [state owner]
  (let [{:keys [status held-before ended-at-ms]} (get-in state (path owner))
        {:keys [native-wei loaded-at-ms]} (balances/entry state owner)]
    (when (and status
               (not (arrived? held-before native-wei))
               (not (and (number? loaded-at-ms)
                         (>= loaded-at-ms (+ ended-at-ms arrival-ms)))))
      status)))
