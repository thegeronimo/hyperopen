(ns hyperopen.api.trading.user-actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.trading.debug-exchange-simulator :as debug-exchange-simulator]
            [hyperopen.api.trading.http :as http]
            [hyperopen.api.trading.user-actions :as user-actions]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.wallet.provider-registry :as provider-registry]))

(def ^:private arbitrum-chain-id 0xa4b1)

(def ^:private arbitrum-sepolia-chain-id 0x66eee)

(def ^:private owner-address
  "0x1111111111111111111111111111111111111111")

(def ^:private chain-number-gen
  (gen/frequency [[1 (gen/return arbitrum-chain-id)]
                  [1 (gen/return arbitrum-sepolia-chain-id)]
                  [1 (gen/elements [1 10 137 8453 42161 56 11155111])]
                  [4 (gen/choose 1 2147483647)]]))

(defn- hex-chain-id
  [n]
  (str "0x" (.toString n 16)))

(def ^:private valid-chain-id-gen
  (gen/let [n chain-number-gen
            form (gen/elements [:int :hex :decimal :padded-hex])]
    {:n n
     :raw (case form
            :int n
            :hex (hex-chain-id n)
            :decimal (str n)
            :padded-hex (str "  " (hex-chain-id n) " "))}))

(def ^:private invalid-chain-id-gen
  (gen/fmap (fn [raw] {:n nil :raw raw})
            (gen/elements [nil "" "   " 0 "0" "0x0" -1 "-8453" "0x" "chain" "mainnet" {} []])))

(def ^:private chain-id-gen
  (gen/frequency [[4 valid-chain-id-gen]
                  [1 invalid-chain-id-gen]]))

(defn- expected-context
  [n]
  (let [n* (or n arbitrum-chain-id)]
    {:signature-chain-id (hex-chain-id n*)
     :hyperliquid-chain (if (= n* arbitrum-sepolia-chain-id) "Testnet" "Mainnet")}))

(deftest user-signing-context-signs-on-the-wallet-chain-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [n raw]} chain-id-gen]
                  (= (expected-context n)
                     (user-actions/resolve-user-signing-context
                      (atom {:wallet {:chain-id raw}})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled-thenable
  [outcome]
  (js-obj "then" (fn [on-ok on-err]
                   (let [[kind value] outcome
                         next-outcome (try
                                        (case kind
                                          :ok [:ok (if on-ok (on-ok value) value)]
                                          :err (if on-err [:ok (on-err value)] outcome))
                                        (catch :default e [:err e]))
                         [next-kind next-value] next-outcome]
                     (if (and (= :ok next-kind)
                              (some? next-value)
                              (fn? (.-then next-value)))
                       next-value
                       (settled-thenable next-outcome))))
          "catch" (fn [on-err]
                    (let [[kind value] outcome]
                      (if (= :err kind)
                        (settled-thenable (try [:ok (on-err value)]
                                               (catch :default e [:err e])))
                        (settled-thenable outcome))))))

(def ^:private provider-answer-gen
  (gen/frequency [[4 (gen/fmap (fn [chain] [:ok chain]) chain-id-gen)]
                  [1 (gen/return [:err {:n nil :raw nil}])]]))

(defn- signature
  []
  (settled-thenable [:ok #js {:r "0x1" :s "0x2" :v 27}]))

(defn- run-signing!
  [submit! stored-chain-id [answer-kind {provider-raw :raw}] action]
  (let [signed (atom nil)
        posted (atom nil)
        provider (js-obj "request" (fn [_]
                                     (settled-thenable
                                      (if (= :ok answer-kind)
                                        [:ok provider-raw]
                                        [:err (js/Error. "user rejected")]))))
        crypto {:sign-approve-agent-action! (fn [_ action*] (reset! signed action*) (signature))
                :sign-usd-class-transfer-action! (fn [_ action*] (reset! signed action*) (signature))}]
    (with-redefs [provider-registry/provider (fn [] provider)
                  trading-crypto-modules/load-trading-crypto-module! (fn [] (settled-thenable [:ok crypto]))
                  debug-exchange-simulator/simulated-fetch-response (fn
                                                                      ([_] nil)
                                                                      ([_ _] nil))
                  http/json-post! (fn [_ payload]
                                    (reset! posted (:action payload))
                                    (settled-thenable [:ok {}]))
                  http/post-signed-action! (fn
                                             ([action* _ _]
                                              (reset! posted action*)
                                              (settled-thenable [:ok {:status "ok"}]))
                                             ([action* _ _ _]
                                              (reset! posted action*)
                                              (settled-thenable [:ok {:status "ok"}])))
                  http/parse-json! identity]
      (submit! (atom {:wallet {:chain-id stored-chain-id}}) owner-address action))
    {:signed @signed
     :posted @posted}))

(defn- active-chain-number
  [[answer-kind provider-chain] stored-chain]
  (or (when (= :ok answer-kind) (:n provider-chain))
      (:n stored-chain)))

(deftest user-signed-transfer-uses-the-provider-active-chain-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [stored chain-id-gen
                               answer provider-answer-gen]
                  (let [{:keys [signed posted]} (run-signing! user-actions/submit-usd-class-transfer!
                                                              (:raw stored)
                                                              answer
                                                              {:type "usdClassTransfer"
                                                               :amount "1"
                                                               :toPerp true})
                        {:keys [signature-chain-id hyperliquid-chain]}
                        (expected-context (active-chain-number answer stored))]
                    (and (= signature-chain-id (:signatureChainId signed))
                         (= hyperliquid-chain (:hyperliquidChain signed))
                         (= signed posted)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest approve-agent-signs-on-the-wallet-active-chain-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [stored chain-id-gen
                               answer provider-answer-gen
                               nonce (gen/choose 1 2147483647)]
                  (let [action {:type "approveAgent"
                                :agentAddress "0x9999999999999999999999999999999999999999"
                                :nonce nonce
                                :hyperliquidChain "Mainnet"
                                :signatureChainId "0xa4b1"}
                        {:keys [signed posted]} (run-signing! user-actions/approve-agent!
                                                              (:raw stored)
                                                              answer
                                                              action)
                        chain-number (active-chain-number answer stored)]
                    (and (= (if chain-number
                              (assoc action :signatureChainId (hex-chain-id chain-number))
                              action)
                            signed)
                         (= signed posted)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
