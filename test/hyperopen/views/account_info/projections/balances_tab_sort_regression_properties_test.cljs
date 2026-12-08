(ns hyperopen.views.account-info.projections.balances-tab-sort-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.tabs.balances :as balances-tab]))

(def ^:private numeric-columns
  {"Total Balance" :total-balance
   "Available Balance" :available-balance
   "USDC Value" :usdc-value})

(def ^:private sortable-column-names
  ["Coin" "Total Balance" "Available Balance" "USDC Value" "PNL (ROE %)"])

(def ^:private coin-pool
  ["QXAZ" "QXBZ" "QXCZ" "QXDZ" "QXEZ" "QXFZ" "QXGZ" "QXHZ"])

(def ^:private distinct-amounts-gen
  (gen/fmap (fn [amounts] (mapv #(+ 2 %) amounts))
            (gen/vector-distinct (gen/choose 0 900000)
                                 {:num-elements (count coin-pool)})))

(def ^:private balance-rows-gen
  (gen/let [row-count (gen/choose 2 (count coin-pool))
            coins (gen/shuffle coin-pool)
            totals distinct-amounts-gen
            availables distinct-amounts-gen
            values distinct-amounts-gen]
    (mapv (fn [idx]
            (let [coin (nth coins idx)]
              {:key (str "spot-" coin)
               :coin coin
               :total-balance (nth totals idx)
               :available-balance (nth availables idx)
               :usdc-value (nth values idx)}))
          (range row-count))))

(def ^:private direction-gen
  (gen/elements [:asc :desc]))

(defn- hiccup-nodes
  [hiccup]
  (tree-seq sequential? seq hiccup))

(defn- node-with-data-role
  [hiccup data-role]
  (first (filter (fn [node]
                   (and (vector? node)
                        (map? (second node))
                        (= data-role (:data-role (second node)))))
                 (hiccup-nodes hiccup))))

(defn- rendered-coin
  [row-node]
  (let [texts (set (filter string? (hiccup-nodes row-node)))]
    (first (filter texts coin-pool))))

(defn- rendered-coin-order
  [hiccup data-role]
  (->> (node-with-data-role hiccup data-role)
       (drop 2)
       (mapv rendered-coin)))

(defn- expected-coin-order
  [rows column direction]
  (let [ascending (mapv :coin (sort-by (get numeric-columns column) < rows))]
    (if (= :desc direction)
      (vec (reverse ascending))
      ascending)))

(defn- click-actions
  [hiccup]
  (->> (hiccup-nodes hiccup)
       (filter map?)
       (keep (fn [attrs] (get-in attrs [:on :click])))
       vec))

(deftest balances-tab-renders-rows-in-sort-state-order-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [rows balance-rows-gen
                               column (gen/elements (vec (keys numeric-columns)))
                               direction direction-gen]
                  (let [hiccup (balances-tab/balances-tab-content
                                rows
                                false
                                {:column column :direction direction})
                        expected (expected-coin-order rows column direction)]
                    (and (= expected
                            (rendered-coin-order hiccup "account-tab-rows-viewport"))
                         (= expected
                            (rendered-coin-order hiccup "balances-mobile-cards-viewport"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest balances-header-clicks-dispatch-sort-balances-for-each-column-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [active-column (gen/elements (conj sortable-column-names nil))
                               direction direction-gen
                               read-only? gen/boolean]
                  (= (mapv (fn [column] [[:actions/sort-balances column]])
                           sortable-column-names)
                     (click-actions
                      (balances-tab/balance-table-header
                       {:column active-column :direction direction}
                       read-only?
                       [])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
