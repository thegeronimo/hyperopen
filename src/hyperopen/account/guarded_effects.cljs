(ns hyperopen.account.guarded-effects
  "Which effects change an account, which of them act again when they are repeated, and
  what makes two requests the same one."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.order.typed-in :as typed-in]))

(defn- first-order
  [{:keys [action]}]
  (or (first (:orders action))
      (:twap action)))

(defn- order-subject
  "Buying, selling and closing are different decisions about an asset. The price and the
  size are left out, because pressing again computes them anew: `typed-in/order` tells
  whether the user has changed them."
  [_state request]
  (let [order (first-order request)]
    [(:a order) (true? (:b order)) (true? (:r order))]))

(defn- order-asset
  [_state request]
  (:a (first-order request)))

(defn- margin-asset
  [_state request]
  (get-in request [:action :asset]))

(defn- merged-outcome
  [_state request]
  (get-in request [:action :mergeOutcome :outcome]))

(defn- vault
  [_state request]
  (or (:vault-address request)
      (get-in request [:action :vaultAddress])))

(defn- subaccount
  [_state request]
  (account-context/normalize-address (:sub-account-user request)))

(defn- new-name
  [state request]
  [(subaccount state request) (:name request)])

(defn- borrowed-token
  [_state request]
  (get-in request [:action :token]))

(defn- signed-without-asking?
  "A unified account moves funds with a request that the wallet signs."
  [state _request]
  (not (account-context/subaccounts-owner-unified? state)))

(defn- whole-account
  [_state _request]
  nil)

(def guarded-effects
  "Effects that act again when they are repeated, or whose repeat the exchange refuses, so
  that a success would look like a failure. `:subject` tells which part of the account a
  request is about, `:applies?` which requests need the note at all. After an
  outcome that nobody knows, `:asks-again?` holds the next press back, once. With
  `:only-in-dialog?` that is only a press in the dialog: whoever adds margin from
  outside it works the amount out anew. A form that `:stays-filled-in?` after the answer
  would send the same again when somebody clicks on, so clicks that follow on the last
  one send nothing. Where `:typed-in` reads what the user has filled in, a click on
  something else is sent."
  {:effects/api-submit-order {:kind :order
                              :subject order-subject
                              :typed-in typed-in/order
                              :asks-again? true
                              :stays-filled-in? true}
   :effects/api-submit-position-tpsl {:kind :tpsl
                                      :subject order-asset
                                      :asks-again? true
                                      :stays-filled-in? true}
   :effects/api-submit-position-margin {:kind :margin
                                        :subject margin-asset
                                        :asks-again? true
                                        :only-in-dialog? true}
   :effects/api-submit-outcome-merge {:kind :outcome-merge :subject merged-outcome}
   :effects/api-submit-vault-transfer {:kind :vault-transfer :subject vault}
   :effects/api-submit-borrow-lend {:kind :borrow-lend :subject whole-account}
   :effects/api-submit-funding-repay {:kind :repay
                                      :subject borrowed-token
                                      :stays-filled-in? true}
   :effects/api-create-subaccount {:kind :create-subaccount :subject whole-account}
   :effects/api-transfer-subaccount {:kind :subaccount-transfer
                                     :subject subaccount
                                     :applies? signed-without-asking?}
   :effects/api-rename-subaccount {:kind :rename-subaccount :subject new-name}
   :effects/api-set-referrer {:kind :set-referrer :subject whole-account}
   :effects/api-register-referrer {:kind :register-referrer :subject whole-account}
   :effects/api-claim-referral-rewards {:kind :claim-referral-rewards :subject whole-account}
   :effects/execute-portfolio-optimizer-plan {:kind :optimizer-run
                                              :subject whole-account
                                              :may-take-long? true}
   :effects/run-portfolio-optimizer-vault-funding {:kind :optimizer-vault-funding
                                                   :subject whole-account
                                                   :may-take-long? true}})

(def repeatable-effects
  "Effects that change an account and need no note, with the reason."
  (let [wallet-asks "The wallet asks for each signature, and the sender uses only one of two identical ones."
        chain-asks "The wallet asks for each transaction. The dialog and the store remember the one under way."
        sets-a-value "The wallet asks for each signature, and a repeat sets the same value."
        own-journal "Writes each request to a journal before it leaves and never repeats it."]
    {:effects/api-submit-funding-send wallet-asks
     :effects/api-submit-funding-transfer wallet-asks
     :effects/api-submit-funding-withdraw wallet-asks
     :effects/api-submit-funding-deposit chain-asks
     :effects/api-submit-staking-deposit wallet-asks
     :effects/api-submit-staking-withdraw wallet-asks
     :effects/api-submit-staking-delegate wallet-asks
     :effects/api-submit-staking-undelegate wallet-asks
     :effects/api-cancel-order "An order can be cancelled only once."
     :effects/confirm-api-submit-order "Opens a question. Its answer sends the order."
     :effects/api-authorize-api-wallet sets-a-value
     :effects/api-remove-api-wallet sets-a-value
     :effects/enable-agent-trading "The wallet asks for each signature. A new trading key takes the place of the last one."
     :effects/vol-range-execute own-journal
     :effects/strategies-io own-journal}))

(defn guard-for
  "The guard under which `effect-id` sends `request`, or nil when it needs none."
  [state effect-id request]
  (when-let [{:keys [subject applies? typed-in] :as guard} (get guarded-effects effect-id)]
    (when (or (nil? applies?) (applies? state request))
      (cond-> (assoc guard :subject (subject state request))
        typed-in (assoc :typed-in (typed-in state))))))

(defn held-back
  "The effects of a press at `now-ms` that must not send `request` with `effect-id`, or
  nil when it can be sent. The reason goes to `error-path`, except for a click that only
  follows on the last one: that one is told nothing until it is clear that the user waits
  for another request, and never in place of what the last answer had to say."
  [state effect-id request {:keys [error-path now-ms]}]
  (when-let [{:keys [kind subject] :as guard} (guard-for state effect-id request)]
    (case (account-requests/verdict state guard now-ms)
      :under-way
      [[:effects/save error-path account-requests/under-way-message]]

      :same-press
      (let [notes [[:account-requests]
                   (account-requests/notes-after-same-press state kind subject now-ms)]]
        [[:effects/save-many
          (cond-> [notes]
            (and (account-requests/waits-for-another? state kind subject)
                 (nil? (get-in state error-path)))
            (conj [error-path account-requests/pause-message]))]])

      :unconfirmed
      [[:effects/save-many
        [[error-path account-requests/unconfirmed-message]
         [[:account-requests]
          (account-requests/notes-after-asking state kind subject now-ms)]]]]

      nil)))
