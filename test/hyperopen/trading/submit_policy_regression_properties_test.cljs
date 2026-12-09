(ns hyperopen.trading.submit-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.state.trading :as trading]
            [hyperopen.trading.submit-policy :as submit-policy]))

(def ^:private blank-price-gen
  (gen/elements [{:text "" :value nil}
                 {:text "   " :value nil}
                 {:text nil :value nil}]))

(def ^:private unreadable-price-gen
  (gen/elements [{:text "abc" :value nil}
                 {:text "." :value nil}
                 {:text "¢" :value nil}]))

(def ^:private numeric-price-gen
  (gen/fmap (fn [milli]
              (let [value (/ milli 1000)]
                {:text (str value) :value value}))
            (gen/one-of [(gen/choose 1 999)
                         (gen/choose -2000 3000)])))

(def ^:private boundary-price-gen
  (gen/elements [{:text "0" :value 0}
                 {:text "1" :value 1}
                 {:text "1.0" :value 1}
                 {:text "0.0" :value 0}
                 {:text "1.2" :value 1.2}
                 {:text "-0.3" :value -0.3}]))

(def ^:private price-case-gen
  (gen/frequency [[2 blank-price-gen]
                  [1 unreadable-price-gen]
                  [2 boundary-price-gen]
                  [5 numeric-price-gen]]))

(defn- whole-shares-gen
  [upper]
  (gen/fmap (fn [n] {:text (str n) :value n}) (gen/choose 1 upper)))

(def ^:private size-case-gen
  (gen/frequency [[4 (whole-shares-gen 300)]
                  [1 (whole-shares-gen 3000)]
                  [1 (gen/fmap (fn [n] {:text (str (+ n 0.5)) :value (+ n 0.5)}) (gen/choose 0 50))]
                  [1 (gen/return {:text "" :value nil})]]))

(def ^:private mostly-false-gen
  (gen/frequency [[3 (gen/return false)]
                  [1 (gen/return true)]]))

(def ^:private book-side-gen
  (gen/one-of [(gen/return [])
               (gen/fmap (fn [milli] [{:px (str (/ milli 1000)) :sz "500"}])
                         (gen/choose 1 999))]))

(def ^:private balance-gen
  (gen/let [usdc-total (gen/choose 0 300)
            usdc-hold (gen/choose 0 100)
            shares-total (gen/choose 0 300)
            shares-hold (gen/choose 0 100)
            include-usdc? gen/boolean
            include-shares? gen/boolean]
    (cond-> []
      include-usdc? (conj {:coin "USDC" :total (str usdc-total) :hold (str usdc-hold)})
      include-shares? (conj {:coin "+1610" :total (str shares-total) :hold (str shares-hold)}))))

(def ^:private outcome-order-case-gen
  (gen/let [market-type (gen/frequency [[6 (gen/elements ["outcome" :outcome "Outcome"])]
                                        [1 (gen/elements [:perp :spot])]])
            account-mode (gen/elements [:classic :unified])
            order-type (gen/elements [:limit :market])
            side (gen/elements [:buy :sell])
            price price-case-gen
            size size-case-gen
            bids book-side-gen
            asks book-side-gen
            balances balance-gen
            confirmation-required? mostly-false-gen
            stale-confirmed? gen/boolean
            market-orders-off? mostly-false-gen]
    {:market-type market-type
     :account-mode account-mode
     :order-type order-type
     :side side
     :price price
     :size size
     :bids bids
     :asks asks
     :balances balances
     :confirmation-required? confirmation-required?
     :stale-confirmed? stale-confirmed?
     :market-orders-off? market-orders-off?}))

(defn- case-context
  [{:keys [market-type account-mode bids asks balances]}]
  {:active-asset "#1610"
   :market {:coin "#1610" :market-type market-type :szDecimals 0}
   :orderbook {:bids bids :asks asks}
   :account {:mode account-mode}
   :spot {:clearinghouse-state {:balances balances}}})

(defn- case-form
  [{:keys [order-type side price size stale-confirmed?]}]
  {:type order-type
   :side side
   :price (:text price)
   :size (:text size)
   :tif :gtc
   :outcome-stale-confirmed? stale-confirmed?})

(defn- balance-available
  [balances coin]
  (if-let [{:keys [total hold]} (some #(when (= coin (:coin %)) %) balances)]
    (max 0 (- (js/parseFloat total) (js/parseFloat hold)))
    0))

(defn- book-price
  [levels]
  (some-> (first levels) :px js/parseFloat))

(defn- expected-outcome-message
  [{:keys [market-type account-mode order-type side price size asks balances
           confirmation-required? stale-confirmed? market-orders-off?]}]
  (let [outcome? (contains? #{"outcome" :outcome "Outcome"} market-type)
        limit? (= :limit order-type)
        price* (:value price)
        size* (:value size)
        sized? (and (number? size*) (pos? size*))
        reference (if limit? price* (when (= :buy side) (book-price asks)))]
    (when outcome?
      (cond
        (and limit? (nil? price*)) "Enter a limit price"
        (and limit? (not (and (> price* 0) (< price* 1)))) "Limit price must be between 0¢ and 100¢"
        (and (= :market order-type) market-orders-off?) "Market orders are off for this side; set a limit price"
        (and confirmation-required? (not stale-confirmed?)) "Confirm that these prices may be stale"
        (and sized? (not (integer? size*))) "Outcome orders are whole shares"
        (and (= :sell side) sized? (> size* (balance-available balances "+1610"))) "You hold fewer shares than that"
        (and (= :buy side) sized? (seq balances) (= :classic account-mode) (number? reference)
             (> (* size* reference) (balance-available balances "USDC"))) "Not enough USDC for this order"
        :else nil))))

(deftest outcome-order-message-matches-ordered-reference-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [order-case outcome-order-case-gen]
                  (= (expected-outcome-message order-case)
                     (submit-policy/outcome-order-message
                      (case-context order-case)
                      (case-form order-case)
                      {:confirmation-required? (:confirmation-required? order-case)
                       :market-orders-off? (:market-orders-off? order-case)}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- submit-result
  [order-case mode]
  (submit-policy/submit-policy
   {:trading-context (case-context order-case)
    :outcome-confirmation-required? (:confirmation-required? order-case)
    :outcome-market-orders-off? (:market-orders-off? order-case)
    :identity {}
    :spectate-mode-message nil
    :request-builder (fn [form] {:prepared form})}
   (case-form order-case)
   {:mode mode :agent-ready? true}))

(deftest submit-policy-refuses-outcome-orders-the-reference-model-refuses-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [order-case outcome-order-case-gen
                               mode (gen/elements [:view :submit])]
                  (let [expected (expected-outcome-message order-case)
                        {:keys [reason disabled? error-message]} (submit-result order-case mode)]
                    (if expected
                      (and (= :outcome-order-blocked reason)
                           (true? disabled?)
                           (= expected error-message))
                      (not= :outcome-order-blocked reason)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest outcome-limit-price-is-never-filled-in-for-the-trader-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [order-case (gen/fmap #(assoc % :market-type "outcome" :order-type :limit)
                                                    outcome-order-case-gen)
                               bid (gen/choose 1 499)
                               ask (gen/choose 500 999)]
                  (let [order-case* (assoc order-case
                                           :bids [{:px (str (/ bid 1000)) :sz "500"}]
                                           :asks [{:px (str (/ ask 1000)) :sz "500"}])
                        prepared (submit-policy/prepare-order-form-for-submit
                                  (case-context order-case*)
                                  (case-form order-case*))]
                    (= (get-in order-case* [:price :text])
                       (get-in prepared [:form :price])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private yes-side
  {:side-index 0 :coin "#1610" :asset-id 100001610 :mark "0.62" :mid "0.62" :bid "0.61" :ask "0.63"})

(def ^:private no-side
  {:side-index 1 :coin "#1611" :asset-id 100001611 :mark "0.38" :mid "0.38"})

(defn- outcome-ticket-state
  [form]
  {:active-asset "#1610"
   :active-market {:key "question:16"
                   :coin "#1610"
                   :market-type :outcome
                   :outcome-shape :pick-one
                   :asset-id 100001610
                   :szDecimals 0
                   :outcome-option-id 161
                   :outcome-sides [yes-side no-side]
                   :question-options [{:outcome-id 161 :label "A" :sides [yes-side no-side]}
                                      {:outcome-id 162 :label "B"
                                       :sides [{:side-index 0 :coin "#1620" :asset-id 100001620
                                                :mark "0.3" :mid "0.3" :bid "0.29" :ask "0.31"}
                                               {:side-index 1 :coin "#1621" :asset-id 100001621}]}]}
   :orderbooks {"#1610" {:bids [{:px "0.40" :sz "500"}] :asks [{:px "0.42" :sz "500"}]}}
   :spot {:clearinghouse-state {:balances [{:coin "USDC" :total "1000" :hold "0"}
                                           {:coin "+1610" :total "100" :hold "0"}]}}
   :order-form (merge (trading/default-order-form) form)
   :order-form-ui (merge (trading/default-order-form-ui) {:entry-mode :limit})
   :order-form-runtime (trading/default-order-form-runtime)})

(deftest outcome-ticket-submits-only-at-a-typed-price-inside-zero-and-one-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [price price-case-gen
                               shares (gen/choose 1 100)]
                  (let [state (outcome-ticket-state {:side :buy :type :limit
                                                     :price (:text price) :size (str shares)})
                        {:keys [reason form]} (trading/submit-policy
                                                       state
                                                       (trading/order-form-draft state)
                                                       {:mode :submit :agent-ready? true})
                        value (:value price)
                        inside? (and (number? value) (< 0 value 1))]
                    (and (= (str (or (:text price) "")) (str (or (:price form) "")))
                         (if inside?
                           (nil? reason)
                           (= :outcome-order-blocked reason))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
