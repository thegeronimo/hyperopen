(ns hyperopen.portfolio.optimizer.application.universe-candidates-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.universe-candidates :as universe-candidates]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe-view-model]
            [hyperopen.portfolio.optimizer.coercion :as coercion]))

(defn- address-from-int
  [n]
  (str "0x" (.padStart (.toString n 16) 40 "0")))

(def ^:private cache-names
  ["Alpha" "Beta" "Gamma" "alpha" "Delta Yield"])

(def ^:private cache-tvls
  [0 5 10 250.5 1000000])

(def ^:private cache-row-gen
  (gen/fmap (fn [[name tvl relationship]]
              {:name name
               :tvl tvl
               :relationship {:type relationship}})
            (gen/tuple (gen/elements (into [nil ""] cache-names))
                       (gen/elements cache-tvls)
                       (gen/elements [:normal :parent :child]))))

(def ^:private initial-rows-gen
  (gen/bind
   (gen/vector-distinct (gen/choose 1 200) {:min-elements 1 :max-elements 5})
   (fn [address-numbers]
     (gen/fmap (fn [[rows forced-normal-row]]
                 (assoc (mapv (fn [address-number row]
                                (assoc row :vault-address (address-from-int address-number)))
                              address-numbers
                              rows)
                        0
                        (assoc forced-normal-row
                               :vault-address (address-from-int (first address-numbers))
                               :relationship {:type :normal})))
               (gen/tuple (gen/vector cache-row-gen (count address-numbers))
                          cache-row-gen)))))

(defn- pick-different
  [options current]
  (let [choices (vec (remove #(= % current) options))]
    (gen/elements choices)))

(defn- listed-row-indexes
  [rows]
  (vec (keep-indexed (fn [idx row]
                       (when (not= :child (get-in row [:relationship :type])) idx))
                     rows)))

(defn- single-field-edit-gen
  [rows]
  (let [listed (listed-row-indexes rows)
        kinds (if (seq listed) [:name :tvl :address :relationship] [:relationship])]
    (gen/bind
     (gen/elements kinds)
     (fn [kind]
       (case kind
         :name
         (gen/bind (gen/elements listed)
                   (fn [idx]
                     (gen/fmap #(assoc-in rows [idx :name] %)
                               (pick-different cache-names
                                               (coercion/non-blank-text (get-in rows [idx :name]))))))

         :tvl
         (gen/bind (gen/elements listed)
                   (fn [idx]
                     (gen/fmap #(assoc-in rows [idx :tvl] %)
                               (pick-different cache-tvls (get-in rows [idx :tvl])))))

         :address
         (gen/bind (gen/elements listed)
                   (fn [idx]
                     (gen/fmap #(assoc-in rows [idx :vault-address] (address-from-int %))
                               (gen/choose 1000 2000))))

         :relationship
         (gen/bind (gen/choose 0 (dec (count rows)))
                   (fn [idx]
                     (gen/return
                      (update-in rows [idx :relationship :type]
                                 #(if (= :child %) :normal :child))))))))))

(defn- edit-chain-gen
  [rows remaining]
  (if (zero? remaining)
    (gen/return [rows])
    (gen/bind (single-field-edit-gen rows)
              (fn [edited]
                (gen/fmap #(into [rows] %)
                          (edit-chain-gen edited (dec remaining)))))))

(def ^:private row-versions-gen
  (gen/bind (gen/tuple initial-rows-gen (gen/choose 1 4))
            (fn [[rows edits]]
              (edit-chain-gen rows edits))))

(defn- signature-equal-copy
  [rows]
  (mapv #(assoc % :unrelated-field 1) rows))

(defn- call-sequence
  [versions]
  (vec (concat (mapcat (fn [rows] [[:fresh rows]
                                   [:same rows]
                                   [:copy (signature-equal-copy rows)]])
                       versions)
               [[:fresh (first versions)]])))

(deftest cached-vault-candidate-pool-matches-uncached-pool-after-any-single-field-edit-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [versions row-versions-gen]
                  (let [cache (atom nil)]
                    (every? (fn [[_ rows]]
                              (= (universe-candidates/vault-candidate-pool rows)
                                 (universe-candidates/cached-vault-candidate-pool cache rows)))
                            (call-sequence versions)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest cached-vault-candidate-pool-reuses-candidates-for-identical-or-signature-equal-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [versions row-versions-gen]
                  (let [cache (atom nil)]
                    (loop [calls (call-sequence versions)
                           previous nil]
                      (if-let [[kind rows] (first calls)]
                        (let [current (universe-candidates/cached-vault-candidate-pool cache rows)]
                          (if (or (= :fresh kind) (identical? previous current))
                            (recur (rest calls) current)
                            false))
                        true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest candidate-markets-with-vault-cache-equals-uncached-results-after-any-single-field-edit-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [versions row-versions-gen
                               query (gen/elements ["" "alpha" "beta" "yield" "0x"])]
                  (let [cache (atom nil)]
                    (every? (fn [[_ rows]]
                              (let [state {:asset-selector {:markets []}
                                           :vaults {:merged-index-rows rows}}]
                                (= (universe-candidates/candidate-markets
                                    state [] query {:limit nil})
                                   (universe-candidates/candidate-markets
                                    state [] query {:vault-candidate-cache cache
                                                    :limit nil}))))
                            (call-sequence versions)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest candidate-markets-serves-cached-vault-candidates-for-signature-equal-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [rows initial-rows-gen]
                  (let [cache (atom nil)
                        seeded (universe-candidates/cached-vault-candidate-pool cache rows)
                        served (universe-candidates/candidate-markets
                                {:asset-selector {:markets []}
                                 :vaults {:merged-index-rows (signature-equal-copy rows)}}
                                []
                                ""
                                {:vault-candidate-cache cache
                                 :limit nil})
                        seeded-by-key (into {} (map (juxt :key identity)) seeded)]
                    (and (= (count seeded) (count served))
                         (every? #(identical? (get seeded-by-key (:key %)) %) served)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private selected-btc
  {:instrument-id "perp:BTC"
   :market-type :perp
   :coin "BTC"
   :symbol "BTC-USDC"
   :name "Bitcoin"})

(defn- section-model
  [rows query]
  (universe-view-model/universe-section-model
   {:asset-selector {:markets []}
    :vaults {:merged-index-rows rows}
    :portfolio-ui {:optimizer {:universe-search-query query}}}
   {:universe [selected-btc]}
   {}))

(deftest universe-section-lists-no-candidates-for-a-blank-query-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows initial-rows-gen
                               query (gen/elements [nil "" " " "   " "\t"])]
                  (let [model (section-model rows query)]
                    (and (seq (universe-candidates/candidate-markets
                               {:asset-selector {:markets []}
                                :vaults {:merged-index-rows rows}}
                               [selected-btc]
                               query))
                         (= [] (:markets model))
                         (= [] (:market-keys model))
                         (= [] (:candidate-rows model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest universe-section-lists-matching-candidates-for-a-non-blank-query-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows initial-rows-gen
                               query (gen/elements ["0x" "alpha" "vault" " beta "])]
                  (let [model (section-model rows query)
                        expected-keys (mapv :key (universe-candidates/candidate-markets
                                                  {:asset-selector {:markets []}
                                                   :vaults {:merged-index-rows rows}}
                                                  [selected-btc]
                                                  query))]
                    (and (= expected-keys (:market-keys model))
                         (= expected-keys (mapv :key (:markets model)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private query-gen
  (gen/elements ["hlp" "alpha" "yield"]))

(def ^:private name-suffix-gen
  (gen/elements ["Provider" "Rule" "Fund" "Core"]))

(defn- vault-name-gen
  [query]
  (gen/one-of [(gen/return query)
               (gen/return (str/upper-case query))
               (gen/fmap #(str query " " %) name-suffix-gen)
               (gen/fmap #(str "Hyperliquid " (str/upper-case query) " " %) name-suffix-gen)
               (gen/return "Unrelated Strategy")]))

(def ^:private tvl-gen
  (gen/one-of [(gen/return 0)
               (gen/choose 0 100)
               (gen/choose 1000000 400000000)]))

(def ^:private ordering-case-gen
  (gen/bind
   query-gen
   (fn [query]
     (gen/bind
      (gen/vector-distinct (gen/choose 1 5000) {:min-elements 2 :max-elements 8})
      (fn [address-numbers]
        (gen/fmap (fn [attributes]
                    {:query query
                     :rows (mapv (fn [address-number [name tvl]]
                                   {:vault-address (address-from-int address-number)
                                    :name name
                                    :tvl tvl
                                    :relationship {:type :normal}})
                                 address-numbers
                                 attributes)})
                  (gen/vector (gen/tuple (vault-name-gen query) tvl-gen)
                              (count address-numbers))))))))

(defn- reference-vault-order
  [query rows]
  (->> rows
       (filter #(str/includes? (str/lower-case (:name %)) query))
       (sort-by (fn [row]
                  [(- (:tvl row))
                   (str/lower-case (:name row))
                   (:vault-address row)]))
       (mapv #(str "vault:" (:vault-address %)))))

(deftest vault-search-results-sort-by-tvl-regardless-of-exact-name-match-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [query rows]} ordering-case-gen]
                  (let [state {:asset-selector {:markets []}
                               :vaults {:merged-index-rows rows}}
                        candidates (universe-candidates/candidate-markets
                                    state
                                    []
                                    query
                                    {:limit nil})]
                    (= (reference-vault-order query rows)
                       (mapv :key candidates)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
