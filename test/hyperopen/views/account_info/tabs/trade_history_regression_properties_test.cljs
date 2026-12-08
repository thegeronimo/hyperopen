(ns hyperopen.views.account-info.tabs.trade-history-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.tabs.trade-history :as trade-history]))

(def ^:private explorer-base
  "https://app.hyperliquid.xyz/explorer/tx/")

(def ^:private hex-chars
  (vec "0123456789abcdefABCDEF"))

(def ^:private valid-hash-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements hex-chars) 64)))

(defn- drop-prefix
  [h]
  (subs h 2))

(def ^:private invalid-hash-gen
  (gen/one-of
   [(gen/fmap (fn [[h n]] (subs h 0 (- (count h) n)))
              (gen/tuple valid-hash-gen (gen/choose 1 64)))
    (gen/fmap (fn [[h extra]] (str h extra))
              (gen/tuple valid-hash-gen (gen/elements ["a" "0" "ab" "f00"])))
    (gen/fmap (fn [[h idx]] (str (subs h 0 (+ 2 idx)) "g" (subs h (+ 3 idx))))
              (gen/tuple valid-hash-gen (gen/choose 0 63)))
    (gen/fmap drop-prefix valid-hash-gen)
    (gen/fmap #(str "1x" (drop-prefix %)) valid-hash-gen)
    (gen/return "0x123")
    (gen/return "0x")
    gen/string-alphanumeric
    (gen/elements ["" "   " "\t"])]))

(def ^:private hash-key-gen
  (gen/elements [:hash :txHash :tx-hash]))

(defn- explorer-url
  [row]
  (@#'trade-history/trade-history-explorer-tx-url row))

(defn- time-node
  [row]
  (@#'trade-history/trade-history-time-node row))

(defn- anchor-nodes
  [tree]
  (->> (tree-seq #(or (vector? %) (seq? %)) seq tree)
       (filter #(and (vector? %) (= :a (first %))))))

(deftest explorer-url-is-built-only-for-well-formed-transaction-hashes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [h valid-hash-gen
                               k hash-key-gen]
                  (= (str explorer-base h) (explorer-url {k h}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest explorer-url-is-absent-for-malformed-transaction-hashes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [h invalid-hash-gen
                               k hash-key-gen]
                  (nil? (explorer-url {k h}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest explorer-url-prefers-hash-then-tx-hash-keys-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [a valid-hash-gen
                               b valid-hash-gen
                               c valid-hash-gen]
                  (and (= (str explorer-base a) (explorer-url {:hash a :txHash b :tx-hash c}))
                       (= (str explorer-base b) (explorer-url {:txHash b :tx-hash c}))
                       (= (str explorer-base c) (explorer-url {:tx-hash c})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest time-cell-links-to-explorer-only-for-well-formed-hashes-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [h (gen/one-of [valid-hash-gen invalid-hash-gen])
                               k hash-key-gen
                               time-ms (gen/choose 1700000000000 1700009999999)]
                  (let [row {k h :time time-ms}
                        url (explorer-url row)
                        anchors (anchor-nodes (time-node row))]
                    (if url
                      (and (= 1 (count anchors))
                           (= url (:href (second (first anchors)))))
                      (empty? anchors)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest time-cell-without-valid-hash-has-no-explorer-url-in-visible-text-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [h invalid-hash-gen]
                  (not-any? #(and (string? %) (str/includes? % explorer-base))
                            (tree-seq #(or (vector? %) (seq? %)) seq
                                      (time-node {:hash h :time 1700000000000})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private direction-intent-gen
  (gen/elements [["Open Long" "text-success"]
                 ["Close Short" "text-success"]
                 ["Buy" "text-success"]
                 ["Open Short" "text-error"]
                 ["Close Long" "text-error"]
                 ["Sell" "text-error"]]))

(defn- class-set
  [node]
  (when (and (vector? node) (map? (second node)))
    (let [class-value (:class (second node))]
      (if (sequential? class-value) (set class-value) #{}))))

(deftest direction-and-coin-cells-are-coloured-by-action-intent-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[label expected-class] direction-intent-gen
                               side (gen/elements ["B" "A" "S" nil])]
                  (let [row (cond-> {:coin "BTC" :dir label :time 1700000000000}
                              side (assoc :side side))
                        direction-tree (@#'trade-history/trade-history-direction-node row {})
                        coin-tree (@#'trade-history/trade-history-coin-node row {})
                        coin-label-classes (->> (tree-seq #(or (vector? %) (seq? %)) seq coin-tree)
                                                (keep class-set)
                                                (filter #(contains? % "whitespace-nowrap"))
                                                first)]
                    (and (contains? (class-set direction-tree) expected-class)
                         (contains? coin-label-classes expected-class)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
