(ns hyperopen.funding.application.deposit-submit
  "Deposits that the connected wallet sends on Arbitrum. Each resolves with a result of
  `hyperopen.funding.domain.deposit-outcome`."
  (:require [hyperopen.funding.domain.assets :as assets-domain]
            [hyperopen.funding.domain.deposit-outcome :as deposit-outcome]))

(defn- deposit-submit-error
  [provider from-address amount-units]
  (cond
    (nil? provider)
    "No wallet provider found. Connect your wallet first."

    (nil? from-address)
    "Connect your wallet before depositing."

    (nil? amount-units)
    "Enter a valid deposit amount."

    (<= amount-units (js/BigInt "0"))
    "Enter an amount greater than 0."

    :else nil))

(defn- error-response
  [message]
  (js/Promise.resolve {:status "err"
                       :error message}))

(defn- nothing-moved
  "Handles an error that came before the transaction that moves the money."
  [{:keys [wallet-error-message]}]
  (fn [err]
    (deposit-outcome/nothing-moved err (wallet-error-message err))))

(defn- failed-transaction
  "Handles an error of the `transaction` that moves the money."
  [{:keys [wallet-error-message]} transaction]
  (fn [err]
    (deposit-outcome/of-failed-transaction transaction err (wallet-error-message err))))

(defn- send-and-confirm!
  [{:keys [provider-request! wait-for-transaction-receipt!]} provider transaction]
  (-> (provider-request! provider "eth_sendTransaction" [transaction])
      (.then (fn [tx-hash]
               (.then (wait-for-transaction-receipt! provider tx-hash)
                      (constantly tx-hash))))))

(defn- confirmed
  [chain-config]
  (fn [tx-hash]
    {:status "ok"
     :txHash tx-hash
     :network (:network-label chain-config)}))

(defn submit-usdc-bridge2-deposit-tx!
  [{:keys [wallet-provider-fn
           normalize-address
           resolve-deposit-chain-config
           parse-usdc-units
           ensure-wallet-chain!
           encode-erc20-transfer-call-data] :as deps}
   store
   owner-address
   action]
  (let [provider (wallet-provider-fn)
        from-address (normalize-address owner-address)
        chain-config (resolve-deposit-chain-config store action)
        amount-units (parse-usdc-units (:amount action))
        usdc-address (:usdc-address chain-config)
        bridge-address (:bridge-address chain-config)]
    (if-let [message (deposit-submit-error provider from-address amount-units)]
      (error-response message)
      (-> (ensure-wallet-chain! provider chain-config)
          (.then (fn [_]
                   (.then (send-and-confirm!
                           deps
                           provider
                           {:from from-address
                            :to usdc-address
                            :data (encode-erc20-transfer-call-data bridge-address amount-units)})
                          (confirmed chain-config)
                          (failed-transaction deps :deposit))))
          (.catch (nothing-moved deps))))))

(defn- fetch-lifi-swap-config!
  [{:keys [fetch-lifi-quote! lifi-quote->swap-config]} from-address amount-units usdc-address]
  (.then (fetch-lifi-quote! from-address amount-units usdc-address)
         (fn [quote]
           (or (lifi-quote->swap-config quote)
               (js/Promise.reject
                (js/Error. "LiFi quote response missing required transaction fields."))))))

(defn- approve-lifi-swap-token-if-needed!
  [{:keys [read-erc20-allowance-units! encode-erc20-approve-call-data] :as deps}
   provider
   from-address
   {:keys [swap-token-address approval-address from-amount-units]}]
  (.then (read-erc20-allowance-units! provider swap-token-address from-address approval-address)
         (fn [allowance-units]
           (when (< allowance-units from-amount-units)
             (send-and-confirm! deps
                                provider
                                {:from from-address
                                 :to swap-token-address
                                 :data (encode-erc20-approve-call-data approval-address
                                                                       from-amount-units)
                                 :value "0x0"})))))

(def ^:private received-reads
  "How often the balance is read after a swap until it shows more USDC."
  6)

(def ^:private received-read-gap-ms 1200)

(defn- read-received-units!
  "Resolves with the USDC units that came on top of `before-balance`, or with nil when the
  wallet does not show any."
  [{:keys [set-timeout-fn] :as deps} read-balance! before-balance reads-left]
  (-> (read-balance!)
      (.catch (constantly nil))
      (.then (fn [balance]
               (cond
                 (and (some? balance) (> balance before-balance))
                 (- balance before-balance)

                 (> reads-left 1)
                 (js/Promise.
                  (fn [resolve _reject]
                    (set-timeout-fn #(resolve (read-received-units! deps
                                                                    read-balance!
                                                                    before-balance
                                                                    (dec reads-left)))
                                    received-read-gap-ms)))

                 :else nil)))))

(defn- deposit-received-usdc!
  [{:keys [submit-usdc-bridge2-deposit!
           usdc-units->amount-text
           parse-usdc-units
           bridge-chain-id]}
   store
   owner-address
   received-units]
  (let [amount (some-> received-units usdc-units->amount-text)
        minimum assets-domain/deposit-min-usdc]
    (cond
      (nil? amount)
      deposit-outcome/usdc-not-visible

      (< received-units (parse-usdc-units (str minimum)))
      (deposit-outcome/too-little-usdc amount minimum)

      :else
      (.then (submit-usdc-bridge2-deposit! store
                                           owner-address
                                           (cond-> {:amount amount}
                                             (some? bridge-chain-id)
                                             (assoc :chainId bridge-chain-id)))
             (fn [result]
               (deposit-outcome/after-swap amount result))))))

(defn- swap-and-deposit!
  "Swaps, then deposits what the swap brought. Rejects only while nothing was moved."
  [{:keys [read-erc20-balance-units!] :as deps}
   store
   owner-address
   provider
   from-address
   usdc-address
   {:keys [swap-to-address swap-data swap-value]}]
  (let [read-balance! #(read-erc20-balance-units! provider usdc-address from-address)]
    (.then (read-balance!)
           (fn [before-balance]
             (.then (send-and-confirm! deps
                                       provider
                                       (cond-> {:from from-address
                                                :to swap-to-address
                                                :data swap-data}
                                         (seq swap-value) (assoc :value swap-value)))
                    (fn [_]
                      (-> (read-received-units! deps read-balance! before-balance received-reads)
                          (.then #(deposit-received-usdc! deps store owner-address %))
                          (.catch (constantly deposit-outcome/usdc-not-visible))))
                    (failed-transaction deps :swap))))))

(defn submit-usdt-lifi-bridge2-deposit-tx!
  [{:keys [wallet-provider-fn
           normalize-address
           parse-usdc-units
           chain-config
           ensure-wallet-chain!] :as deps}
   store
   owner-address
   action]
  (let [provider (wallet-provider-fn)
        from-address (normalize-address owner-address)
        amount-units (parse-usdc-units (:amount action))
        usdc-address (:usdc-address chain-config)]
    (if-let [message (deposit-submit-error provider from-address amount-units)]
      (error-response message)
      (-> (ensure-wallet-chain! provider chain-config)
          (.then (fn [_]
                   (fetch-lifi-swap-config! deps from-address amount-units usdc-address)))
          (.then (fn [swap-config]
                   (.then (approve-lifi-swap-token-if-needed! deps provider from-address swap-config)
                          (constantly swap-config))))
          (.then (fn [swap-config]
                   (swap-and-deposit! deps store owner-address provider from-address usdc-address
                                      swap-config)))
          (.catch (nothing-moved deps))))))

(defn- send-across-approval-transactions!
  [send-and-confirm-evm-transaction!
   provider
   from-address
   approval-txs]
  (reduce (fn [promise approval-tx]
            (.then promise
                   (fn [_]
                     (send-and-confirm-evm-transaction! provider
                                                        from-address
                                                        approval-tx))))
          (js/Promise.resolve nil)
          approval-txs))

(defn submit-usdh-across-deposit-tx!
  [{:keys [wallet-provider-fn
           normalize-address
           parse-usdh-units
           usdh-route-max-units
           chain-config
           ensure-wallet-chain!
           fetch-across-approval!
           across-approval->swap-config
           send-and-confirm-evm-transaction!] :as deps}
   _store
   owner-address
   action]
  (let [provider (wallet-provider-fn)
        from-address (normalize-address owner-address)
        amount-units (parse-usdh-units (:amount action))
        usdc-address (:usdc-address chain-config)
        message (or (deposit-submit-error provider from-address amount-units)
                    (when (> amount-units usdh-route-max-units)
                      "Maximum deposit is 1000000 USDH."))]
    (if message
      (error-response message)
      (-> (ensure-wallet-chain! provider chain-config)
          (.then (fn [_]
                   (fetch-across-approval! from-address amount-units usdc-address)))
          (.then (fn [approval]
                   (let [{:keys [swap-tx approval-txs]} (across-approval->swap-config approval)]
                     (if (nil? swap-tx)
                       (js/Promise.reject
                        (js/Error. "Across approval response missing swap transaction fields."))
                       (.then (send-across-approval-transactions! send-and-confirm-evm-transaction!
                                                                  provider
                                                                  from-address
                                                                  approval-txs)
                              (constantly swap-tx))))))
          (.then (fn [swap-tx]
                   (.then (send-and-confirm-evm-transaction! provider from-address swap-tx)
                          (confirmed chain-config)
                          (failed-transaction deps :deposit))))
          (.catch (nothing-moved deps))))))
