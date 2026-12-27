(ns hyperopen.funding.test-support.arbitrum-wallet
  "A wallet on Arbitrum with the few contracts that a deposit touches.

  The wallet answers each transaction in the way of the next step of `:script`; the last
  step goes on for ever.

  :ok           sent and carried out
  :rejected     the user says no, nothing is sent
  :turned-down  the wallet does not even ask the user, nothing is sent
  :reverted     sent, undone on chain, nothing moves
  :slow         sent and carried out, but its receipt never comes
  :sent-anyway  carried out, although the wallet answers with an error
  :error        nothing is sent, the wallet answers with an error
  :no-hash      carried out, the wallet answers with nothing
  :held         the question stays open until `answer!` is called

  `:silent` names what never answers: methods of the wallet, or `:quotes`. `:swap-keeps`
  is how much of 1000 USDT the swap brings in USDC, and `:odd-answers` are what the wallet
  says first when it is asked for a balance."
  (:require [clojure.string :as str]
            [hyperopen.funding.effects.common :as common]
            [hyperopen.hyperevm.domain.abi :as abi]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.wallet.provider-registry :as provider-registry]))

(def ^:private usdt common/arbitrum-usdt-address)

(def ^:private arbitrum
  (get common/chain-config-by-id common/arbitrum-mainnet-chain-id))

(def ^:private usdc (:usdc-address arbitrum))

(def ^:private lifi "0x6666666666666666666666666666666666666666")
(def ^:private across "0x7777777777777777777777777777777777777777")

(def ^:private zero (js/BigInt 0))

(def ^:private untouched
  "10,000 USDT and 3,000 USDC in the wallet."
  {:usdt (common/parse-usdc-units "10000")
   :usdc (common/parse-usdc-units "3000")
   :allowance zero
   :swapped zero
   :deposited zero
   :deposited-usdh zero
   :swap-keeps 999
   :surprises []})

(defn tx-hash
  "The hash of the wallet's `n`th transaction, counted from 1."
  [n]
  (str "0x" (.padStart (.toString n 16) 64 "a")))

(defn- word
  [units]
  (.padStart (.toString units 16) 64 "0"))

(defn- last-word
  [data]
  (js/BigInt (str "0x" (subs data (- (count data) 64)))))

(defn- swapped-into
  [{:keys [swap-keeps]} units]
  (/ (* units (js/BigInt swap-keeps)) (js/BigInt 1000)))

(defn- to-the-bridge?
  [data]
  (and (str/starts-with? data (:transfer abi/selectors))
       (str/includes? data (subs (:bridge-address arbitrum) 2))))

(defn- carried-out
  "The balances after `tx`."
  [chain {:keys [to data] :as tx}]
  (let [units (last-word data)
        approval? (str/starts-with? data (:approve abi/selectors))]
    (cond
      (and approval? (= usdt to)) (assoc chain :allowance units)
      (and approval? (= usdc to)) chain
      (= lifi to) (-> chain
                      (update :usdt - units)
                      (update :usdc + (swapped-into chain units))
                      (update :swapped + units))
      (= across to) (update chain :deposited-usdh + units)
      (and (= usdc to) (to-the-bridge? data)) (-> chain
                                                  (update :usdc - units)
                                                  (update :deposited + units))
      :else (update chain :surprises conj tx))))

(defn- wallet-error
  [code message]
  (js/Promise.reject #js {:code code :message message}))

(defn- answer-in-the-way-of
  [state step hash tx]
  (let [carry-out! #(swap! state update :chain carried-out tx)
        receipt! #(swap! state assoc-in [:receipts hash] %)]
    (case step
      :ok (do (carry-out!) (receipt! "0x1") (js/Promise.resolve hash))
      :rejected (wallet-error 4001 "User rejected the request.")
      :turned-down (wallet-error 4100 "The requested account has not been authorized.")
      :reverted (do (receipt! "0x0") (js/Promise.resolve hash))
      :slow (do (carry-out!) (js/Promise.resolve hash))
      :sent-anyway (do (carry-out!) (wallet-error -32603 "Internal JSON-RPC error."))
      :error (wallet-error -32603 "Internal JSON-RPC error.")
      :no-hash (do (carry-out!) (js/Promise.resolve nil)))))

(defn- ask!
  [state script tx]
  (let [n (count (:asked (swap! state update :asked conj tx)))
        step (nth script (dec n) (peek script))]
    (if (= :held step)
      (js/Promise. (fn [resolve _]
                     (swap! state update :open conj
                            (fn [step*]
                              (resolve (answer-in-the-way-of state step* (tx-hash n) tx))))))
      (answer-in-the-way-of state step (tx-hash n) tx))))

(defn- one-fails?
  "Counts one of the `failures` under `k` down and tells whether there was one left."
  [state k]
  (let [left (get @state k 0)]
    (swap! state assoc k (max 0 (dec left)))
    (pos? left)))

(defn- receipt!
  [state hash]
  (if (one-fails? state :failing-polls)
    (wallet-error -32000 "header not found")
    (js/Promise.resolve (when-let [status (get-in @state [:receipts hash])]
                          #js {:status status :transactionHash hash}))))

(defn- odd-answer!
  "Takes the next of the `:odd-answers`, in a vector."
  [state]
  (let [[before _] (swap-vals! state update :odd-answers #(vec (rest %)))]
    (vec (take 1 (:odd-answers before)))))

(defn- read!
  "An `eth_call`. Once something was swapped, `:failing-reads` of the balance fail and
  after them `:old-reads` still show the balance from before."
  [state {:keys [to data]}]
  (let [{:keys [chain odd-answers]} @state
        swapped? (pos? (:swapped chain))]
    (cond
      (str/starts-with? data (:allowance abi/selectors))
      (js/Promise.resolve (str "0x" (word (:allowance chain))))

      (seq odd-answers)
      (js/Promise.resolve (first (odd-answer! state)))

      (and swapped? (one-fails? state :failing-reads))
      (wallet-error -32000 "header not found")

      (and swapped? (one-fails? state :old-reads))
      (js/Promise.resolve (str "0x" (word (:usdc untouched))))

      :else
      (js/Promise.resolve (str "0x" (word (get chain (if (= usdc to) :usdc :usdt))))))))

(defn- never
  []
  (js/Promise. (fn [_ _])))

(defn- provider
  [state script silent]
  #js {:request
       (fn [payload]
         (let [{:keys [method params]} (js->clj payload :keywordize-keys true)]
           (if (contains? silent method)
             (never)
             (case method
               "eth_chainId" (js/Promise.resolve common/arbitrum-mainnet-chain-id)
               "eth_sendTransaction" (ask! state script (first params))
               "eth_getTransactionReceipt" (receipt! state (first params))
               "eth_call" (read! state (first params))
               (do
                 (swap! state update-in [:chain :surprises] conj method)
                 (wallet-error -32601 "Method not found"))))))})

(defn- quote-for
  [url]
  (let [params (.-searchParams (js/URL. url))
        units #(js/BigInt (.get params %))]
    (cond
      (str/starts-with? url "https://li.quest/")
      {:action {:fromToken {:address usdt}}
       :estimate {:approvalAddress lifi :fromAmount (.get params "fromAmount")}
       :transactionRequest {:to lifi :data (str "0x11111111" (word (units "fromAmount")))}}

      (str/starts-with? url common/across-swap-approval-base-url)
      {:swapTx {:to across :data (str "0x22222222" (word (units "amount")))}
       :approvalTxns [{:to usdc :data (abi/encode-approve across (units "amount"))}]})))

(defn- fetch-quote
  [url _opts]
  (if-let [found (quote-for (str url))]
    (js/Promise.resolve #js {:ok true
                             :status 200
                             :json (fn [] (js/Promise.resolve (clj->js found)))})
    (never)))

(defn with-wallet
  "Runs `f` as `exchange/with-exchange` does, with this wallet connected. `f` also gets
  the `:wallet` for the functions below."
  [{:keys [script state silent] :as config} f]
  (exchange/with-exchange
    {:script [:ok] :state state}
    (fn [world]
      (let [wallet (atom (merge {:chain (merge untouched (select-keys config [:swap-keeps]))
                                 :asked [] :open [] :receipts {}}
                                (select-keys config [:failing-polls :failing-reads :old-reads
                                                     :odd-answers])))]
        (set! provider-registry/provider (constantly (provider wallet (vec script) (set silent))))
        (set! (.-fetch js/globalThis) (if (contains? (set silent) :quotes) never fetch-quote))
        (f (assoc world :wallet wallet))))))

(defn asked
  "How many transactions the wallet was asked for."
  [{:keys [wallet]}]
  (count (:asked @wallet)))

(defn moved
  "What was swapped and deposited so far, as amounts, and what the wallet did not
  understand."
  [{:keys [wallet]}]
  (let [{:keys [swapped deposited deposited-usdh surprises]} (:chain @wallet)
        text common/usdc-units->amount-text]
    (cond-> {}
      (seq surprises) (assoc :surprises surprises)
      (pos? swapped) (assoc :swapped (text swapped))
      (pos? deposited) (assoc :deposited (text deposited))
      (pos? deposited-usdh) (assoc :deposited-usdh (text (/ deposited-usdh (js/BigInt 100)))))))

(defn answer!
  "Answers the oldest question that is open in the wallet in the way of `step`."
  [{:keys [wallet]} step]
  (let [[oldest & more] (:open @wallet)]
    (swap! wallet assoc :open (vec more))
    (oldest step)))

(defn once-asked
  "Resolves once the wallet has been asked for `n` transactions."
  [world n]
  (js/Promise.
   (fn [resolve _]
     (letfn [(look []
               (if (<= n (asked world))
                 (resolve nil)
                 (js/setImmediate look)))]
       (look)))))
