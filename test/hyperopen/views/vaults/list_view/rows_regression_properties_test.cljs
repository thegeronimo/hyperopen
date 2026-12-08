(ns hyperopen.views.vaults.list-view.rows-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.vaults.list-view.rows :as rows]))

(def ^:private address-gen
  (gen/one-of [(gen/fmap #(str "0x" (apply str %))
                         (gen/vector (gen/elements (vec "0123456789abcdef")) 40))
               (gen/fmap #(str "v" %) gen/string-alphanumeric)]))

(def ^:private row-gen
  (gen/let [address address-gen
            name gen/string-alphanumeric
            apr (gen/one-of [(gen/return nil) (gen/double* {:infinite? false :NaN? false})])
            tvl (gen/one-of [(gen/return nil) (gen/double* {:infinite? false :NaN? false})])
            age (gen/one-of [(gen/return nil) gen/nat])
            closed? gen/boolean]
    {:vault-address address
     :name name
     :leader "0x1111111111111111111111111111111111111111"
     :apr apr
     :tvl tvl
     :your-deposit 0
     :age-days age
     :is-closed? closed?}))

(defn- nodes
  [tree]
  (tree-seq coll? seq tree))

(defn- anchors
  [tree]
  (filter #(and (vector? %) (= :a (first %)) (map? (second %))) (nodes tree)))

(defn- navigate-clicks
  [tree]
  (filter (fn [node]
            (and (vector? node)
                 (map? (second node))
                 (some #(and (vector? %) (= :actions/navigate (first %)))
                       (get-in (second node) [:on :click]))))
          (nodes tree)))

(deftest desktop-vault-row-navigates-through-a-real-link-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [row row-gen]
                  (let [tree (rows/vault-row {} row)
                        links (filter #(= "vault-row-link" (:data-role (second %))) (anchors tree))
                        address (:vault-address row)]
                    (and (= 1 (count links))
                         (str/ends-with? (:href (second (first links))) (str "/vaults/" address))
                         (empty? (navigate-clicks tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mobile-vault-card-is-a-real-link-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [row row-gen]
                  (let [tree (rows/mobile-vault-card {} row)
                        address (:vault-address row)]
                    (and (= :a (first tree))
                         (= "vault-mobile-card" (:data-role (second tree)))
                         (str/ends-with? (:href (second tree)) (str "/vaults/" address))
                         (empty? (navigate-clicks tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
