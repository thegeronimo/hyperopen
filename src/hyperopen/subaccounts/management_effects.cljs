(ns hyperopen.subaccounts.management-effects
  "Creates and renames subaccounts and moves funds between them and the master account."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.funding.domain.spot-tokens :as spot-tokens]
            [hyperopen.platform :as platform]
            [hyperopen.subaccounts.submission :as submission]))

(defn- text
  [value]
  (some-> value str str/trim not-empty))

(defn- error-text
  [err]
  (or (text (some-> err .-message))
      (text err)))

(defn- no-toast!
  [_store _kind _message]
  nil)

(defn- owner-address
  [store]
  (account-context/owner-address @store))

(defn- settle!
  "Calls one of the functions with the answer: `carried-out!`, or `not-carried-out!` and
  `outcome-unknown!` with the text of the exchange or the error, which may be nil. What
  goes wrong after a success is not reported as a failure of the request."
  [answer runtime-error-message {:keys [carried-out! not-carried-out! outcome-unknown!]}]
  (.then answer
         (fn [resp]
           (if (= "ok" (:status resp))
             (carried-out!)
             (not-carried-out! (or (text (:error resp))
                                   (text (:response resp))))))
         (fn [err]
           (let [message (or (text (runtime-error-message err))
                             (error-text err))]
             (if (account-requests/outcome-unknown? err)
               (outcome-unknown! message)
               (not-carried-out! message))))))

(def ^:private list-wait-ms
  "How long the next request of the same kind waits at most for a list that includes the
  last one."
  5000)

(defn- read-list-again!
  "Reads the list again and calls `then!` once it is there. The promise that it returns
  does not wait longer than `list-wait-ms`."
  ([deps]
   (read-list-again! deps (fn [])))
  ([{:keys [load-subaccounts!] :as deps} then!]
   (js/Promise.
    (fn [resolve reject]
      (let [timer (platform/set-timeout! #(resolve nil) list-wait-ms)
            settle (fn [settle!]
                     (fn [value]
                       (platform/clear-timeout! timer)
                       (settle! value)))]
        (-> (js/Promise.resolve (load-subaccounts! (assoc deps :force-refresh? true)))
            (.then (fn [rows]
                     (then!)
                     rows))
            (.then (settle resolve) (settle reject))))))))

(defn- report-unknown-outcome!
  "Reading the list again clears the message of the page, so it is shown once more
  afterwards, unless another wallet is shown by then."
  [{:keys [store show-toast!] :as deps :or {show-toast! no-toast!}} what show-message message]
  (let [owner (owner-address store)]
    (show-toast! store :error (account-requests/unconfirmed-notice what message))
    (swap! store show-message message)
    (.then (read-list-again! deps #(when (= owner (owner-address store))
                                     (swap! store show-message message)))
           (constantly nil))))

(defn create-subaccount!
  [{:keys [store request create-sub-account! runtime-error-message]
    :as deps
    :or {create-sub-account! trading-api/create-sub-account!
         runtime-error-message error-text}}]
  (let [owner (owner-address store)
        name* (or (:name request)
                  (get-in @store [:account-context :subaccounts :create-name]))
        answered! #(swap! store submission/creation-answered request %)]
    (swap! store submission/note-creation request)
    (settle!
     (create-sub-account! store owner name*)
     runtime-error-message
     {:carried-out! (fn []
                      (answered! {})
                      (read-list-again! deps))
      :not-carried-out! (fn [message]
                          (answered! {:keep-form? true})
                          (swap! store submission/show-message
                                 (or message "Subaccount creation failed.")))
      :outcome-unknown! (fn [message]
                          (answered! {})
                          (report-unknown-outcome! deps "New subaccount"
                                                   submission/show-message message))})))

(defn rename-subaccount!
  [{:keys [store request modify-sub-account! runtime-error-message]
    :as deps
    :or {modify-sub-account! trading-api/modify-sub-account!
         runtime-error-message error-text}}]
  (let [owner (owner-address store)
        address (account-context/normalize-address (:sub-account-user request))
        answered! #(swap! store submission/rename-answered address)]
    (settle!
     (modify-sub-account! store owner address (:name request))
     runtime-error-message
     {:carried-out! (fn []
                      (answered!)
                      (read-list-again! deps))
      :not-carried-out! (fn [message]
                          (answered!)
                          (swap! store submission/show-message
                                 (or message "Subaccount rename failed.")))
      :outcome-unknown! (fn [message]
                          (answered!)
                          (report-unknown-outcome! deps "New name"
                                                   submission/show-message message))})))

(defn- transfer-token-label
  [token]
  (let [token* (text token)]
    (cond
      (nil? token*) "USDC"
      (str/includes? token* ":") (first (str/split token* #":" 2))
      :else token*)))

(defn- subaccount-name
  [state address]
  (or (some (fn [row]
              (when (= address (account-context/normalize-address (:sub-account-user row)))
                (text (:name row))))
            (get-in state [:account-context :subaccounts :rows]))
      "Sub-Account"))

(defn- transfer-success-toast
  [state address {:keys [is-deposit amount amount-display token]}]
  (let [subaccount (subaccount-name state address)
        [from to] (if is-deposit
                    ["Master Account" subaccount]
                    [subaccount "Master Account"])]
    {:headline "Transfer submitted"
     :subline (str (or amount-display amount) " " (transfer-token-label token)
                   " from " from " to " to)}))

(def ^:private unresolved-spot-token-message
  "Spot asset details are unavailable. Refresh balances before transferring.")

(defn- spot-wire-token
  "Wire token id (`NAME:0x<hash>`) for a spot transfer request, or nil.

   Hyperliquid rejects both a bare symbol such as `HYPE` and the bare numeric
   token index that a `spotClearinghouseState` balance row carries, so an
   unresolvable token must fail here rather than be signed unqualified. A blank
   token means the caller never chose one, which only happens on the legacy
   unified USDC default, so it resolves to USDC."
  [state token]
  (if (text token)
    (spot-tokens/resolve-with (spot-tokens/resolver state)
                              {:coin token :token token})
    (spot-tokens/usdc-wire-token-id state)))

(defn- unified-send-asset-action
  [owner address is-deposit? wire-token amount]
  {:type "sendAsset"
   :destination (if is-deposit? address owner)
   :sourceDex "spot"
   :destinationDex "spot"
   :token wire-token
   :amount (str amount)
   :fromSubAccount (if is-deposit? "" address)})

(defn- send-transfer!
  [{:keys [store request transfer-sub-account! transfer-sub-account-spot! submit-send-asset!]
    :or {transfer-sub-account! trading-api/transfer-sub-account!
         transfer-sub-account-spot! trading-api/transfer-sub-account-spot!
         submit-send-asset! trading-api/submit-send-asset!}}
   owner address]
  (let [{:keys [usd token amount account-kind]} request
        is-deposit? (boolean (:is-deposit request))
        spot? (= :spot account-kind)
        unified? (account-context/subaccounts-owner-unified? @store)
        wire-token (when (or unified? spot?)
                     (spot-wire-token @store token))]
    (cond
      (and (or unified? spot?) (not wire-token))
      (js/Promise.resolve {:status "err" :error unresolved-spot-token-message})

      unified?
      (submit-send-asset! store owner
                          (unified-send-asset-action owner address is-deposit? wire-token amount))

      spot?
      (transfer-sub-account-spot! store owner address is-deposit? wire-token amount)

      :else
      (transfer-sub-account! store owner address is-deposit? usd))))

(defn transfer-subaccount!
  [{:keys [store request dispatch! show-toast! runtime-error-message]
    :as deps
    :or {dispatch! (fn [_store _ctx _effects] nil)
         show-toast! no-toast!
         runtime-error-message error-text}}]
  (let [owner (owner-address store)
        address (account-context/normalize-address (:sub-account-user request))
        answered! #(swap! store submission/transfer-answered request)
        read-balances-again! (fn []
                               (when-let [shown (account-context/effective-account-address @store)]
                                 (dispatch! store nil [[:effects/api-load-user-data shown]])))]
    (swap! store submission/note-transfer request)
    (settle!
     (send-transfer! deps owner address)
     runtime-error-message
     {:carried-out! (fn []
                      (answered!)
                      (show-toast! store :success (transfer-success-toast @store address request))
                      (read-balances-again!)
                      (read-list-again! deps))
      :not-carried-out! (fn [message]
                          (answered!)
                          (show-toast! store :error
                                       (if message
                                         (str "Transfer failed: " message)
                                         "Subaccount transfer failed."))
                          (swap! store submission/show-transfer-message
                                 (or message "Subaccount transfer failed.")))
      :outcome-unknown! (fn [message]
                          (answered!)
                          (read-balances-again!)
                          (report-unknown-outcome! deps "Transfer"
                                                   submission/show-transfer-message message))})))
