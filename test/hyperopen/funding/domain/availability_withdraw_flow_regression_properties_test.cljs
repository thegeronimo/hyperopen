(ns hyperopen.funding.domain.availability-withdraw-flow-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.domain.assets :as assets-domain]
            [hyperopen.funding.domain.availability :as availability]))

(def ^:private wallet-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private modal-path
  [:funding-ui :modal])

(defn- withdraw-flow-state
  [stored-modal]
  {:wallet {:address wallet-address}
   :spot {:clearinghouse-state {:balances [{:coin "USDC" :available "12.5" :total "12.5" :hold "0"}
                                           {:coin "BTC" :available "0.5" :total "0.5" :hold "0"}]}}
   :webdata2 {:clearinghouseState {:clearinghouseState {:withdrawable "8.5"}}}
   :funding-ui {:modal stored-modal}})

(defn- apply-saves
  [state effects]
  (reduce (fn [acc [effect-id path value]]
            (if (and (= :effects/save effect-id) (= modal-path path))
              (assoc-in acc modal-path value)
              acc))
          state
          effects))

(def ^:private withdraw-asset-keys
  (mapv :key (assets-domain/withdraw-assets {})))

(def ^:private flow-asset-key-gen
  (gen/one-of [(gen/elements withdraw-asset-keys)
               (gen/elements [:usdt :nope nil "BTC" " eth " "Sol" "garbage" 7])]))

(def ^:private raw-step-gen
  (gen/elements [:asset-select :amount-entry "amount-entry" " Amount-Entry " "asset-select"
                 " ASSET-SELECT" :bogus nil "x" 3]))

(defn- expected-step
  [raw-step]
  (if (or (= :amount-entry raw-step)
          (and (string? raw-step)
               (= "amount-entry" (str/lower-case (str/trim raw-step)))))
    :amount-entry
    :asset-select))

(def ^:private flow-search-term-gen
  (gen/one-of [(gen/elements ["" " " "btc" " ETH" "bit" "usd" "Arbitrum" "zzz" "SoLaNa"])
               gen/string-alphanumeric]))

(def ^:private flow-op-gen
  (gen/one-of
   [(gen/fmap (fn [term] [:search term]) flow-search-term-gen)
    (gen/fmap (fn [k] [:select k]) flow-asset-key-gen)
    (gen/return [:return])
    (gen/fmap (fn [step] [:set-step step]) raw-step-gen)
    (gen/fmap (fn [amount] [:amount amount]) (gen/elements ["1" "6" "8" "12.5" "0.001" "abc" ""]))]))

(def ^:private prior-modal-gen
  (gen/hash-map :withdraw-step (gen/elements [:asset-select :amount-entry "amount-entry" nil])
                :withdraw-search-input (gen/elements ["" "btc" "stale search"])
                :amount-input (gen/elements ["" "99" "1.5"])
                :withdraw-selected-asset-key flow-asset-key-gen))

(defn- run-op
  [state [kind arg]]
  (case kind
    :search (funding-actions/search-funding-withdraw-assets state arg)
    :select (funding-actions/select-funding-withdraw-asset state arg)
    :return (funding-actions/return-to-funding-withdraw-asset-select state)
    :set-step (funding-actions/set-funding-modal-field state [:withdraw-step] arg)
    :amount (funding-actions/enter-funding-withdraw-amount state arg)))

(defn- step-model
  [model [kind arg]]
  (case kind
    :search (assoc model :search (str arg))
    :select (assoc model :step :amount-entry :amount-cleared? true)
    :return (assoc model :step :asset-select :amount-cleared? true)
    :set-step (let [step (expected-step arg)]
                (cond-> (assoc model :step step)
                  (= :asset-select step) (assoc :amount-cleared? true)))
    :amount (assoc model :amount-cleared? false)))

(defn- modal-agrees-with-model?
  [modal model]
  (and (= (:step model) (:withdraw-step modal))
       (= (:search model) (:withdraw-search-input modal))
       (or (not (:amount-cleared? model))
           (= "" (:amount-input modal)))))

(defn- view-model-agrees-with-model?
  [state model]
  (let [modal (get-in state modal-path)
        vm (funding-actions/funding-modal-view-model state)
        amount-entry? (= :amount-entry (:step model))
        symbol (get-in vm [:withdraw-selected-asset :symbol])]
    (and (= (:step model) (:withdraw-step vm))
         (= (if amount-entry? :withdraw/detail :withdraw/select)
            (get-in vm [:content :kind]))
         (or amount-entry? (true? (:submit-disabled? vm)))
         (or amount-entry? (nil? (:status-message vm)))
         (or amount-entry? (not (get-in vm [:feedback :visible?])))
         (= (if amount-entry? (str "Withdraw " symbol) "Withdraw")
            (get-in vm [:modal :title] (:title vm)))
         (= (mapv :key (availability/withdraw-assets-filtered state modal))
            (mapv :key (:withdraw-assets vm)))
         (= (mapv :key (availability/withdraw-assets state))
            (mapv :key (:withdraw-all-assets vm))))))

(deftest withdraw-flow-steps-search-and-amount-follow-the-step-model-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [prior prior-modal-gen
                               ops (gen/vector flow-op-gen 0 8)]
                  (let [opened (apply-saves (withdraw-flow-state prior)
                                            (funding-actions/open-funding-withdraw-modal (withdraw-flow-state prior)))
                        initial-model {:step :asset-select :search "" :amount-cleared? true}]
                    (and (modal-agrees-with-model? (get-in opened modal-path) initial-model)
                         (view-model-agrees-with-model? opened initial-model)
                         (loop [state opened
                                model initial-model
                                remaining ops]
                           (if-let [op (first remaining)]
                             (let [state* (apply-saves state (run-op state op))
                                   model* (step-model model op)]
                               (if (and (modal-agrees-with-model? (get-in state* modal-path) model*)
                                        (view-model-agrees-with-model? state* model*))
                                 (recur state* model* (rest remaining))
                                 false))
                             true))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest withdraw-errors-surface-only-once-the-amount-step-is-reached-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [step (gen/elements [:asset-select :amount-entry])
                               error (gen/elements ["Withdrawal failed." "Insufficient balance." "Network error"])
                               asset-key (gen/elements [:usdc :btc :eth])
                               amount (gen/elements ["" "6" "abc" "100000"])]
                  (let [state (withdraw-flow-state {:open? true
                                                    :mode :withdraw
                                                    :withdraw-step step
                                                    :withdraw-selected-asset-key asset-key
                                                    :amount-input amount
                                                    :destination-input wallet-address
                                                    :error error})
                        vm (funding-actions/funding-modal-view-model state)]
                    (= (= :amount-entry step)
                       (true? (get-in vm [:feedback :visible?]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
