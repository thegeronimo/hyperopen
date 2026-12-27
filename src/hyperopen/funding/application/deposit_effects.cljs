(ns hyperopen.funding.application.deposit-effects
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.funding.application.deposit-note :as deposit-note]
            [hyperopen.funding.application.submit-dialog :as submit-dialog]
            [hyperopen.platform :as platform]))

(def ^:private failure-prefix
  "Deposit failed: ")

(def ^:private address-request
  "The one kind of deposit request that moves no money."
  "hyperunitGenerateDepositAddress")

(defn- submitter
  [deps action-type]
  (case action-type
    "bridge2Deposit" (:submit-usdc-bridge2-deposit! deps)
    "lifiUsdtToUsdcBridge2Deposit" (:submit-usdt-lifi-deposit! deps)
    "acrossUsdcToUsdhDeposit" (:submit-usdh-across-deposit! deps)
    "hyperunitGenerateDepositAddress" (:submit-hyperunit-address-request! deps)
    (fn [_store _address _action]
      (js/Promise.resolve {:status "err"
                           :error "Deposit action type is not supported."}))))

(defn- show-address!
  "Shows a new deposit address and follows what arrives there."
  [{:keys [store
           address
           refresh!
           now-ms-fn
           show-toast!
           resolve-hyperunit-base-urls
           awaiting-deposit-lifecycle
           start-hyperunit-deposit-lifecycle-polling!] :as deps}
   request-id
   {:keys [asset deposit-address deposit-signatures reused-address?]}]
  (when (submit-dialog/own-dialog? @store request-id)
    (let [asset-key (some-> asset str str/lower-case keyword)
          base-urls (resolve-hyperunit-base-urls store)
          now-ms ((or now-ms-fn platform/now-ms))]
      (submit-dialog/settle! store request-id
                             {:submitting? false
                              :error nil
                              :deposit-generated-address deposit-address
                              :deposit-generated-signatures deposit-signatures
                              :deposit-generated-asset-key asset-key
                              :hyperunit-lifecycle (awaiting-deposit-lifecycle asset-key now-ms)})
      (start-hyperunit-deposit-lifecycle-polling!
       (merge (select-keys deps [:store
                                 :request-hyperunit-operations!
                                 :set-timeout-fn
                                 :now-ms-fn])
              {:wallet-address address
               :asset-key asset-key
               :protocol-address deposit-address
               :base-url (first base-urls)
               :base-urls base-urls
               :on-terminal-lifecycle! (fn [_lifecycle] (refresh!))}))
      (show-toast! store :success (if (true? reused-address?)
                                    "Using existing deposit address."
                                    "Deposit address generated.")))))

(defn- show-result!
  "Ends a deposit in its own dialog. The form stays filled in only while the same deposit
  can be sent again; after a swap it is a deposit of the USDC that the swap brought."
  [{:keys [store show-toast! runtime-error-message refresh!] :as deps}
   request-id
   {:keys [status error amount network] :as resp}]
  (case status
    "ok"
    (if (true? (:keep-modal-open? resp))
      (show-address! deps request-id resp)
      (do
        (submit-dialog/close! deps request-id)
        (show-toast! store :success (str "Deposit submitted on " (or network "Arbitrum") "."))
        (refresh!)))

    "unknown"
    (do
      (submit-dialog/show-failure! deps request-id error {:amount-input ""})
      (refresh!))

    "swapped"
    (do
      (submit-dialog/show-failure! deps request-id error {:deposit-selected-asset-key :usdc
                                                          :amount-input (or amount "")})
      (refresh!))

    (let [text (str/trim (str (or error (runtime-error-message resp))))]
      (submit-dialog/show-failure! deps
                                   request-id
                                   (str failure-prefix
                                        (if (seq text) text "Unknown runtime error"))))))

(defn- refuse!
  [{:keys [store show-toast! set-funding-submit-error!]} message]
  (set-funding-submit-error! store show-toast! message))

(defn- noted!
  "Runs `send!`, which returns a promise, with the deposit noted until that settles."
  [store token send!]
  (swap! store deposit-note/begin token (platform/now-ms))
  (.finally (send!) #(swap! store deposit-note/finish token)))

(defn api-submit-funding-deposit!
  [{:keys [store request dispatch! refresh-after-funding-submit!] :as deps}]
  (let [state @store
        address (get-in state [:wallet :address])
        action (:action request)
        moves-money? (not= address-request (:type action))
        blocked-message (account-context/mutations-blocked-message state)]
    (cond
      (seq blocked-message)
      (refuse! deps blocked-message)

      (nil? address)
      (refuse! deps "Connect your wallet before depositing.")

      (and moves-money? (deposit-note/under-way? state))
      (do
        (swap! store assoc-in [:funding-ui :modal :amount-input] "")
        (refuse! deps deposit-note/under-way-message))

      :else
      (let [request-id (submit-dialog/claim! store)
            submit! (submitter deps (:type action))
            send! #(js/Promise. (fn [resolve _reject]
                                  (resolve (submit! store address action))))
            deps* (assoc deps
                         :address address
                         :refresh! #(refresh-after-funding-submit! store dispatch! address))]
        (.then (if moves-money?
                 (noted! store [:funding-deposit request-id] send!)
                 (send!))
               (fn [resp]
                 (show-result! deps* request-id resp)
                 resp)
               (fn [err]
                 (submit-dialog/show-error! deps* request-id failure-prefix err)))))))
