(ns hyperopen.api.trading.agent-actions
  (:require [clojure.string :as str]
            [hyperopen.api.trading.http :as http]
            [hyperopen.api.trading.nonce-coordinator :as nonce-coordinator]
            [hyperopen.api.trading.signed-post :as signed-post]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.state :as runtime-state]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.wallet.agent-lockbox :as agent-lockbox]
            [hyperopen.wallet.agent-runtime.state-projection :as agent-state]
            [hyperopen.wallet.agent-session :as agent-session]))

(defn safe-private-key->agent-address
  ([private-key]
   (when-let [crypto (trading-crypto-modules/resolved-trading-crypto)]
     (safe-private-key->agent-address crypto private-key)))
  ([crypto private-key]
    (try
      (some-> private-key
              ((:private-key->agent-address crypto))
              http/normalize-address)
      (catch :default _
        nil))))

(defn- missing-api-wallet-session-disposition!
  [owner-address session]
  (let [agent-address* (http/normalize-address (:agent-address session))]
    (if-not (seq agent-address*)
      (js/Promise.resolve :invalidate)
      (-> (http/fetch-user-role! agent-address*)
          (.then (fn [role-response]
                   (if (http/user-role-agent-for-owner? owner-address role-response)
                     :verified-agent
                     :invalidate)))
          (.catch (fn [_]
                    (js/Promise.resolve :inconclusive)))))))

(defn should-invalidate-missing-api-wallet-session!
  [owner-address session]
  (-> (missing-api-wallet-session-disposition! owner-address session)
      (.then #(= :invalidate %))))

(defn- reconcile-session-agent-address!
  [store owner-address storage-mode local-protection-mode session crypto]
  (let [stored-address* (http/normalize-address (:agent-address session))
        derived-address* (safe-private-key->agent-address crypto (:private-key session))
        needs-update? (and (seq derived-address*)
                           (not= stored-address* derived-address*))
        local-protection-mode* (agent-session/normalize-local-protection-mode
                                local-protection-mode)
        session* (cond-> (assoc session
                                :storage-mode storage-mode
                                :local-protection-mode local-protection-mode*)
                   (seq derived-address*) (assoc :agent-address derived-address*))]
    (when (and needs-update?
               (seq owner-address))
      (when-not (and (= :local storage-mode)
                     (= :passkey local-protection-mode*))
        (agent-session/persist-agent-session-by-mode! owner-address storage-mode session*))
      (swap! store update-in [:wallet :agent] merge {:agent-address derived-address*}))
    session*))

(defn- current-local-protection-mode
  [agent-state]
  (agent-session/normalize-local-protection-mode
   (:local-protection-mode agent-state)))

(defn- resolve-agent-session
  ([store owner-address]
   (resolve-agent-session store owner-address nil))
  ([store owner-address crypto]
   (let [agent-state (get-in @store [:wallet :agent] {})
         storage-mode (agent-session/normalize-storage-mode (:storage-mode agent-state))
         local-protection-mode (current-local-protection-mode agent-state)]
     (cond
       (and (= :local storage-mode)
            (= :passkey local-protection-mode))
       (when-let [metadata (agent-session/load-passkey-session-metadata owner-address)]
         (when-let [session (agent-lockbox/load-unlocked-session owner-address)]
           (merge metadata
                  session
                  {:storage-mode storage-mode
                   :local-protection-mode local-protection-mode})))

       :else
       (let [session (agent-session/load-agent-session-by-mode owner-address storage-mode)]
         (when (map? session)
           (let [session* (if crypto
                            (reconcile-session-agent-address! store
                                                              owner-address
                                                              storage-mode
                                                              local-protection-mode
                                                              session
                                                              crypto)
                            session)]
             (agent-lockbox/cache-unlocked-session! owner-address session*)
             (assoc session*
                    :storage-mode storage-mode
                     :local-protection-mode local-protection-mode))))))))

(defn- session-of-connected-wallet?
  [state owner-address session]
  (let [{:keys [address connected? agent]} (:wallet state)
        wallet-address (http/normalize-address address)
        current-agent (http/normalize-address (:agent-address agent))]
    (and (not (false? connected?))
         (or (nil? wallet-address)
             (= wallet-address (http/normalize-address owner-address)))
         (or (nil? current-agent)
             (= current-agent (http/normalize-address (:agent-address session)))))))

(defn- session-still-in-use?
  "False once the wallet was switched, trading was locked, or the agent key was removed
  or replaced while a request was under way. Its answer must not undo any of that."
  [state owner-address session]
  (and (session-of-connected-wallet? state owner-address session)
       (contains? #{nil :ready :error} (get-in state [:wallet :agent :status]))))

(defn- write-agent-nonce-cursor!
  [store owner-address session nonce]
  (let [storage-mode (:storage-mode session)
        local-protection-mode (agent-session/normalize-local-protection-mode
                               (:local-protection-mode session))
        updated-session (assoc session :nonce-cursor nonce)]
    (if (and (= :local storage-mode)
             (= :passkey local-protection-mode))
      (when-let [metadata (agent-session/load-passkey-session-metadata owner-address)]
        (agent-session/persist-passkey-session-metadata!
         owner-address
         (assoc metadata
                :agent-address (:agent-address session)
                :last-approved-at (:last-approved-at session)
                :nonce-cursor nonce
                :saved-at-ms (platform/now-ms))))
      (agent-session/persist-agent-session-by-mode! owner-address storage-mode updated-session))
    (agent-lockbox/cache-unlocked-session! owner-address updated-session)
    (swap! store update-in [:wallet :agent] merge {:status :ready
                                                   :agent-address (:agent-address session)
                                                   :storage-mode storage-mode
                                                   :local-protection-mode local-protection-mode
                                                   :nonce-cursor nonce})))

(defn- persist-agent-nonce-cursor!
  [store owner-address session nonce]
  (when (session-still-in-use? @store owner-address session)
    (write-agent-nonce-cursor! store owner-address session nonce)))

(defn- invalidate-agent-session!
  [store owner-address session message]
  (let [storage-mode (:storage-mode session)
        local-protection-mode (agent-session/normalize-local-protection-mode
                               (:local-protection-mode session))
        passkey-supported? (true? (get-in @store [:wallet :agent :passkey-supported?]))]
    (agent-session/clear-persisted-agent-session! owner-address storage-mode local-protection-mode)
    (when (and (= :local storage-mode)
               (= :passkey local-protection-mode))
      (agent-lockbox/delete-locked-session! owner-address))
    (agent-lockbox/clear-unlocked-session! owner-address)
    (when (session-of-connected-wallet? @store owner-address session)
      (swap! store update-in [:wallet :agent]
             #(agent-state/in-place-of
               (assoc (agent-session/default-agent-state :storage-mode storage-mode
                                                         :local-protection-mode local-protection-mode
                                                         :passkey-supported? passkey-supported?)
                      :status :error
                      :error message)
               %)))))

(defn- normalize-agent-action-options
  [options]
  (let [{:keys [vault-address expires-after is-mainnet max-nonce-retries harmless-to-repeat?]} (or options {})]
  {:vault-address (some-> vault-address str str/lower-case)
   :expires-after (if (contains? (or options {}) :expires-after)
                    expires-after
                    (+ (platform/now-ms)
                       runtime-state/agent-expires-after-ms))
   :is-mainnet (if (nil? is-mainnet) true is-mainnet)
   :max-nonce-retries (if (nil? max-nonce-retries) 1 max-nonce-retries)
   :harmless-to-repeat? (true? harmless-to-repeat?)}))

(defn- agent-session-available?
  [session]
  (and (map? session)
       (seq (:private-key session))))

(defn- replaced-since?
  "True once another trading key is stored in place of the one in `session`. A late
  refusal of the old key says nothing about the new one."
  [owner-address {:keys [agent-address storage-mode local-protection-mode]}]
  (let [stored (agent-session/load-persisted-agent-session-snapshot
                owner-address storage-mode local-protection-mode)]
    (and (some? (:agent-address stored))
         (not= (http/normalize-address (:agent-address stored))
               (http/normalize-address agent-address)))))

(defn- resolve-missing-api-wallet-response!
  [store owner-address session resp disposition]
  (if (and (= :invalidate disposition)
           (not (replaced-since? owner-address session)))
    (let [message http/missing-api-wallet-error-message]
      (invalidate-agent-session! store owner-address session message)
      {:status "err" :error message})
    {:status "err" :error (http/response-error-text resp)}))

(defn- handle-agent-action-response!
  "Resolves to the answer `resp`. It stands, whatever happens while its nonce is noted."
  [store owner-address session nonce resp]
  (if (http/missing-api-wallet-response? resp)
    (-> (missing-api-wallet-session-disposition! owner-address session)
        (.then #(resolve-missing-api-wallet-response! store owner-address session resp %)))
    (do
      (try
        (persist-agent-nonce-cursor! store owner-address session nonce)
        (catch :default err
          (telemetry/log! "Error noting the nonce of an answered request:" err)))
      resp)))

(defn- sign-agent-action!
  [crypto session action nonce {:keys [vault-address expires-after is-mainnet]}]
  ((:sign-l1-action-with-private-key! crypto)
   (:private-key session)
   action
   nonce
   {:vault-address vault-address
    :expires-after expires-after
    :is-mainnet is-mainnet}))

(defonce ^:private newest-settings* (atom {}))

(defn- setting-key
  "What an action sets, or nil for one that sets nothing. Of two requests that set the
  same thing only the newer one may be repeated."
  [owner-address action {:keys [vault-address]}]
  (when (contains? #{"scheduleCancel" "subAccountModify" "updateLeverage"} (:type action))
    [(http/normalize-address owner-address) vault-address (:type action)
     (select-keys action [:asset :subAccountUser])]))

(defn- newest-setting-check!
  [owner-address action options]
  (if-let [key (setting-key owner-address action options)]
    (let [token (js-obj)]
      (swap! newest-settings* assoc key token)
      #(identical? token (get @newest-settings* key)))
    (constantly true)))

(defn- post-signed-agent-action!
  [action nonce sig {:keys [vault-address expires-after harmless-to-repeat? still-wanted?]}]
  (let [{:keys [r s v]} (js->clj sig :keywordize-keys true)]
    (signed-post/post-until-answered!
     (fn [signal]
       (http/post-signed-action! action nonce {:r r :s s :v v}
                                 {:vault-address vault-address
                                  :expires-after expires-after
                                  :signal signal}))
     {:valid-until-ms expires-after
      :harmless-to-repeat? harmless-to-repeat?
      :still-wanted? still-wanted?})))

(defn- missing-agent-session-rejection
  [store session]
  (when-not (agent-session-available? session)
    (let [agent-state (get-in @store [:wallet :agent] {})
          storage-mode (agent-session/normalize-storage-mode (:storage-mode agent-state))
          local-protection-mode (current-local-protection-mode agent-state)
          message (if (and (= :local storage-mode)
                           (= :passkey local-protection-mode))
                    "Trading is locked. Unlock Trading first."
                    "Agent session unavailable. Enable trading first.")]
      (js/Promise.reject (js/Error. message)))))

(defn signer-address
  "The address whose nonce sequence an agent-signed action uses: the agent key's
  address, derived from the private key when possible so every tab agrees.
  Every subaccount or vault signed by the same agent shares it. Never the owner
  address, whose wallet signs a different sequence; nil when unknown."
  [crypto session]
  (or (when crypto (safe-private-key->agent-address crypto (:private-key session)))
      (http/normalize-address (:agent-address session))))

(defn session-nonce-floor
  "The highest nonce this tab already knows for the session, as a reservation floor."
  [store session]
  (let [a (:nonce-cursor session)
        b (get-in @store [:wallet :agent :nonce-cursor])]
    (cond (and (number? a) (number? b)) (max a b)
          (number? a) a
          (number? b) b
          :else nil)))

(defn- network-mismatch-rejection
  "HyperOpen's exchange transport is mainnet-only (HO-SPEC-014 section 3.2):
  a testnet signature must never be sent to the mainnet endpoint."
  [options]
  (when (false? (:is-mainnet options))
    (js/Promise.reject
     (js/Error. "Refusing to send a testnet-signed action to the mainnet exchange."))))

(defn resolve-signing-context!
  "Promise of {:crypto :session} for a ready agent session, or a rejection with
  the same messages `sign-and-post-agent-action!` uses."
  [store owner-address]
  (-> (trading-crypto-modules/load-trading-crypto-module!)
      (.then (fn [crypto]
               (let [session (resolve-agent-session store owner-address crypto)]
                 (or (missing-agent-session-rejection store session)
                     {:crypto crypto :session session}))))))

(defn sign-action!
  [crypto session action nonce options]
  (sign-agent-action! crypto session action nonce options))

(defn post-signed!
  "POST a signed action and resolve to the raw fetch Response (unparsed)."
  [action nonce sig {:keys [vault-address expires-after]}]
  (let [{:keys [r s v]} (js->clj sig :keywordize-keys true)]
    (http/post-signed-action! action nonce {:r r :s s :v v}
                              {:vault-address vault-address :expires-after expires-after})))

(defn record-nonce-cursor!
  "Persist `nonce` as the session cursor (as every agent action already does)."
  [store owner-address session nonce]
  (persist-agent-nonce-cursor! store owner-address session nonce))

(defn- reserve-and-sign!
  [{:keys [crypto session]} action floor options]
  (-> (nonce-coordinator/reserve-nonce!
       {:network (nonce-coordinator/network-for-options options)
        :signer (signer-address crypto session)
        :floor floor})
      (.then (fn [{:keys [nonce]}]
               (.then (sign-agent-action! crypto session action nonce options)
                      (fn [sig] {:nonce nonce :sig sig}))))))

(defn sign-and-post-agent-action!
  ([store owner-address action]
   (sign-and-post-agent-action! store owner-address action {}))
  ([store owner-address action raw-options]
   (let [options (normalize-agent-action-options raw-options)
         {:keys [still-wanted?] :as options}
         (assoc options :still-wanted? (newest-setting-check! owner-address action options))]
     (letfn [(post! [{:keys [session] :as context} retries-left {:keys [nonce sig]}]
               (.then (post-signed-agent-action! action nonce sig options)
                      (fn [answer]
                        (if (and (pos? retries-left)
                                 (signed-post/may-sign-again? answer)
                                 (still-wanted?))
                          (.then (reserve-and-sign! context action nonce options)
                                 #(post! context (dec retries-left) %))
                          (handle-agent-action-response!
                           store owner-address session nonce (:body answer))))))]
       (-> (or (network-mismatch-rejection options)
               (resolve-signing-context! store owner-address))
           signed-post/while-preparing
           (.then (fn [{:keys [session] :as context}]
                    (-> (reserve-and-sign! context action
                                           (session-nonce-floor store session) options)
                        signed-post/while-preparing
                        (.then #(post! context (:max-nonce-retries options) %))))))))))

(defn submit-order!
  ([store address action]
   (submit-order! store address action {}))
  ([store address action options]
   (sign-and-post-agent-action! store address action options)))

(defn cancel-order!
  ([store address action]
   (cancel-order! store address action {}))
  ([store address action options]
   (sign-and-post-agent-action! store address action
                                (assoc (or options {}) :harmless-to-repeat? true))))

(defn submit-vault-transfer!
  ([store address action]
   (submit-vault-transfer! store address action {}))
  ([store address action options]
   (sign-and-post-agent-action! store address action options)))

(defn submit-borrow-lend!
  "Signs and posts a Hyperliquid `borrowLend` L1 action (deposit/withdraw/borrow/
   repay) using the active agent session. `action` is the fully-built action map
   (e.g. `{:type \"borrowLend\" :operation \"repay\" :token N :amount nil}`); pass
   `:vault-address` in `options` to target a subaccount."
  ([store address action]
   (submit-borrow-lend! store address action {}))
  ([store address action options]
   (sign-and-post-agent-action! store address action options)))

(defn submit-outcome-merge!
  "Signs and posts a Hyperliquid `userOutcome` L1 action (`mergeOutcome`) using
   the active agent session. `action` is the fully-built action map from
   `outcomes.application.merge-actions/merge-outcome-action`; pass
   `:vault-address` in `options` to target a subaccount."
  ([store address action]
   (submit-outcome-merge! store address action {}))
  ([store address action options]
   (sign-and-post-agent-action! store address action options)))

(defn- management-action-options
  [options]
  (assoc (or options {}) :vault-address nil))

(defn create-sub-account!
  ([store address name]
   (create-sub-account! store address name {}))
  ([store address name options]
   (sign-and-post-agent-action! store
                                address
                                {:type "createSubAccount"
                                 :name name}
                                (management-action-options options))))

(defn set-referrer!
  ([store address code]
   (set-referrer! store address code {}))
  ([store address code options]
   (sign-and-post-agent-action! store
                                address
                                {:type "setReferrer"
                                 :code code}
                                (management-action-options options))))

(defn register-referrer!
  ([store address code]
   (register-referrer! store address code {}))
  ([store address code options]
   (sign-and-post-agent-action! store
                                address
                                {:type "registerReferrer"
                                 :code code}
                                (management-action-options options))))

(defn claim-rewards!
  ([store address]
   (claim-rewards! store address {}))
  ([store address options]
   (sign-and-post-agent-action! store
                                address
                                {:type "claimRewards"}
                                (management-action-options options))))

(defn modify-sub-account!
  ([store address sub-account-user name]
   (modify-sub-account! store address sub-account-user name {}))
  ([store address sub-account-user name options]
   (sign-and-post-agent-action! store
                                address
                                {:type "subAccountModify"
                                 :subAccountUser (http/normalize-address sub-account-user)
                                 :name name}
                                (management-action-options options))))

(defn transfer-sub-account!
  ([store address sub-account-user is-deposit? usd]
   (transfer-sub-account! store address sub-account-user is-deposit? usd {}))
  ([store address sub-account-user is-deposit? usd options]
   (sign-and-post-agent-action! store
                                address
                                {:type "subAccountTransfer"
                                 :subAccountUser (http/normalize-address sub-account-user)
                                 :isDeposit (boolean is-deposit?)
                                 :usd usd}
                                (management-action-options options))))

(defn transfer-sub-account-spot!
  ([store address sub-account-user is-deposit? token amount]
   (transfer-sub-account-spot! store address sub-account-user is-deposit? token amount {}))
  ([store address sub-account-user is-deposit? token amount options]
   (sign-and-post-agent-action! store
                                address
                                {:type "subAccountSpotTransfer"
                                 :subAccountUser (http/normalize-address sub-account-user)
                                 :isDeposit (boolean is-deposit?)
                                 :token (str token)
                                 :amount (str amount)}
                                (management-action-options options))))

(defn schedule-cancel!
  ([store address cancel-at-ms]
   (schedule-cancel! store address cancel-at-ms {}))
  ([store address cancel-at-ms options]
   (sign-and-post-agent-action! store
                                address
                                (cond-> {:type "scheduleCancel"}
                                  (some? cancel-at-ms) (assoc :time cancel-at-ms))
                                (assoc (or options {}) :harmless-to-repeat? true))))
