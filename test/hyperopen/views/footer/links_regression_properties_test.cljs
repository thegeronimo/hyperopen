(ns hyperopen.views.footer.links-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.footer.links :as links]
            [hyperopen.wallet.core :as wallet]))

(def ^:private label-gen
  (gen/not-empty gen/string-alphanumeric))

(def ^:private links-gen
  (gen/fmap (fn [labels]
              (vec (map-indexed (fn [i label]
                                  {:label (str label "-" i)
                                   :href (str "https://example.test/" i)})
                                labels)))
            (gen/vector label-gen 0 6)))

(def ^:private build-gen
  (gen/one-of [(gen/return nil)
               (gen/return {:sha "abcdef1234" :env "prod"})
               (gen/return {:sha "0123456" :env "staging"})]))

(def ^:private wallet-gen
  (gen/hash-map :connected? gen/boolean
                :connecting? gen/boolean
                :error (gen/one-of [(gen/return nil) label-gen])
                :address (gen/return "0x1234567890abcdef")
                :chain-id (gen/one-of [(gen/return nil) (gen/return "0x1")])))

(defn- nodes
  [tree]
  (tree-seq #(or (vector? %) (seq? %)) seq tree))

(defn- element-heads
  [tree]
  (keep #(when (vector? %) (first %)) (nodes tree)))

(defn- anchor-texts
  [tree]
  (->> (nodes tree)
       (filter #(and (vector? %) (= :a (first %))))
       (keep #(last %))
       (filter string?)))

(deftest footer-render-never-emits-fragment-tag-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ls links-gen
                               build build-gen]
                  (let [tree (links/render {:links ls :build build :now-ms 1000})]
                    (not-any? #(= :<> %) (element-heads tree)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest footer-render-shows-every-link-label-as-anchor-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ls links-gen]
                  (let [tree (links/render {:links ls :build nil :now-ms 1000})
                        texts (set (anchor-texts tree))]
                    (every? #(contains? texts (:label %)) ls))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest footer-render-splices-links-and-divider-into-utility-row-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ls links-gen]
                  (let [tree (links/render {:links ls :build nil :now-ms 1000})
                        children (drop 2 tree)
                        roles (keep #(when (vector? %) (:data-role (second %))) children)
                        has-links? (boolean (seq ls))]
                    (and (= :div (first tree))
                         (every? #(or (nil? %) (vector? %)) children)
                         (= has-links? (boolean (some #{"footer-text-links"} roles)))
                         (= has-links? (boolean (some #{"footer-links-divider"} roles)))
                         (some #{"footer-social-links"} roles)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest wallet-status-never-emits-fragment-tag-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [w wallet-gen]
                  (let [tree (wallet/wallet-status {:wallet w})]
                    (and (not-any? #(= :<> %) (element-heads tree))
                         (every? #(or (nil? %) (vector? %)) (rest tree))
                         (seq (rest tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
