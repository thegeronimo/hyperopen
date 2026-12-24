(ns hyperopen.funding.domain.deposit-outcome
  "How a deposit through the wallet ended. The `:status` of a result is

  \"ok\"       the deposit is confirmed;
  \"err\"      nothing was moved, so the same can be sent again;
  \"unknown\"  the transaction that moves the money may have been sent;
  \"swapped\"  the USDT was swapped to USDC, but the USDC is not known to be deposited.
              `:amount` of it is certain to be in the wallet, if given.

  `:error` is a reason after \"err\" and whole sentences after the last two."
  (:require [clojure.string :as str]
            [hyperopen.funding.domain.wallet-error :as wallet-error]))

(def ^:private transactions
  {:deposit {:name "deposit"
             :advice "Check your wallet before you deposit again."}
   :swap {:name "swap to USDC"
          :advice (str "Nothing was deposited. Check your wallet. If the swap went through, "
                       "deposit the USDC.")}})

(defn- sentences
  [& texts]
  (str/join " " texts))

(defn nothing-moved
  "The result when `err` came before the transaction that moves the money. `text` are the
  words for it."
  [err text]
  {:status "err"
   :error (if (contains? #{:receipt-timeout :no-hash} (wallet-error/kind err))
            "The approval is not confirmed yet. Try again in a moment."
            text)})

(defn of-failed-transaction
  "The result when sending or confirming the `transaction` that moves the money, a
  `:deposit` or a `:swap`, ended with `err`. `text` are the words for it."
  [transaction err text]
  (let [{:keys [advice] what :name} (get transactions transaction)
        kind (wallet-error/kind err)]
    (cond
      (or (= :reverted kind) (wallet-error/turned-down? err))
      {:status "err" :error text}

      (= :receipt-timeout kind)
      {:status "unknown"
       :error (sentences (str "Your " what " was sent, but it is not confirmed yet.")
                         advice
                         (str "Transaction: " (wallet-error/tx-hash err)))}

      (= :no-hash kind)
      {:status "unknown"
       :error (sentences (str "Your wallet did not say whether the " what " was sent.") advice)}

      :else
      {:status "unknown"
       :error (sentences (wallet-error/problem-sentence err)
                         (str "The " what " may still have been sent.")
                         advice)})))

(def usdc-not-visible
  {:status "swapped"
   :error (str "The swap to USDC is done, but your wallet does not show the USDC yet. Check "
               "your wallet, then deposit the USDC.")})

(defn too-little-usdc
  "The result of a swap that brought only `amount` of USDC. The bridge keeps deposits under
  `minimum` without crediting them."
  [amount minimum]
  {:status "swapped"
   :amount amount
   :error (sentences (str "The swap to USDC is done, but it brought only " amount " USDC.")
                     (str "Hyperliquid does not credit deposits under " minimum
                          " USDC, so nothing was deposited.")
                     "The USDC is in your wallet.")})

(defn after-swap
  "The result of depositing the `amount` of USDC that a swap brought, as the result of the
  whole."
  [amount {:keys [status error] :as result}]
  (case status
    "ok" result
    "err" {:status "swapped"
           :amount amount
           :error (sentences (str "The swap to USDC is done, but the deposit is not: "
                                  (str/replace (str error) #"\.+$" "") ".")
                             (str amount " USDC is in your wallet.")
                             "You can deposit it as USDC.")}
    {:status "swapped"
     :error (sentences "The swap to USDC is done." error)}))
