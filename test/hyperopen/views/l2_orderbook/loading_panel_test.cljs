(ns hyperopen.views.l2-orderbook.loading-panel-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.l2-orderbook-view :as view]))

(def ^:private loading-state
  {:coin "AAVE"
   :market {:market-type :perp :base "AAVE" :quote "USDC" :szDecimals 2 :mark 89.4}
   :loading true
   :orderbook-ui {:size-unit :base
                  :size-unit-dropdown-visible? false
                  :price-aggregation-dropdown-visible? true
                  :price-aggregation-by-coin {"AAVE" :sf2}
                  :active-tab :orderbook}})

(defn- loading-panel
  [state]
  (hiccup/find-by-data-role (view/l2-orderbook-view state) "orderbook-loading"))

(deftest the-grouping-control-stays-while-the-book-loads-test
  (testing "the selected step and every other grouping stay on screen"
    (let [panel (loading-panel loading-state)
          texts (set (hiccup/collect-strings panel))]
      (is (some? panel))
      (is (every? texts ["1" "0.1" "0.01" "0.001"]))
      (is (some? (hiccup/find-first-node
                  panel
                  #(= [[:actions/toggle-orderbook-price-aggregation-dropdown]]
                      (get-in (second %) [:on :click])))))))
  (testing "before the market's price is known there is no step to name"
    (is (nil? (loading-panel (update loading-state :market dissoc :mark))))
    (is (nil? (loading-panel (assoc loading-state :market nil))))))
