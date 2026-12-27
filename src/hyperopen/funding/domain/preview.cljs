(ns hyperopen.funding.domain.preview
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.funding.domain.amounts :as amounts]
            [hyperopen.funding.domain.assets :as assets-domain]
            [hyperopen.funding.domain.availability :as availability]
            [hyperopen.funding.domain.spot-tokens :as spot-tokens]))

(defn normalize-mode
  [value]
  (let [mode (cond
               (keyword? value) value
               (string? value) (some-> value str/trim str/lower-case keyword)
               :else nil)]
    (cond
      (= :send mode) :send
      (= :deposit mode) :deposit
      (= :transfer mode) :transfer
      (= :withdraw mode) :withdraw
      (= :legacy mode) :legacy
      :else nil)))

(defn normalize-deposit-step
  [value]
  (let [step (cond
               (keyword? value) value
               (string? value) (some-> value str/trim str/lower-case keyword)
               :else nil)]
    (if (= step :amount-entry)
      :amount-entry
      :asset-select)))

(defn normalize-withdraw-step
  [value]
  (let [step (cond
               (keyword? value) value
               (string? value) (some-> value str/trim str/lower-case keyword)
               :else nil)]
    (if (= step :amount-entry)
      :amount-entry
      :asset-select)))

(defn- usdc-transfer-token
  [state]
  (spot-tokens/usdc-wire-token-id state))

(defn- named-dex-transfer-request
  "Builds the `sendAsset` for a named-DEX (or default-perp, when `dex` is \"\")
  transfer. The source/destination identity comes from the modal: when a selected,
  owner-controlled subaccount holds the balance, `:transfer-from-subaccount` and
  `:transfer-destination-address` carry that subaccount so the action sources from
  it and lands in its own spot; otherwise they default to the connected wallet and
  an empty `fromSubAccount`. The owner wallet still signs (see submit-effects)."
  [state modal dex to-perp? amount-text]
  (let [destination (or (amounts/normalize-evm-address (:transfer-destination-address modal))
                        (amounts/normalize-evm-address (get-in state [:wallet :address])))
        from-subaccount (or (amounts/normalize-evm-address (:transfer-from-subaccount modal))
                            "")]
    (when destination
      {:action {:type "sendAsset"
                :destination destination
                :sourceDex (if to-perp? "spot" dex)
                :destinationDex (if to-perp? dex "spot")
                :token (usdc-transfer-token state)
                :amount amount-text
                :fromSubAccount from-subaccount}})))

(defn- below-smallest-amount-message
  [decimals symbol]
  (str "Enter at least " (amounts/smallest-amount-text decimals) " " symbol "."))

(defn- wire-amount
  "The typed amount as wire text floored to `decimals`, with its value."
  [amount-input decimals]
  (let [text (amounts/wire-amount-text amount-input decimals)]
    {:text text
     :value (amounts/parse-input-amount text)}))

(defn transfer-preview
  [state modal]
  (let [amount (amounts/parse-input-amount (:amount-input modal))
        wire (wire-amount (:amount-input modal) amounts/default-wire-decimals)
        to-perp? (true? (:to-perp? modal))
        dex (availability/transfer-dex-name (:transfer-dex modal))
        pooled? (availability/pooled-perps-collateral? state)
        subaccount-source? (some? (amounts/normalize-evm-address (:transfer-from-subaccount modal)))
        use-send-asset? (or (some? dex) pooled? subaccount-source?)
        transfer-perps-dex (if pooled? "" (or dex ""))
        max-amount (availability/transfer-max-amount state modal)]
    (cond
      (not (amounts/finite-number? max-amount))
      {:ok? false
       :display-message "Unable to determine transfer balance."}

      (<= max-amount 0)
      {:ok? false
       :display-message (if to-perp?
                          "No spot USDC available to transfer."
                          "No perps balance available to transfer.")}

      (not (amounts/finite-number? amount))
      {:ok? false
       :display-message "Enter a valid amount."}

      (<= amount 0)
      {:ok? false
       :display-message "Enter an amount greater than 0."}

      (not (pos? (:value wire)))
      {:ok? false
       :display-message (below-smallest-amount-message amounts/default-wire-decimals "USDC")}

      (> (:value wire) max-amount)
      {:ok? false
       :display-message "Amount exceeds available balance."}

      use-send-asset?
      (if-let [request (named-dex-transfer-request state modal transfer-perps-dex to-perp? (:text wire))]
        {:ok? true
         :request request}
        {:ok? false
         :display-message "Connect your wallet before transferring funds."})

      :else
      {:ok? true
       :request {:action {:type "usdClassTransfer"
                          :amount (:text wire)
                          :toPerp to-perp?}}})))

(defn- main-account-only
  "The answer to a request that only the main account can make while a subaccount is
  selected, or nil. Whatever the form says, it cannot be sent."
  [state request-kind]
  (when-let [message (account-context/main-account-only-message state request-kind)]
    {:ok? false
     :main-account-only? true
     :display-message message}))

(defn- main-account-send-preview
  [state modal]
  (let [token (amounts/non-blank-text (:send-token modal))
        wire-token (when token
                     (spot-tokens/wire-token-id state {:coin token :token token}))
        symbol (or (amounts/non-blank-text (:send-symbol modal))
                   token
                   "Asset")
        amount-input (amounts/normalize-amount-input (:amount-input modal))
        amount (amounts/parse-input-amount amount-input)
        decimals (or (when token
                       (spot-tokens/wei-decimals state {:coin token :token token}))
                     amounts/default-wire-decimals)
        wire (wire-amount amount-input decimals)
        destination (amounts/normalize-evm-address (:destination-input modal))
        max-amount (amounts/parse-num (:send-max-amount modal))]
    (cond
      (not (seq token))
      {:ok? false
       :display-message "Select an asset to send."}

      (not (amounts/finite-number? max-amount))
      {:ok? false
       :display-message "Unable to determine sendable balance."}

      (<= max-amount 0)
      {:ok? false
       :display-message (str "No sendable " symbol " balance available.")}

      (and (str/blank? amount-input)
           (str/blank? (or (:destination-input modal) "")))
      {:ok? false}

      (nil? destination)
      {:ok? false
       :display-message "Enter a valid destination address."}

      (not (amounts/finite-number? amount))
      {:ok? false
       :display-message "Enter a valid amount."}

      (<= amount 0)
      {:ok? false
       :display-message "Enter an amount greater than 0."}

      (not (pos? (:value wire)))
      {:ok? false
       :display-message (below-smallest-amount-message decimals symbol)}

      (> (:value wire) max-amount)
      {:ok? false
       :display-message "Amount exceeds available balance."}

      (nil? wire-token)
      {:ok? false
       :display-message (str "Token data for " symbol " is still loading. Try again in a moment.")}

      :else
      {:ok? true
       :request {:action {:type "sendAsset"
                          :destination destination
                          :sourceDex "spot"
                          :destinationDex "spot"
                          :token wire-token
                          :amount (:text wire)
                          :fromSubAccount ""}}})))

(defn send-preview
  [state modal]
  (or (main-account-only state :send)
      (main-account-send-preview state modal)))

(defn withdraw-destination
  [flow-kind destination-input]
  (if (= flow-kind :hyperunit-address)
    (amounts/normalize-withdraw-destination destination-input)
    (amounts/normalize-evm-address destination-input)))

(defn withdraw-preview-error
  [{:keys [selected-asset destination destination-chain max-amount amount min-amount]}]
  (let [flow-kind (:flow-kind selected-asset)
        asset-symbol (or (:symbol selected-asset) "Asset")]
    (cond
      (nil? selected-asset)
      "Select an asset to withdraw."

      (nil? destination)
      "Enter a valid destination address."

      (and (= flow-kind :hyperunit-address)
           (not (seq destination-chain)))
      (str "Withdrawal source chain is unavailable for " asset-symbol ".")

      (<= max-amount 0)
      "No withdrawable balance available."

      (not (amounts/finite-number? amount))
      "Enter a valid amount."

      (and (amounts/finite-number? min-amount)
           (> min-amount 0)
           (< amount min-amount))
      (str "Minimum withdrawal is "
           (amounts/amount->text min-amount)
           " "
           asset-symbol
           ".")

      (> amount max-amount)
      "Amount exceeds withdrawable balance."

      :else nil)))

(defn withdraw-wire-token
  "Wire token id the Hyperunit withdrawal's `sendAsset` must name: the asset's
   Hyperliquid spot coin (`UBTC` for Bitcoin) resolved through spot metadata.
   Nil when the asset has no spot coin or spot metadata has not loaded."
  [state selected-asset]
  (when-let [spot-coin (amounts/non-blank-text (:spot-coin selected-asset))]
    (spot-tokens/wire-token-id state {:coin spot-coin})))

(defn withdraw-wire-decimals
  "Decimals a withdrawal amount carries: the Unit spot coin's weiDecimals for
   a Hyperunit withdrawal, else the USDC precision."
  [state selected-asset]
  (or (when-let [spot-coin (and (= :hyperunit-address (:flow-kind selected-asset))
                                (amounts/non-blank-text (:spot-coin selected-asset)))]
        (spot-tokens/wei-decimals state {:coin spot-coin}))
      amounts/default-wire-decimals))

(defn withdraw-request-action
  "The withdrawal exchange action. `amount` is the wire amount text, or a
   number that is floored to the USDC precision."
  [selected-asset amount destination destination-chain wire-token]
  (let [amount-text (if (string? amount) amount (amounts/amount->text amount))]
    (if (= :hyperunit-address (:flow-kind selected-asset))
      {:type "hyperunitSendAssetWithdraw"
       :asset (name (:key selected-asset))
       :token wire-token
       :amount amount-text
       :destination destination
       :destinationChain destination-chain
       :network (:network selected-asset)}
      {:type "withdraw3"
       :amount amount-text
       :destination destination})))

(defn- main-account-withdraw-preview
  [state modal]
  (let [selected-asset (availability/withdraw-asset state modal)
        flow-kind (:flow-kind selected-asset)
        destination-chain (amounts/non-blank-text (:hyperunit-source-chain selected-asset))
        decimals (withdraw-wire-decimals state selected-asset)
        wire (wire-amount (:amount-input modal) decimals)
        destination (withdraw-destination flow-kind (:destination-input modal))
        max-amount (availability/withdraw-max-amount state selected-asset)
        min-amount (assets-domain/withdraw-minimum-amount selected-asset)
        wire-token (withdraw-wire-token state selected-asset)
        display-message (withdraw-preview-error {:selected-asset selected-asset
                                                 :destination destination
                                                 :destination-chain destination-chain
                                                 :max-amount max-amount
                                                 :amount (:value wire)
                                                 :min-amount min-amount})]
    (cond
      (seq display-message)
      {:ok? false
       :display-message display-message}

      (not (pos? (:value wire)))
      {:ok? false
       :display-message (below-smallest-amount-message decimals (or (:symbol selected-asset)
                                                                     "Asset"))}

      (and (= flow-kind :hyperunit-address) (nil? wire-token))
      {:ok? false
       :display-message (str "Token data for " (or (:symbol selected-asset) "this asset")
                             " is still loading. Try again in a moment.")}

      :else
      {:ok? true
       :request {:action (withdraw-request-action selected-asset
                                                  (:text wire)
                                                  destination
                                                  destination-chain
                                                  wire-token)}})))

(defn withdraw-preview
  [state modal]
  (or (main-account-only state :withdraw)
      (main-account-withdraw-preview state modal)))

(defn deposit-preview
  [state modal]
  (let [deposit-step (normalize-deposit-step (:deposit-step modal))
        selected-asset (assets-domain/deposit-asset state modal)
        amount (amounts/parse-input-amount (:amount-input modal))
        wire (wire-amount (:amount-input modal) amounts/default-wire-decimals)
        min-amount (or (:minimum selected-asset)
                       assets-domain/deposit-min-usdc)
        flow-kind (:flow-kind selected-asset)]
    (cond
      (not= deposit-step :amount-entry)
      {:ok? false}

      (nil? selected-asset)
      {:ok? false
       :display-message "Select an asset to deposit."}

      (not (assets-domain/deposit-asset-implemented? selected-asset))
      {:ok? false
       :display-message (str (:symbol selected-asset)
                             " deposits are not implemented yet in Hyperopen.")}

      (= flow-kind :hyperunit-address)
      (if-let [from-chain (amounts/non-blank-text (:hyperunit-source-chain selected-asset))]
        {:ok? true
         :request {:action {:type "hyperunitGenerateDepositAddress"
                            :asset (name (:key selected-asset))
                            :fromChain from-chain
                            :network (:network selected-asset)}}}
        {:ok? false
         :display-message (str (:symbol selected-asset)
                               " address deposits are not implemented yet in Hyperopen.")})

      (= flow-kind :route)
      (cond
        (not (amounts/finite-number? amount))
        {:ok? false
         :display-message "Enter a valid amount."}

        (<= amount 0)
        {:ok? false
         :display-message "Enter an amount greater than 0."}

        (not (pos? (:value wire)))
        {:ok? false
         :display-message (below-smallest-amount-message amounts/default-wire-decimals
                                                         (:symbol selected-asset))}

        (< (:value wire) min-amount)
        {:ok? false
         :display-message (str "Minimum deposit is " min-amount " "
                               (:symbol selected-asset) ".")}

        (and (amounts/finite-number? (:maximum selected-asset))
             (> (:value wire) (:maximum selected-asset)))
        {:ok? false
         :display-message (str "Maximum deposit is " (:maximum selected-asset) " "
                               (:symbol selected-asset) ".")}

        (= (:key selected-asset) :usdt)
        {:ok? true
         :request {:action {:type "lifiUsdtToUsdcBridge2Deposit"
                            :asset (name (:key selected-asset))
                            :amount (:text wire)
                            :chainId assets-domain/deposit-chain-id-mainnet}}}

        (= (:key selected-asset) :usdh)
        {:ok? true
         :request {:action {:type "acrossUsdcToUsdhDeposit"
                            :asset (name (:key selected-asset))
                            :amount (:text wire)
                            :chainId assets-domain/deposit-chain-id-mainnet}}}

        :else
        {:ok? false
         :display-message (str (:symbol selected-asset)
                               " route deposits are not implemented yet in Hyperopen.")})

      (not= flow-kind :bridge2)
      {:ok? false
       :display-message "Deposit flow unavailable."}

      (not (amounts/finite-number? amount))
      {:ok? false
       :display-message "Enter a valid amount."}

      (<= amount 0)
      {:ok? false
       :display-message "Enter an amount greater than 0."}

      (not (pos? (:value wire)))
      {:ok? false
       :display-message (below-smallest-amount-message amounts/default-wire-decimals
                                                       (:symbol selected-asset))}

      (< (:value wire) min-amount)
      {:ok? false
       :display-message (str "Minimum deposit is " min-amount " "
                             (:symbol selected-asset) ".")}

      :else
      {:ok? true
       :request {:action {:type "bridge2Deposit"
                          :asset (name (:key selected-asset))
                          :amount (:text wire)
                          :chainId (:chain-id selected-asset)}}})))

(defn preview
  [state modal]
  (case (normalize-mode (:mode modal))
    :deposit (deposit-preview state modal)
    :send (send-preview state modal)
    :transfer (transfer-preview state modal)
    :withdraw (withdraw-preview state modal)
    {:ok? false
     :display-message "Funding action unavailable."}))
