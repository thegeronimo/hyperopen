(ns hyperopen.staking.submission
  "Which staking form waits for the answer to which request, and for which account the
  popover was opened."
  (:require [hyperopen.account.requests :as account-requests]
            [hyperopen.staking.account-scope :as account-scope]))

(def ^:private forms
  {:deposit? {:popover :transfer :amount :deposit-amount}
   :withdraw? {:popover :transfer :amount :withdraw-amount}
   :delegate? {:popover :stake :amount :delegate-amount}
   :undelegate? {:popover :unstake :amount :undelegate-amount}})

(def form-error-path
  [:staking-ui :form-error])

(defn- waiting-path
  [form]
  [:staking-ui :submitting form])

(defn- request-path
  [form]
  [:staking-ui :awaited-request form])

(defn- amount-path
  [form]
  [:staking-ui (get-in forms [form :amount])])

(defn opened-popover
  [state kind anchor]
  (account-requests/opened-for-this-account state {:open? true :kind kind :anchor anchor}))

(defn blocked-message
  "Why no form of the open popover may send anything, or nil."
  [state]
  (or (account-scope/mutations-blocked-message state)
      (account-requests/dialog-refusal state (get-in state [:staking-ui :action-popover]))))

(defn waiting?
  [state form]
  (true? (get-in state (waiting-path form))))

(defn start-effects
  [form]
  [[:effects/save form-error-path nil]
   [:effects/save (waiting-path form) true]])

(defn refusal-effects
  [form message]
  [[:effects/save form-error-path message]
   [:effects/save (waiting-path form) false]])

(defn reopened-form-writes
  "Opening a form again starts it afresh, so that a wallet prompt that is never answered
  does not block it for good. The request it was waiting for no longer touches it."
  [state popover]
  (into []
        (mapcat (fn [form]
                  (when (and (= popover (get-in forms [form :popover]))
                             (waiting? state form))
                    [[(waiting-path form) false]
                     [(amount-path form) ""]])))
        (keys forms)))

(defn note-request
  [state form request]
  (assoc-in state (request-path form) request))

(defn- waits-for?
  [state form request]
  (and (waiting? state form)
       (identical? request (get-in state (request-path form)))))

(defn- another-form-open?
  "True while the popover shows a form that did not send `request`."
  [state form request]
  (let [{:keys [open? kind]} (get-in state [:staking-ui :action-popover])]
    (boolean (and open?
                  (or (not= kind (get-in forms [form :popover]))
                      (not (waits-for? state form request)))))))

(defn succeeded
  "The state after the exchange has carried out `request`. Only the form that waits for
  this answer is freed and emptied."
  [state form request]
  (cond-> state
    (waits-for? state form request)
    (-> (assoc-in (waiting-path form) false)
        (assoc-in (amount-path form) ""))))

(defn not-carried-out
  "The state after `request` ended without a success. The amount stays, and the message is
  left out while another form is open that it is not about."
  [state form request message]
  (cond-> state
    (waits-for? state form request)
    (assoc-in (waiting-path form) false)

    (not (another-form-open? state form request))
    (assoc-in form-error-path message)))
