(ns hyperopen.funding.application.submit-effects
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.funding.application.deposit-effects :as deposit-effects]
            [hyperopen.funding.application.gas-topup-effects :as gas-topup-effects]
            [hyperopen.funding.application.hyperevm-transfer-effects :as hyperevm-transfer-effects]
            [hyperopen.funding.application.submit-dialog :as submit-dialog]
            [hyperopen.funding.domain.transfer-invariants :as transfer-invariants]))

(defn- blocked-message
  ([store]
   (account-context/mutations-blocked-message @store))
  ([store request-kind]
   (or (blocked-message store)
       (account-context/main-account-only-message @store request-kind))))

(defn- refuse!
  [{:keys [store show-toast! set-funding-submit-error!]} message]
  (set-funding-submit-error! store show-toast! message))

(defn- close-with!
  "Handles an \"ok\": closes the dialog and reads the account again."
  [message]
  (fn [{:keys [store show-toast! refresh!] :as deps} request-id _resp]
    (submit-dialog/close! deps request-id)
    (show-toast! store :success message)
    (refresh!)))

(defn- send-from-dialog!
  "Sends the open dialog's request with `send!`. `on-ok!` gets the deps, the id of the
  request and the answer. An error in `on-ok!` is not taken for an error of the
  request."
  [{:keys [store dispatch! refresh-after-funding-submit!] :as deps}
   {:keys [send! on-ok! failure-prefix refresh-address]}]
  (let [request-id (submit-dialog/claim! store)
        deps* (assoc deps :refresh! #(refresh-after-funding-submit! store
                                                                    dispatch!
                                                                    refresh-address))]
    (.then (js/Promise. (fn [resolve _reject] (resolve (send!))))
           (fn [resp]
             (if (= "ok" (:status resp))
               (on-ok! deps* request-id resp)
               (submit-dialog/show-refusal! deps* request-id failure-prefix resp))
             resp)
           (fn [err]
             (submit-dialog/show-error! deps* request-id failure-prefix err)))))

(defn api-submit-funding-send!
  [{:keys [store request submit-send-asset!] :as deps}]
  (let [address (get-in @store [:wallet :address])
        invariant-error (transfer-invariants/check-request @store request)]
    (cond
      (seq (blocked-message store :send))
      (refuse! deps (blocked-message store :send))

      (nil? address)
      (refuse! deps "Connect your wallet before sending tokens.")

      (seq invariant-error)
      (refuse! deps invariant-error)

      :else
      (send-from-dialog! deps
                         {:send! #(submit-send-asset! store address (:action request))
                          :on-ok! (close-with! "Send submitted.")
                          :failure-prefix "Send failed: "
                          :refresh-address address}))))

(defn- submit-transfer-request!
  [{:keys [store request submit-usd-class-transfer! submit-send-asset!] :as deps}]
  (let [address (get-in @store [:wallet :address])
        action (:action request)
        submit-transfer! (case (:type action)
                           "sendAsset" submit-send-asset!
                           "usdClassTransfer" submit-usd-class-transfer!
                           nil)
        invariant-error (transfer-invariants/check-request @store request)]
    (cond
      (seq (blocked-message store))
      (refuse! deps (blocked-message store))

      (nil? address)
      (refuse! deps "Connect your wallet before transferring funds.")

      (seq invariant-error)
      (refuse! deps invariant-error)

      (nil? submit-transfer!)
      (refuse! deps "This transfer type isn't supported.")

      :else
      (send-from-dialog! deps
                         {:send! #(submit-transfer! store address action)
                          :on-ok! (close-with! "Transfer submitted.")
                          :failure-prefix "Transfer failed: "
                          :refresh-address (or (account-context/effective-account-address @store)
                                               address)}))))

(defn api-submit-funding-transfer!
  "Submit a Transfer request, by what it moves:

   - the gas top-up (`:purpose :gas-topup`) keeps its own status and leaves
     the draft alone;
   - `hyperEvmToCore` sends HyperEVM transactions through the wallet;
   - a `sendAsset` routed `:core->evm` keeps the modal open on its run;
   - everything else (Perps <-> Spot, named-DEX sends) closes the modal on
     success, exactly as before HyperEVM."
  [{:keys [request] :as deps}]
  (if (= :gas-topup (:purpose request))
    (gas-topup-effects/submit-gas-topup! deps)
    (case (get-in request [:action :type])
      "hyperEvmToCore" (hyperevm-transfer-effects/submit-evm-to-core! deps)
      "sendAsset" (if (= :core->evm (:route request))
                    (hyperevm-transfer-effects/submit-core-to-evm! deps)
                    (submit-transfer-request! deps))
      (submit-transfer-request! deps))))

(defn- follow-hyperunit-withdrawal!
  "A withdrawal through HyperUnit was accepted. Its dialog stays open on the progress of
  it, without an amount, so that it is not ready to be sent a second time."
  [address]
  (fn [{:keys [store now-ms-fn show-toast! refresh! resolve-hyperunit-base-urls
               awaiting-withdraw-lifecycle start-hyperunit-withdraw-lifecycle-polling!]
        :as deps}
       request-id
       resp]
    (let [asset-key (some-> (:asset resp) str str/lower-case keyword)
          base-urls (resolve-hyperunit-base-urls store)
          now-ms (if (fn? now-ms-fn) (now-ms-fn) (js/Date.now))
          own-dialog? (submit-dialog/own-dialog? @store request-id)]
      (submit-dialog/settle! store request-id
                             {:submitting? false
                              :error nil
                              :amount-input ""
                              :withdraw-generated-address (:protocol-address resp)
                              :hyperunit-lifecycle (awaiting-withdraw-lifecycle asset-key now-ms)})
      (if own-dialog?
        (start-hyperunit-withdraw-lifecycle-polling!
         (merge (select-keys deps [:store
                                   :request-hyperunit-operations!
                                   :request-hyperunit-withdrawal-queue!
                                   :set-timeout-fn
                                   :now-ms-fn
                                   :runtime-error-message])
                {:wallet-address address
                 :asset-key asset-key
                 :protocol-address (:protocol-address resp)
                 :destination-address (:destination resp)
                 :base-url (first base-urls)
                 :base-urls base-urls
                 :on-terminal-lifecycle! (fn [_lifecycle] (refresh!))}))
        (refresh!))
      (show-toast! store :success "Withdrawal submitted."))))

(defn api-submit-funding-withdraw!
  [{:keys [store
           request
           submit-withdraw3!
           submit-send-asset!
           submit-hyperunit-send-asset-withdraw-request-fn] :as deps}]
  (let [address (get-in @store [:wallet :address])
        action (:action request)
        submit-withdraw! (case (:type action)
                           "withdraw3" submit-withdraw3!
                           "hyperunitSendAssetWithdraw"
                           (fn [store* owner-address action*]
                             (submit-hyperunit-send-asset-withdraw-request-fn
                              store*
                              owner-address
                              action*
                              submit-send-asset!))
                           (fn [_store _address _action]
                             (js/Promise.resolve {:status "err"
                                                  :error "Withdrawal action type is not supported."})))]
    (cond
      (seq (blocked-message store :withdraw))
      (refuse! deps (blocked-message store :withdraw))

      (nil? address)
      (refuse! deps "Connect your wallet before withdrawing.")

      :else
      (send-from-dialog! deps
                         {:send! #(submit-withdraw! store address action)
                          :on-ok! (fn [deps* request-id resp]
                                    ((if (true? (:keep-modal-open? resp))
                                       (follow-hyperunit-withdrawal! address)
                                       (close-with! "Withdrawal submitted."))
                                     deps* request-id resp))
                          :failure-prefix "Withdrawal failed: "
                          :refresh-address address}))))

(def api-submit-funding-deposit!
  deposit-effects/api-submit-funding-deposit!)
