(ns hyperopen.vaults.application.route-loading-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.vaults.details :as details]
            [hyperopen.vaults.application.route-loading :as route-loading]))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-char-gen 40)))

(def ^:private upper-flags-gen
  (gen/vector gen/boolean 40))

(defn- mix-case
  [address flags]
  (str "0x"
       (apply str
              (map (fn [c flag?] (if flag? (str/upper-case c) c))
                   (subs address 2)
                   flags))))

(def ^:private scenario-gen
  (gen/let [vault-address address-gen
            flags upper-flags-gen
            distractors (gen/one-of [(gen/return []) (gen/vector address-gen 1 4)])
            row-present? gen/boolean
            index-loading? gen/boolean
            summaries-loading? gen/boolean
            suggestions-open? gen/boolean
            wallet (gen/one-of [(gen/return nil) address-gen])]
    (let [distractor-rows (->> distractors
                               (remove #(= % vault-address))
                               (mapv (fn [a] {:vault-address a :name "other"})))
          rows (if row-present?
                 (conj distractor-rows {:vault-address (mix-case vault-address flags)
                                        :name "target"})
                 distractor-rows)]
      {:vault-address vault-address
       :row-present? row-present?
       :index-loading? index-loading?
       :summaries-loading? summaries-loading?
       :benchmark-metadata-needed? (and suggestions-open? (empty? rows))
       :state (cond-> {:vaults {:merged-index-rows rows
                                :loading {:index? index-loading?
                                          :summaries? summaries-loading?}}
                       :vaults-ui {:detail-returns-benchmark-suggestions-open? suggestions-open?}}
                wallet (assoc :wallet {:address wallet}))})))

(defn- expected-fetch-count
  [row-present? loading? benchmark-metadata-needed?]
  (cond
    row-present? 0
    benchmark-metadata-needed? 1
    loading? 0
    :else 1))

(defn- count-of
  [effects effect-id]
  (count (filter #(= effect-id (first %)) effects)))

(deftest detail-route-fetches-vault-metadata-iff-vault-row-missing-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [vault-address row-present? index-loading? summaries-loading?
                                       benchmark-metadata-needed? state]}
                               scenario-gen]
                  (let [effects (route-loading/load-vault-route
                                 state
                                 {:kind :detail :vault-address vault-address})
                        index-count (count-of effects :effects/api-fetch-vault-index-with-cache)
                        summaries-count (count-of effects :effects/api-fetch-vault-summaries)]
                    (and (= (expected-fetch-count row-present? index-loading? benchmark-metadata-needed?)
                            index-count)
                         (= (expected-fetch-count row-present? summaries-loading? benchmark-metadata-needed?)
                            summaries-count)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest detail-route-never-emits-an-effect-twice-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [vault-address state]} scenario-gen]
                  (let [effects (route-loading/load-vault-route
                                 state
                                 {:kind :detail :vault-address vault-address})]
                    (= (count effects) (count (distinct effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tvl-number-gen
  (gen/fmap #(/ % 100) (gen/choose -100000000 100000000)))

(deftest vault-details-normalizer-carries-parsed-tvl-and-raw-tvl-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [vault-address address-gen
                               n tvl-number-gen
                               shape (gen/elements [:number :string :padded-string])]
                  (let [raw (case shape
                              :number n
                              :string (str n)
                              :padded-string (str "  " n " "))
                        normalized (details/normalize-vault-details {:vaultAddress vault-address
                                                                     :name "Vault"
                                                                     :tvl raw})]
                    (and (= n (:tvl normalized))
                         (= raw (:tvl-raw normalized))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-details-normalizer-leaves-unparseable-tvl-unknown-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [vault-address address-gen
                               raw (gen/elements ["abc" "1.2.3" "NaN" "Infinity" :tvl {} ##Inf])]
                  (let [normalized (details/normalize-vault-details {:vaultAddress vault-address
                                                                     :tvl raw})]
                    (and (nil? (:tvl normalized))
                         (= raw (:tvl-raw normalized))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
