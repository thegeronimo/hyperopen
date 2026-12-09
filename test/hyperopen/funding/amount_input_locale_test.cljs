(ns hyperopen.funding.amount-input-locale-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.domain.amounts :as amounts]
            [hyperopen.funding.domain.policy :as policy]
            [hyperopen.views.account-info.tabs.balances.shared :as balances-shared]))

(defn- base-state
  [locale]
  {:ui {:locale locale}
   :wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
   :spot {:clearinghouse-state {:balances [{:coin "USDC" :available "1234.5" :total "1234.5" :hold "0"}]}}
   :webdata2 {:clearinghouseState {:availableToWithdraw "1234.5"
                                   :marginSummary {:accountValue "2000"
                                                   :totalMarginUsed "0"}}}
   :funding-ui {:modal (funding-actions/default-funding-modal-state)}})

(defn- typed-amount-input
  [locale text]
  (let [state (assoc-in (base-state locale)
                        [:funding-ui :modal]
                        {:open? true
                         :mode :send
                         :amount-input ""})
        [_ _ next-modal] (first (funding-actions/set-funding-modal-field state
                                                                         [:amount-input]
                                                                         text))]
    (:amount-input next-modal)))

(deftest set-funding-modal-field-amount-input-reads-text-under-ui-locale-test
  (is (= "0.5" (typed-amount-input "de-DE" "0,5")))
  (is (= "1234.5" (typed-amount-input "de-DE" "1234,5")))
  (is (= "0.5" (typed-amount-input "fr-FR" "0,5")))
  (is (= "1234.5" (typed-amount-input "en-US" "1,234.5")))
  (is (nil? (amounts/parse-input-amount (typed-amount-input "en-US" "0,5"))))
  (is (nil? (amounts/parse-input-amount (typed-amount-input "de-DE" "1,2,3"))))
  (is (nil? (amounts/parse-input-amount (typed-amount-input "en-US" "12abc"))))
  (is (nil? (amounts/parse-input-amount (typed-amount-input "en-US" "1.2.3")))))

(def ^:private send-destination
  "0x1111111111111111111111111111111111111111")

(deftest submit-funding-send-signs-the-amount-typed-under-de-de-test
  (let [state (-> (base-state "de-DE")
                  (assoc-in [:funding-ui :modal]
                            (merge (funding-actions/default-funding-modal-state)
                                   {:open? true
                                    :mode :send
                                    :send-token "HYPE:0x0d01dc56dcaaca66ad901c959b4011ec"
                                    :send-symbol "HYPE"
                                    :send-max-amount 10
                                    :destination-input send-destination})))
        [_ _ typed-modal] (first (funding-actions/set-funding-modal-field state
                                                                         [:amount-input]
                                                                         "0,5"))
        effects (funding-actions/submit-funding-send
                 (assoc-in state [:funding-ui :modal] typed-modal))
        submitted (some (fn [[effect-id request]]
                          (when (= :effects/api-submit-funding-send effect-id)
                            request))
                        effects)]
    (is (= "0.5" (get-in submitted [:action :amount])))))

(deftest set-funding-amount-to-max-round-trips-send-max-text-in-every-locale-test
  (doseq [locale ["en-US" "de-DE" "fr-FR"]]
    (let [state (-> (base-state locale)
                    (assoc-in [:funding-ui :modal]
                              (merge (funding-actions/default-funding-modal-state)
                                     {:open? true
                                      :mode :send
                                      :send-max-amount 1234.5
                                      :send-max-input "1234.50000000"})))
          [_ _ max-modal] (first (funding-actions/set-funding-amount-to-max state))]
      (is (= 1234.5 (amounts/parse-input-amount (:amount-input max-modal))) locale))))

(deftest set-funding-amount-to-max-ignores-localized-send-max-text-test
  (let [state (-> (base-state "de-DE")
                  (assoc-in [:funding-ui :modal]
                            (merge (funding-actions/default-funding-modal-state)
                                   {:open? true
                                    :mode :send
                                    :send-max-amount 1234.5
                                    :send-max-input "1.234,50000000"})))
        [_ _ max-modal] (first (funding-actions/set-funding-amount-to-max state))]
    (is (= 1234.5 (amounts/parse-input-amount (:amount-input max-modal))))))

(deftest send-action-context-max-input-is-canonical-text-test
  (let [context (balances-shared/send-action-context {:coin "HYPE"
                                                      :available-balance "1234.5"
                                                      :amount-decimals 8})]
    (is (= "1234.50000000" (:max-input context)))
    (is (= 1234.5 (amounts/parse-input-amount (:max-input context))))))

(deftest transfer-max-and-percent-fills-preview-the-same-amount-in-de-de-test
  (let [state (assoc-in (base-state "de-DE")
                        [:funding-ui :modal]
                        (merge (funding-actions/default-funding-modal-state)
                               {:open? true :mode :transfer :to-perp? true}))
        [_ _ max-modal] (first (funding-actions/set-funding-amount-to-max state))
        [_ _ half-modal] (first (funding-actions/set-funding-transfer-amount-percent state 50))
        max-preview (policy/transfer-preview state max-modal)
        half-preview (policy/transfer-preview state half-modal)]
    (is (:ok? max-preview))
    (is (= "1234.5" (get-in max-preview [:request :action :amount])))
    (is (:ok? half-preview))
    (is (= "617.25" (get-in half-preview [:request :action :amount])))))
