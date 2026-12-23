(ns hyperopen.vaults.benchmark-market-list-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.vaults.actions :as actions]))

(defn- open-search
  [phase open?]
  (actions/set-vault-detail-returns-benchmark-suggestions-open
   {:vaults {:merged-index-rows [{:vault-address "0xabc"}]}
    :asset-selector {:phase phase}}
   open?))

(defn- show-search
  [open?]
  [:effects/save [:vaults-ui :detail-returns-benchmark-suggestions-open?] open?])

(deftest opening-the-benchmark-search-loads-the-markets-it-offers-test
  (testing "stocks and spot are offered as benchmarks, not only the startup list"
    (is (= [(show-search true)
            [:effects/fetch-asset-selector-markets {:phase :full}]]
           (open-search :bootstrap true))))
  (testing "nothing more is asked for once the full list is there, or on closing"
    (is (= [(show-search true)] (open-search :full true)))
    (is (= [(show-search false)] (open-search :bootstrap false)))))
