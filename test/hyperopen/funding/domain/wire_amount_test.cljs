(ns hyperopen.funding.domain.wire-amount-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.application.modal-state :as modal-state]
            [hyperopen.funding.domain.amounts :as amounts]
            [hyperopen.funding.domain.availability :as availability]
            [hyperopen.funding.domain.policy :as policy]
            [hyperopen.funding.domain.preview :as preview]))

(def ^:private destination
  "0x1111111111111111111111111111111111111111")

(def ^:private btc-destination
  "bc1qexampleexampleexampleexample0000")

(def ^:private hype-wire-id
  "HYPE:0x0d01dc56dcaaca66ad901c959b4011ec")

(def ^:private usdc-wire-id
  "USDC:0x6d1e7cde53ba9467b783cb7c530ce054")

(def ^:private spot-meta-state
  {:spot {:meta {:tokens [{:name "USDC" :index 0 :weiDecimals 8
                           :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}
                          {:name "HYPE" :index 150 :weiDecimals 8
                           :tokenId "0x0d01dc56dcaaca66ad901c959b4011ec"}
                          {:name "PURR" :index 1 :weiDecimals 5
                           :tokenId "0xc1fb593aeffbeb02f85e0308e9956a90"}
                          {:name "UBTC" :index 197 :weiDecimals 8
                           :tokenId "0x8f254b963e8468305d409b33aa137c67"}]}}})

(defn- send-wire
  [modal]
  (preview/send-preview spot-meta-state
                        (merge {:destination-input destination} modal)))

(defn- saved-amount-input
  [effects]
  (some (fn [[effect-id path value]]
          (when (and (= :effects/save effect-id)
                     (= [:funding-ui :modal] path))
            (:amount-input value)))
        effects))

(defn- spot-to-perps-state
  [rows]
  {:spot {:clearinghouse-state {:balances rows}}
   :funding-ui {:modal (merge (modal-state/default-funding-modal-state)
                              {:open? true :mode :transfer :to-perp? true})}})

(deftest amount-text-floors-and-never-rounds-up-test
  (is (= "0.123456" (amounts/amount->text 0.12345678)))
  (is (= "0" (amounts/amount->text 0.0000004)))
  (is (= "99.9" (amounts/amount->text (- 100.1 0.2))))
  (is (= "0.12345678" (amounts/amount->text 0.12345678 8)))
  (is (= "0" (amounts/amount->text js/NaN))))

(deftest total-minus-hold-is-exact-for-large-balances-test
  (is (= 297580.82 (availability/derived-balance-row-available {:total "297580.91" :hold "0.09"})))
  (is (= 12345678.12345678 (availability/derived-balance-row-available {:total "12345678.12345678" :hold "0"})))
  (is (= 99.9 (availability/derived-balance-row-available {:total "100.1" :hold "0.2"})))
  (is (= 99.9 (availability/derived-balance-row-available {:total 100.1 :hold 0.2}))))

(deftest send-wires-the-typed-amount-floored-at-the-token-precision-test
  (testing "an 8-decimal full balance is sent exactly, not rounded above the max"
    (let [result (send-wire {:send-token hype-wire-id
                             :send-max-amount 0.12345678
                             :amount-input "0.12345678"})]
      (is (true? (:ok? result)))
      (is (= "0.12345678" (get-in result [:request :action :amount])))))
  (testing "a typed amount is floored, never rounded up past what was typed"
    (is (= "0.12345651"
           (get-in (send-wire {:send-token hype-wire-id
                               :send-max-amount 100
                               :amount-input "0.123456519"})
                   [:request :action :amount]))))
  (testing "a token with fewer decimals is floored to its own precision"
    (is (= "1.23456"
           (get-in (send-wire {:send-token "PURR:0xc1fb593aeffbeb02f85e0308e9956a90"
                               :send-max-amount 10
                               :amount-input "1.234569"})
                   [:request :action :amount]))))
  (testing "an amount below the token's smallest unit is refused, not wired as 0"
    (is (= {:ok? false
            :display-message "Enter at least 0.00000001 USDC."}
           (send-wire {:send-token usdc-wire-id
                       :send-symbol "USDC"
                       :send-max-amount 1
                       :amount-input "0.000000004"})))))

(deftest hyperunit-withdraw-wires-the-unit-coin-precision-test
  (let [state (assoc-in spot-meta-state
                        [:spot :clearinghouse-state :balances]
                        [{:coin "UBTC" :token 197 :total "1" :hold "0"}])
        result (preview/withdraw-preview state {:withdraw-selected-asset-key :btc
                                                :destination-input btc-destination
                                                :amount-input "0.00312345"})]
    (is (true? (:ok? result)))
    (is (= "0.00312345" (get-in result [:request :action :amount])))))

(deftest usdc-transfer-below-one-micro-is-refused-test
  (let [state (spot-to-perps-state [{:coin "USDC" :total "10" :hold "0"}])
        modal (get-in state [:funding-ui :modal])]
    (is (= {:ok? false
            :display-message "Enter at least 0.000001 USDC."}
           (policy/transfer-preview state (assoc modal :amount-input "0.0000004"))))
    (is (= "1.234567"
           (get-in (policy/transfer-preview state (assoc modal :amount-input "1.2345678"))
                   [:request :action :amount])))))

(deftest transfer-max-is-accepted-by-its-own-preview-test
  (testing "float noise from total minus hold does not push MAX above the balance"
    (let [state (spot-to-perps-state [{:coin "USDC" :total "100.1" :hold "0.2"}])
          modal (get-in state [:funding-ui :modal])
          max-text (saved-amount-input (funding-actions/set-funding-amount-to-max state))]
      (is (= 99.9 (availability/transfer-max-amount state modal)))
      (is (= "99.9" max-text))
      (is (true? (:ok? (policy/transfer-preview state (assoc modal :amount-input max-text)))))))
  (testing "MAX floors an 8-decimal balance and agrees with the 100% button"
    (let [state (spot-to-perps-state [{:coin "USDC" :total "10.12345678" :hold "0"}])
          modal (get-in state [:funding-ui :modal])
          max-text (saved-amount-input (funding-actions/set-funding-amount-to-max state))
          percent-text (saved-amount-input
                        (funding-actions/set-funding-transfer-amount-percent state 100))]
      (is (= "10.123456" max-text))
      (is (= max-text percent-text))
      (is (true? (:ok? (policy/transfer-preview state (assoc modal :amount-input max-text))))))))
