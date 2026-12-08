(ns hyperopen.startup.route-refresh-send-tokens-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.domain.spot-tokens :as spot-tokens]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.test-support.node-env]
            [hyperopen.views.subaccounts-view :as subaccounts-view]
            [hyperopen.views.subaccounts-view.management :as management-view]
            [hyperopen.views.subaccounts-view.transfer-dropdowns :as transfer-dropdowns]))

(def ^:private address
  "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private owner-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private show-zero-path
  [:account-context :subaccounts :show-zero-balances?])

(def ^:private available-gen
  (gen/one-of [(gen/return nil)
               (gen/return 0)
               (gen/return 0.0)
               (gen/fmap - (gen/double* {:min 0.001 :max 1000 :NaN? false :infinite? false}))
               (gen/double* {:min 0.001 :max 1000 :NaN? false :infinite? false})]))

(defn- asset-row
  [index available unresolved?]
  {:symbol (str "S" index)
   :token (str "S" index ":0x" index)
   :unresolved? unresolved?
   :available available
   :available-display (str "D" index)})

(def ^:private transfer-assets-gen
  (gen/fmap (fn [rows]
              (vec (map-indexed (fn [i [available unresolved?]]
                                  (asset-row i available unresolved?))
                                rows)))
            (gen/vector (gen/tuple available-gen
                                   (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]]))
                        0 7)))

(defn- selection-gen
  [assets]
  (gen/one-of (cond-> [(gen/return nil) (gen/return "NOPE")]
                (seq assets) (conj (gen/elements (mapv :token assets))
                                   (gen/elements (mapv :symbol assets))))))

(def ^:private dialog-gen
  (gen/let [assets transfer-assets-gen
            selected (selection-gen assets)
            show-zero? gen/boolean]
    {:assets assets :selected selected :show-zero? show-zero?}))

(defn- sendable-row?
  [asset]
  (let [available (:available asset)]
    (and (number? available) (pos? available))))

(defn- expected-offered-rows
  [assets show-zero?]
  (let [sendable (filterv sendable-row? assets)]
    (cond show-zero? assets
          (seq sendable) sendable
          :else assets)))

(defn- expected-selection
  [offered selected]
  (or (some #(when (= selected (:token %)) %) offered)
      (some #(when (and (some? selected) (= selected (:symbol %))) %) offered)
      (first offered)
      {:symbol "USDC" :token "USDC" :available-display "--"}))

(defn- subaccounts-form
  [{:keys [selected show-zero?]}]
  {:transfer-token selected
   :transfer-token-menu-open? true
   :show-zero-balances? show-zero?
   :transfer-direction :deposit
   :transfer-account :spot})

(defn- offered-option-tokens
  [node]
  (let [prefix (str "subaccounts-transfer-token-option-" address "-")]
    (->> (hiccup/find-all-nodes node #(str/starts-with? (str (get-in % [1 :data-role])) prefix))
         (mapv #(subs (get-in % [1 :data-role]) (count prefix))))))

(defn- render-popover
  [{:keys [assets] :as dialog}]
  (#'management-view/transfer-popover {:address address
                                       :subaccount-name "Desk"
                                       :subaccounts (subaccounts-form dialog)
                                       :deposit-max "11"
                                       :withdraw-max "22"
                                       :transfer-assets assets
                                       :unified-account? false}))

(deftest token-dropdown-offers-only-sendable-rows-unless-asked-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [assets show-zero?] :as dialog} dialog-gen]
                  (let [node (transfer-dropdowns/token-dropdown {:address address
                                                                 :subaccounts (subaccounts-form dialog)
                                                                 :transfer-assets assets})]
                    (= (mapv :token (expected-offered-rows assets show-zero?))
                       (offered-option-tokens node)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest send-tokens-dialog-describes-the-token-the-dropdown-shows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [assets show-zero? selected] :as dialog} dialog-gen]
                  (let [node (render-popover dialog)
                        offered (expected-offered-rows assets show-zero?)
                        chosen (expected-selection offered selected)
                        button (hiccup/find-by-data-role node (str "subaccounts-transfer-token-" address))
                        max-node (hiccup/find-by-data-role node (str "subaccounts-transfer-max-" address))
                        send (hiccup/find-by-data-role node (str "subaccounts-transfer-submit-" address))]
                    (and (= (mapv :token offered) (offered-option-tokens node))
                         (= [(:symbol chosen)] (hiccup/collect-strings button))
                         (= [(str "MAX: " (:available-display chosen) " " (:symbol chosen))]
                            (hiccup/collect-strings max-node))
                         (= (or (true? (:unresolved? chosen)) (not (sendable-row? chosen)))
                            (get-in send [1 :disabled]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest zero-balance-toggle-appears-exactly-when-it-changes-the-list-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [assets show-zero?] :as dialog} dialog-gen]
                  (let [node (render-popover dialog)
                        hidden (- (count assets) (count (expected-offered-rows assets false)))
                        checkbox (hiccup/find-by-data-role node (str "subaccounts-transfer-show-zero-" address))
                        label (hiccup/find-by-data-role node (str "subaccounts-transfer-show-zero-label-" address))]
                    (if (or show-zero? (pos? hidden))
                      (and (some? checkbox)
                           (= show-zero? (get-in checkbox [1 :checked]))
                           (= [[:actions/set-subaccount-form-field :show-zero-balances? (not show-zero?)]]
                              (get-in checkbox [1 :on :change]))
                           (= (if (and (not show-zero?) (pos? hidden))
                                [(str "Show " hidden " zero-balance token" (when (> hidden 1) "s"))]
                                ["Show zero-balance tokens"])
                              (hiccup/collect-strings label)))
                      (nil? checkbox)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private meta-token-names
  ["HYPE" "USDH" "KHYPE" "MEOW" "USDC"])

(def ^:private spot-meta-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [names]
                           {:tokens (vec (map-indexed (fn [i token-name]
                                                        {:name token-name :index (+ 100 i) :tokenId (str "0x" i)})
                                                      (distinct names)))})
                         (gen/vector (gen/elements meta-token-names) 0 5))]))

(def ^:private balance-gen
  (gen/let [coin (gen/one-of [(gen/elements (conj meta-token-names "PURR"))
                              (gen/fmap #(str "o" %) (gen/choose 1 999))])
            raw-token (gen/one-of [(gen/return nil) (gen/choose 0 120)])
            total (gen/elements ["0.0" "1.5" "101.2" "0.0042"])]
    (cond-> {:coin coin :total total :hold "0.0"}
      (some? raw-token) (assoc :token raw-token))))

(defn- nameable-without-token?
  [spot-meta coin]
  (or (= "USDC" coin)
      (contains? (set (map :name (:tokens spot-meta))) coin)))

(defn- expected-listed-coins
  [spot-meta balances]
  (mapv :coin (filter (fn [{:keys [coin token]}]
                        (or (some? token) (nameable-without-token? spot-meta coin)))
                      balances)))

(deftest send-tokens-lists-only-rows-that-are-spot-tokens-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spot-meta spot-meta-gen
                               balances (gen/vector balance-gen 0 7)]
                  (let [state {:spot {:meta spot-meta}}
                        rows (#'subaccounts-view/spot-transfer-assets state {:balances balances})
                        expected (expected-listed-coins spot-meta balances)
                        raw-token-by-coin (group-by :coin balances)]
                    (if (seq expected)
                      (and (= expected (mapv :symbol rows))
                           (every? (fn [row]
                                     (or (not (:unresolved? row))
                                         (some #(some? (:token %)) (get raw-token-by-coin (:symbol row)))))
                                   rows))
                      (= [{:symbol "USDC"
                           :token (spot-tokens/usdc-wire-token-id state)
                           :available 0
                           :available-display "0"}]
                         (vec rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private show-zero-field-gen
  (gen/elements [:show-zero-balances? :show-zero-balances "showZeroBalances?" "showZeroBalances"
                 "show_zero_balances?" "show_zero_balances" "SHOW-ZERO-BALANCES?" "show zero balances"]))

(def ^:private toggle-value-gen
  (gen/elements [true false nil "true" "TRUE" "True" "false" "False" "yes" "1" 1 0 ""]))

(defn- requested-show-zero?
  [value]
  (or (true? value)
      (= "true" (str/lower-case (str value)))))

(deftest show-zero-balances-field-always-stores-a-boolean-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [field show-zero-field-gen
                               value toggle-value-gen
                               menu-open? gen/boolean]
                  (= [[:effects/save-many [[show-zero-path (requested-show-zero? value)]
                                           [[:account-context :subaccounts :error] nil]]]]
                     (subaccounts-actions/set-subaccount-form-field
                      {:account-context {:subaccounts {:transfer-token-menu-open? menu-open?}}}
                      field
                      value))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest subaccounts-route-entry-starts-with-zero-balances-hidden-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [connected? gen/boolean
                               previous (gen/elements [nil true false "true"])
                               route (gen/elements ["/subAccounts" "/subAccounts/" "/subAccounts?x=1"])]
                  (let [state (cond-> {:account-context {:subaccounts {:status :idle
                                                                       :show-zero-balances? previous}}}
                                connected? (assoc :wallet {:address owner-address}))
                        saves (some (fn [[effect values]]
                                      (when (= :effects/save-many effect) values))
                                    (subaccounts-actions/load-subaccounts-route state route))]
                    (some #{[show-zero-path false]} saves))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
