(ns hyperopen.views.account-equity-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.trade.order-form-view :as order-form-view]
            [hyperopen.views.trade.order-form.test-support :as order-form-support]))

(def ^:private spectated-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private money-gen
  (gen/fmap (fn [cents] (str (/ cents 100.0)))
            (gen/choose 0 100000000)))

(def ^:private mode-gen
  (gen/elements [:classic :unified]))

(def ^:private account-gen
  (gen/hash-map :mode mode-gen
                :equity money-gen
                :ntl money-gen
                :maintenance money-gen
                :usdc-total money-gen
                :with-webdata? gen/boolean
                :with-named-dex? gen/boolean))

(defn- clearinghouse-state
  [{:keys [equity ntl maintenance]}]
  {:marginSummary {:accountValue equity
                   :totalNtlPos ntl
                   :totalRawUsd equity
                   :totalMarginUsed "0.0"}
   :crossMarginSummary {:accountValue equity
                        :totalNtlPos ntl
                        :totalRawUsd equity
                        :totalMarginUsed "0.0"}
   :crossMaintenanceMarginUsed maintenance
   :assetPositions []})

(defn- account-state
  [{:keys [mode usdc-total with-webdata? with-named-dex?] :as account} spectate?]
  (cond-> {:account {:mode mode}
           :webdata2 (if with-webdata?
                       {:clearinghouseState (clearinghouse-state account)}
                       {})
           :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}]
                         :universe []}
                  :clearinghouse-state {:balances [{:coin "USDC"
                                                    :token 0
                                                    :hold "0.0"
                                                    :total usdc-total
                                                    :entryNtl "0"}]}}
           :asset-selector {:market-by-key {"perp:xyz:AAA" {:market-type :perp
                                                            :dex "xyz"
                                                            :coin "xyz:AAA"
                                                            :base "AAA"
                                                            :quote "USDC"}}}
           :perp-dex-clearinghouse (if with-named-dex?
                                     {"xyz" (clearinghouse-state account)}
                                     {})}
    spectate? (assoc :account-context {:spectate-mode {:active? true
                                                       :address spectated-address}})))

(defn- all-nodes
  [tree]
  (hiccup/find-all-nodes tree (constantly true)))

(defn- funding-data-roles
  [tree]
  (->> (all-nodes tree)
       (keep #(:data-role (hiccup/node-attrs %)))
       (filter #(str/starts-with? (str %) "funding-action-"))
       vec))

(defn- funding-click-actions
  [tree]
  (->> (all-nodes tree)
       (keep #(ffirst (get-in (hiccup/node-attrs %) [:on :click])))
       (filter #(and (keyword? %)
                     (str/starts-with? (name %) "open-funding-")))
       vec))

(defn- funding-parity-sections
  [tree]
  (->> (all-nodes tree)
       (filter #(= "funding-actions-section"
                   (:data-parity-id (hiccup/node-attrs %))))
       vec))

(defn- rendered
  [account spectate?]
  (view/reset-account-equity-metrics-cache!)
  (let [tree (view/account-equity-view (account-state account spectate?))]
    (view/reset-account-equity-metrics-cache!)
    tree))

(deftest spectating-hides-every-funding-action-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [account account-gen]
                  (let [tree (rendered account true)]
                    (and (empty? (funding-data-roles tree))
                         (empty? (funding-click-actions tree))
                         (empty? (funding-parity-sections tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest owner-view-shows-deposit-transfer-and-withdraw-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [account account-gen]
                  (let [tree (rendered account false)]
                    (and (= #{"funding-action-deposit"
                              "funding-action-transfer"
                              "funding-action-withdraw"}
                            (set (funding-data-roles tree)))
                         (= #{"open-funding-deposit-modal"
                              "open-funding-transfer-modal"
                              "open-funding-withdraw-modal"}
                            (set (map name (funding-click-actions tree))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spectating-keeps-the-account-summary-rendered-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [account account-gen]
                  (let [texts (set (hiccup/collect-strings (rendered account true)))]
                    (if (= :unified (:mode account))
                      (contains? texts "Unified Account Summary")
                      (contains? texts "Total Account Value")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private order-form-gen
  (gen/hash-map :type (gen/elements [:limit :market])
                :size (gen/elements ["" "1" "0.5" "25"])
                :price (gen/elements ["" "100" "99.5"])))

(defn- order-form-state
  [form spectate?]
  (cond-> (order-form-support/base-state form)
    spectate? (assoc :account-context {:spectate-mode {:active? true
                                                       :address spectated-address}})))

(defn- submit-buttons
  [tree]
  (hiccup/find-all-nodes
   tree
   (fn [node]
     (and (= :button (first node))
          (= :actions/submit-order
             (ffirst (get-in (hiccup/node-attrs node) [:on :click])))))))

(deftest spectating-removes-the-order-submit-button-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [form order-form-gen]
                  (let [spectating (order-form-view/order-form-view (order-form-state form true))
                        owning (order-form-view/order-form-view (order-form-state form false))]
                    (and (empty? (submit-buttons spectating))
                         (boolean (seq (submit-buttons owning)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
