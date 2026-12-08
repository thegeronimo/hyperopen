(ns hyperopen.views.portfolio.header-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity.funding-actions :as funding-actions]
            [hyperopen.views.portfolio.header :as header]))

(def ^:private funding-opener-roles
  ["portfolio-action-deposit"
   "portfolio-action-withdraw"
   "portfolio-action-perps-spot"
   "funding-action-deposit"
   "funding-action-withdraw"
   "funding-action-transfer"])

(def ^:private spectate-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private funding-state-gen
  (gen/let [focus-role (gen/one-of [(gen/return nil) (gen/elements funding-opener-roles)])
            token (gen/choose 0 50)
            spectate? gen/boolean]
    (cond-> {:funding-ui {:modal {:focus-return-data-role focus-role
                                  :focus-return-token token}}}
      spectate? (assoc :account-context {:spectate-mode {:active? true
                                                         :address spectate-address}}))))

(defn- funding-opener-buttons
  [view]
  (hiccup/find-all-nodes
   view
   (fn [node]
     (and (= :button (first node))
          (some-> (ffirst (get-in node [1 :on :click]))
                  name
                  (str/starts-with? "open-funding-"))))))

(defn- click-action
  [button]
  (first (get-in button [1 :on :click])))

(defn- opener-action-names-own-data-role?
  [button]
  (let [[action-id bounds role & more] (click-action button)]
    (and (empty? more)
         (= :event.currentTarget/bounds bounds)
         (string? role)
         (= role (get-in button [1 :data-role]))
         (str/starts-with? (name action-id) "open-funding-"))))

(deftest portfolio-header-funding-openers-pass-their-own-data-role-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [state funding-state-gen]
                  (let [buttons (funding-opener-buttons (header/header-actions state))]
                    (and (= 3 (count buttons))
                         (every? opener-action-names-own-data-role? buttons)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-header-funding-openers-never-pass-the-data-role-placeholder-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [state funding-state-gen]
                  (let [view (header/header-actions state)
                        actions (mapcat #(get-in % [1 :on :click])
                                        (hiccup/find-all-nodes view #(= :button (first %))))]
                    (not-any? #(some #{:event.currentTarget/data-role} %) actions))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-actions-view-openers-pass-their-own-data-role-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [state funding-state-gen
                               data-parity-id (gen/one-of [(gen/return nil) (gen/return "parity")])]
                  (let [view (funding-actions/funding-actions-view
                              state
                              (cond-> {} data-parity-id (assoc :data-parity-id data-parity-id)))
                        spectating? (true? (get-in state [:account-context :spectate-mode :active?]))]
                    (if spectating?
                      (nil? view)
                      (let [buttons (funding-opener-buttons view)]
                        (and (= 3 (count buttons))
                             (every? opener-action-names-own-data-role? buttons)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
