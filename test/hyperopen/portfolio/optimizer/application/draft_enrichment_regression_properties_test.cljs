(ns hyperopen.portfolio.optimizer.application.draft-enrichment-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.draft-enrichment :as draft-enrichment]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]))

(def ^:private coin-pool
  ["BTC" "ETH" "SOL" "HYPE" "STRK" "ARB" "DOGE"])

(defn- perp-instrument
  [coin]
  {:instrument-id (str "perp:" coin)
   :market-type :perp
   :coin coin
   :name (str coin " Perp")})

(def ^:private instrument-split-gen
  (gen/fmap (fn [[shuffled universe-count reference-count]]
              (let [universe-coins (take universe-count shuffled)
                    reference-coins (take reference-count (drop universe-count shuffled))]
                {:universe (mapv perp-instrument universe-coins)
                 :proxy-reference-instruments (mapv perp-instrument reference-coins)}))
            (gen/tuple (gen/shuffle coin-pool)
                       (gen/choose 1 4)
                       (gen/choose 0 3))))

(def ^:private backend-id-gen
  (gen/fmap (fn [[prefix suffix]] (str prefix suffix))
            (gen/tuple (gen/elements ["hl:perp:" "hl:hip3:" "backend:"])
                       (gen/elements coin-pool))))

(def ^:private backend-instrument-gen
  (gen/hash-map :instrument-kind (gen/elements [:hl-perp :hip3-perp :proxy])
                :display-symbol (gen/elements coin-pool)))

(defn- discovery-gen
  [local-ids]
  (gen/let [covered (gen/fmap (fn [flags]
                                (vec (keep (fn [[local-id keep?]] (when keep? local-id))
                                           (map vector local-ids flags))))
                              (gen/vector gen/boolean (count local-ids)))
            backend-ids (gen/vector backend-id-gen (count covered))
            described (gen/vector gen/boolean (count covered))
            backend-instruments (gen/vector backend-instrument-gen (count covered))]
    (let [mapping (zipmap covered backend-ids)]
      {:backend-id-by-local-id mapping
       :instruments-by-backend-id (into {}
                                        (keep (fn [[backend-id described? instrument]]
                                                (when described? [backend-id instrument])))
                                        (map vector backend-ids described backend-instruments))})))

(def ^:private draft-extras-gen
  (gen/hash-map :objective (gen/elements [{:kind :minimum-variance} {:kind :max-sharpe}])
                :return-model (gen/elements [{:kind :historical-mean} {:kind :black-litterman :views []}])
                :risk-model (gen/elements [{:kind :diagonal-shrink} {:kind :sample-covariance}])
                :constraints (gen/hash-map :long-only? gen/boolean)))

(def ^:private draft-and-discovery-gen
  (gen/let [instruments instrument-split-gen
            extras draft-extras-gen]
    (let [draft (merge extras instruments)
          local-ids (mapv :instrument-id (concat (:universe draft)
                                                 (:proxy-reference-instruments draft)))]
      (gen/fmap (fn [discovery] {:draft draft :discovery discovery})
                (discovery-gen local-ids)))))

(defn- optimizer-state
  [draft discovery]
  {:portfolio
   {:optimizer
    {:draft draft
     :history-discovery discovery
     :runtime {:as-of-ms 2500
               :stale-after-ms 5000
               :funding-periods-per-year 1095}}}})

(def ^:private instrument-collection-keys
  [:universe :proxy-reference-instruments])

(defn- optimizer-history-key?
  [k]
  (= "optimizer-history" (namespace k)))

(defn- strip-history-identity
  [instrument]
  (into {} (remove (comp optimizer-history-key? key)) instrument))

(defn- carries-discovery-backend-id?
  [discovery instrument]
  (= (get-in discovery [:backend-id-by-local-id (:instrument-id instrument)])
     (:optimizer-history/instrument-id instrument)))

(defn- all-enriched-instruments
  [draft]
  (mapcat #(get draft %) instrument-collection-keys))

(deftest enriched-draft-instruments-carry-discovery-backend-ids-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [draft discovery]} draft-and-discovery-gen]
                  (let [enriched (draft-enrichment/enrich-draft-instruments
                                  (optimizer-state draft discovery)
                                  draft)]
                    (every? (partial carries-discovery-backend-id? discovery)
                            (all-enriched-instruments enriched)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest enrichment-only-adds-history-identity-keys-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [draft discovery]} draft-and-discovery-gen]
                  (let [enriched (draft-enrichment/enrich-draft-instruments
                                  (optimizer-state draft discovery)
                                  draft)]
                    (and (= (apply dissoc draft instrument-collection-keys)
                            (apply dissoc enriched instrument-collection-keys))
                         (every? (fn [k]
                                   (= (get draft k)
                                      (some->> (get enriched k) (mapv strip-history-identity))))
                                 instrument-collection-keys)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest enrichment-is-idempotent-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [draft discovery]} draft-and-discovery-gen]
                  (let [state (optimizer-state draft discovery)
                        once (draft-enrichment/enrich-draft-instruments state draft)
                        twice (draft-enrichment/enrich-draft-instruments state once)]
                    (= once twice))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest enrichment-without-discovery-returns-the-draft-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [draft]} draft-and-discovery-gen
                               discovery (gen/elements [nil {} {:backend-id-by-local-id {}}])]
                  (identical? draft
                              (draft-enrichment/enrich-draft-instruments
                               (optimizer-state draft discovery)
                               draft))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private interleaved-cases-gen
  (gen/let [shared draft-and-discovery-gen
            other draft-and-discovery-gen]
    (let [draft (:draft shared)
          local-ids (mapv :instrument-id (all-enriched-instruments draft))]
      (gen/fmap (fn [discoveries]
                  (into [shared other]
                        (map (fn [discovery] {:draft draft :discovery discovery}))
                        discoveries))
                (gen/vector (discovery-gen local-ids) 1 2)))))

(deftest interleaved-enrichment-never-serves-a-stale-memo-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [cases interleaved-cases-gen
                               order (gen/vector (gen/choose 0 3) 3 8)]
                  (every? (fn [i]
                            (let [{:keys [draft discovery]} (nth cases (mod i (count cases)))
                                  enriched (draft-enrichment/enrich-draft-instruments
                                            (optimizer-state draft discovery)
                                            draft)]
                              (and (every? (partial carries-discovery-backend-id? discovery)
                                           (all-enriched-instruments enriched))
                                   (= (mapv :instrument-id (all-enriched-instruments draft))
                                      (mapv :instrument-id (all-enriched-instruments enriched))))))
                          order)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest readiness-request-universe-carries-discovery-backend-ids-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [draft discovery]} draft-and-discovery-gen]
                  (let [request (#'setup-readiness/build-request
                                 (optimizer-state draft discovery)
                                 draft)
                        requested (:requested-universe request)]
                    (and (= (set (map :instrument-id (:universe draft)))
                            (set (map :instrument-id requested)))
                         (every? (partial carries-discovery-backend-id? discovery)
                                 requested)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
