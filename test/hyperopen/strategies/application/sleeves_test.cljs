(ns hyperopen.strategies.application.sleeves-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.actions-test :as at]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.fixtures :as fx]))

(deftest new-sleeve-test
  (let [sleeve (sleeves/new-sleeve fx/document nil 5)]
    (is (s/valid? ::contracts/sleeve sleeve))
    (is (= "sleeve-weekend-reversal-5" (:id sleeve)))
    (is (= "" (get-in sleeve [:account :address])))
    (is (= fx/default-parameters (:parameters sleeve)))))

(deftest coerce-parameter-test
  (let [params (:parameters fx/document)]
    (is (= {:value 2.5} (sleeves/coerce-parameter (:leverage params) " 2.5 ")))
    (is (contains? (sleeves/coerce-parameter (:leverage params) "2.5x") :error))
    (is (contains? (sleeves/coerce-parameter (:leverage params) "") :error))
    (is (= {:value false} (sleeves/coerce-parameter (:include-isolated? params) "False")))
    (is (= {:value true} (sleeves/coerce-parameter (:include-isolated? params) true)))
    (is (contains? (sleeves/coerce-parameter (:include-isolated? params) "yes") :error))
    (is (= {:value ["xyz:NVDA" "BTC"]} (sleeves/coerce-parameter (:universe-coins params) "xyz:nvda,,  btc xyz:NVDA")))
    (is (contains? (sleeves/coerce-parameter (:universe-coins params) " , ") :error))))

(deftest account-options-test
  (let [state (assoc-in (at/base-state) [:account-context :subaccounts :rows]
                        [{:sub-account-user at/sub-address :name "Zeta"}
                         {:sub-account-user "0x4444444444444444444444444444444444444444" :name "alpha"}
                         {:sub-account-user "not-an-address" :name "Bad"}])]
    (is (= ["Main account" "alpha" "Zeta"] (mapv :label (sleeves/sleeve-account-options state))))
    (is (= :main (:kind (first (sleeves/sleeve-account-options state)))))
    (is (= [] (sleeves/sleeve-account-options (assoc state :wallet nil))))))

(deftest exposure-test
  (let [sleeve (-> (sleeves/new-sleeve fx/document "0xabc" 1)
                   (assoc :allocated-usd 10000)
                   (assoc-in [:parameters :leverage] 2))]
    (is (= 10000 (sleeves/effective-equity sleeve)))
    (is (= 20000 (sleeves/gross-usd sleeve)))
    (is (sleeves/can-arm? sleeve))
    (testing "a paper sleeve arms without an address; a live one does not"
      (is (sleeves/can-arm? (assoc-in sleeve [:account :address] "")))
      (is (not (sleeves/can-arm? (-> sleeve (assoc :mode :live) (assoc-in [:account :address] ""))))))
    (testing "no capital cannot arm"
      (is (not (sleeves/can-arm? (assoc sleeve :allocated-usd 0)))))))
