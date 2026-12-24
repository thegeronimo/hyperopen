(ns hyperopen.funding.application.gas-topup-effects
  "The one-click gas fix of the Transfer dialog: a HYPE Spot -> HyperEVM `sendAsset`
  that leaves the user's HyperEVM -> Core draft untouched."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.funding.application.hyperevm-run-state :as hyperevm-run-state]
            [hyperopen.funding.domain.transfer-invariants :as transfer-invariants]
            [hyperopen.funding.submit-outcome :as submit-outcome]
            [hyperopen.hyperevm.domain.gas-topup :as gas-topup]))

(def ^:private failure-prefix
  "Gas top-up failed: ")

(def ^:private gas-topup-path
  [:funding-ui :modal :transfer-gas-topup])

(defn- claim-gas-topup
  "`state` with the fix the action just marked `{:status :submitting}`
   stamped with `topup-id`, so only this top-up's outcome lands on it. A fix
   that is not freshly submitting (closed modal, another top-up's) is left
   alone."
  [state topup-id]
  (let [topup (get-in state gas-topup-path)]
    (if (and (true? (get-in state [:funding-ui :modal :open?]))
             (= :submitting (:status topup))
             (nil? (:id topup)))
      (assoc-in state (conj gas-topup-path :id) topup-id)
      state)))

(defn- claim-gas-topup!
  "Claim the fix for this top-up; returns its id, or nil when there was
   nothing to claim (its outcome then only toasts)."
  [store topup-id]
  (let [[_ after] (swap-vals! store claim-gas-topup topup-id)]
    (when (= topup-id (get-in after (conj gas-topup-path :id)))
      topup-id)))

(defn- set-gas-topup-status!
  "Record the gas top-up's outcome on the fix only, never on the draft, and
   only while the open modal still shows this top-up (`topup-id`) submitting:
   a closed or reopened modal, even one with a newer top-up running, is left
   alone."
  [store topup-id status]
  (swap! store (fn [state]
                 (let [topup (get-in state gas-topup-path)]
                   (if (and (some? topup-id)
                            (true? (get-in state [:funding-ui :modal :open?]))
                            (= :submitting (:status topup))
                            (= topup-id (:id topup)))
                     (assoc-in state gas-topup-path (assoc status :id topup-id))
                     state)))))

(defn- gas-topup-failed!
  ([deps topup-id message]
   (gas-topup-failed! deps topup-id message nil))
  ([{:keys [store show-toast!]} topup-id message doubt]
   (let [status (merge {:status :failed :error message} doubt)
         state (set-gas-topup-status! store topup-id status)
         shown? (= (assoc status :id topup-id) (get-in state gas-topup-path))]
     (show-toast! store :error (if shown? message (submit-outcome/lasting-toast message))))))

(defn- doubt
  "What the fix has to remember when a top-up may have been sent."
  [err]
  (let [same-again? (submit-outcome/same-again-is-safe? err)]
    (when (or (account-requests/outcome-unknown? err)
              (not same-again?))
      {:maybe-sent? true
       :same-again? same-again?})))

(defn submit-gas-topup!
  "Sends the gas top-up (`:purpose :gas-topup`). Its status lives at
   `[:funding-ui :modal :transfer-gas-topup]`: `:sent` on success (the modal stays
   open), `{:status :failed :error ..}` on any refusal or failure, so the fix is never
   stuck submitting and the draft's `:error` and `:submitting?` are never written. A
   top-up without a clear answer also carries `:maybe-sent?`, and `:same-again? false`
   when another press would be a second one. The effect first stamps the fix with this
   top-up's id (`claim-gas-topup!`) and writes only while the fix still carries it. One
   that another press would repeat is also remembered outside the modal, for the next one
   that is opened (`hyperopen.hyperevm.domain.gas-topup`). A top-up that may have been
   sent starts the HyperEVM fast poll, so the gas block clears as soon as the HYPE lands."
  [{:keys [store
           request
           dispatch!
           submit-send-asset!
           exchange-response-error
           runtime-error-message
           show-toast!
           refresh-after-funding-submit!] :as deps}]
  (let [topup-id (claim-gas-topup! store (hyperevm-run-state/next-flow-id deps))
        blocked-message (account-context/mutations-blocked-message @store)
        address (get-in @store [:wallet :address])
        refresh-address (or (account-context/effective-account-address @store) address)
        action (:action request)
        held-before (gas-topup/held-wei @store address)
        remember! (fn [status]
                    (swap! store gas-topup/remember address status held-before
                           (hyperevm-run-state/now deps)))
        invariant-error (transfer-invariants/check-request @store request)
        refresh! (fn []
                   (refresh-after-funding-submit! store dispatch! refresh-address)
                   (hyperevm-run-state/refresh-hyperevm-after-transfer! deps))]
    (cond
      (seq blocked-message)
      (gas-topup-failed! deps topup-id blocked-message)

      (nil? address)
      (gas-topup-failed! deps topup-id "Connect your wallet before transferring funds.")

      (seq invariant-error)
      (gas-topup-failed! deps topup-id invariant-error)

      (not= "sendAsset" (:type action))
      (gas-topup-failed! deps topup-id "The gas top-up must be a Spot to HyperEVM send.")

      :else
      (.then (submit-send-asset! store address action)
             (fn [resp]
               (if (= "ok" (:status resp))
                 (do
                   (remember! {:status :sent})
                   (set-gas-topup-status! store topup-id {:status :sent})
                   (show-toast! store :success
                                (str "Sent " (:amount action) " HYPE to HyperEVM for gas."))
                   (refresh!))
                 (let [text (str/trim (str (exchange-response-error resp)))]
                   (gas-topup-failed! deps topup-id
                                      (str failure-prefix
                                           (if (seq text) text "Unknown exchange error")))))
               resp)
             (fn [err]
               (let [message (submit-outcome/error-sentence failure-prefix
                                                            (runtime-error-message err)
                                                            err)
                     doubt* (doubt err)]
                 (when (false? (:same-again? doubt*))
                   (remember! (merge {:status :failed :error message} doubt*)))
                 (gas-topup-failed! deps topup-id message doubt*)
                 (when (account-requests/outcome-unknown? err)
                   (refresh!)))
               nil)))))
