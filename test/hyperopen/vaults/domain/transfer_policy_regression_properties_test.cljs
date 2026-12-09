(ns hyperopen.vaults.domain.transfer-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vaults.detail.transfer :as detail-transfer]
            [hyperopen.vaults.domain.transfer-policy :as transfer-policy]))

(def ^:private vault-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private leader-address
  "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private spot-shortfall-message
  "Vault deposits use your perps USDC. Transfer USDC from spot to perps first.")

(def ^:private plain-shortfall-message
  "Amount exceeds your available USDC.")

(defn- micros->text
  [micros]
  (let [whole (js/Math.floor (/ micros 1000000))
        fraction (- micros (* whole 1000000))
        fraction-text (str fraction)]
    (str whole "." (subs (str "000000" fraction-text) (count fraction-text)))))

(defn- account-state
  [mode spot-micros perps-micros]
  (cond-> {:ui {:locale "en-US"}
           :wallet {:address leader-address}
           :vaults {:details-by-address {vault-address {:name "Vault Detail"
                                                        :leader leader-address
                                                        :allow-deposits? true}}
                    :merged-index-rows [{:vault-address vault-address
                                         :name "Vault Detail"
                                         :leader leader-address}]}
           :spot {:clearinghouse-state
                  {:balances [{:coin "USDC"
                               :total (micros->text spot-micros)
                               :hold "0"}]}}
           :webdata2 {:clearinghouseState
                      {:withdrawable (micros->text perps-micros)}}}
    (some? mode) (assoc :account {:mode mode})))

(defn- deposit-preview
  [state amount-micros]
  (transfer-policy/vault-transfer-preview
   state
   {:mode :deposit
    :vault-address vault-address
    :amount-input (micros->text amount-micros)}))

(def ^:private balance-micros-gen
  (gen/one-of [(gen/choose 0 2000000)
               (gen/choose 0 1000000000000)]))

(def ^:private amount-offset-gen
  (gen/one-of [(gen/elements [-2 -1 0 1 2])
               (gen/choose -500000000 500000000)]))

(def ^:private deposit-case-gen
  (gen/let [spot balance-micros-gen
            perps balance-micros-gen
            offset amount-offset-gen
            anchor (gen/elements [:spot :perps])]
    {:spot spot
     :perps perps
     :amount (max 1 (+ offset (if (= anchor :spot) spot perps)))}))

(defn- expected-ok?
  [mode {:keys [spot perps amount]}]
  (case mode
    :classic (<= amount perps)
    :unified (<= amount spot)
    true))

(deftest deposit-cap-follows-account-mode-balance-property-test
  (doseq [mode [:classic :unified nil]]
    (let [property (prop/for-all [c deposit-case-gen]
                     (= (expected-ok? mode c)
                        (:ok? (deposit-preview (account-state mode (:spot c) (:perps c))
                                               (:amount c)))))
          result (tc/quick-check 200 property)]
      (is (true? (:pass? result)) (pr-str mode (:shrunk result))))))

(defn- float-product-falls-short?
  [micros]
  (< (js/Math.floor (* (js/parseFloat (micros->text micros)) 1000000)) micros))

(def ^:private float-short-balance-micros-gen
  (gen/such-that float-product-falls-short?
                 (gen/one-of [(gen/choose 1 2000000)
                              (gen/choose 1 1000000000000)])
                 5000))

(deftest deposit-of-exactly-a-float-imprecise-balance-is-accepted-property-test
  (let [property (prop/for-all [balance float-short-balance-micros-gen
                                other balance-micros-gen]
                   (let [classic (account-state :classic other balance)
                         unified (account-state :unified balance other)
                         classic-spot-only (account-state :classic balance 0)]
                     (and (true? (:ok? (deposit-preview classic balance)))
                          (false? (:ok? (deposit-preview classic (inc balance))))
                          (true? (:ok? (deposit-preview unified balance)))
                          (false? (:ok? (deposit-preview unified (inc balance))))
                          (= spot-shortfall-message
                             (:display-message (deposit-preview classic-spot-only balance)))
                          (= plain-shortfall-message
                             (:display-message (deposit-preview classic-spot-only (inc balance)))))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest classic-deposit-ignores-spot-usdc-property-test
  (let [property (prop/for-all [spot balance-micros-gen
                                amount (gen/choose 1 1000000000)]
                   (false? (:ok? (deposit-preview (account-state :classic spot 0) amount))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest classic-over-cap-message-hints-spot-transfer-only-when-spot-covers-property-test
  (let [property (prop/for-all [c deposit-case-gen]
                   (let [result (deposit-preview (account-state :classic (:spot c) (:perps c))
                                                 (:amount c))]
                     (cond
                       (:ok? result) (nil? (:display-message result))
                       (>= (:spot c) (:amount c)) (= spot-shortfall-message (:display-message result))
                       :else (= plain-shortfall-message (:display-message result)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest deposit-available-usdc-is-mode-balance-or-nil-property-test
  (let [property (prop/for-all [spot balance-micros-gen
                                perps balance-micros-gen]
                   (and (= (/ perps 1000000)
                           (transfer-policy/deposit-available-usdc (account-state :classic spot perps)))
                        (= (/ spot 1000000)
                           (transfer-policy/deposit-available-usdc (account-state :unified spot perps)))
                        (nil? (transfer-policy/deposit-available-usdc (account-state nil spot perps)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- floor-to-cents
  [micros]
  (/ (js/Math.floor (/ micros 10000)) 100))

(deftest deposit-max-in-detail-read-model-follows-account-mode-property-test
  (let [property (prop/for-all [spot balance-micros-gen
                                perps balance-micros-gen]
                   (let [read-model (fn [mode]
                                      (detail-transfer/read-model
                                       (account-state mode spot perps)
                                       {:vault-address vault-address
                                        :vault-name "Vault Detail"
                                        :details {}}))
                         close? (fn [a b] (< (js/Math.abs (- a b)) 0.0000001))]
                     (and (close? (floor-to-cents perps)
                                  (:deposit-max-usdc (read-model :classic)))
                          (close? (floor-to-cents spot)
                                  (:deposit-max-usdc (read-model :unified))))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest deposit-max-in-detail-read-model-uses-perps-withdrawable-while-mode-is-unknown-property-test
  (let [property (prop/for-all [spot balance-micros-gen
                                perps balance-micros-gen]
                   (let [read-model (detail-transfer/read-model
                                     (account-state nil spot perps)
                                     {:vault-address vault-address
                                      :vault-name "Vault Detail"
                                      :details {}})]
                     (< (js/Math.abs (- (floor-to-cents perps)
                                        (:deposit-max-usdc read-model)))
                        0.0000001)))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
