(ns hyperopen.portfolio.optimizer.application.request-builder-reference-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.application.assumption-library :as assumption-library]
            [hyperopen.portfolio.optimizer.application.history-workflow :as history-workflow]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.defaults :as defaults]))

(def ^:private coins
  ["BTC" "ETH" "SOL" "HYPE" "DOGE" "AVAX"])

(def ^:private pool-ids
  (mapv #(str "perp:" %) coins))

(defn- perp-instrument
  [instrument-id]
  {:instrument-id instrument-id
   :market-type :perp
   :coin (subs instrument-id 5)})

(defn- candles
  [coin-index]
  (mapv (fn [day]
          {:time (* 1000 (inc day))
           :close (str (+ 10 coin-index (* (inc coin-index) (mod (* day 7) 5))))})
        (range 6)))

(def ^:private history-data
  {:candle-history-by-coin (into {}
                                 (map-indexed (fn [idx coin] [coin (candles idx)]))
                                 coins)
   :funding-history-by-coin {}})

(def ^:private universe-ids-gen
  (gen/fmap (comp vec distinct)
            (gen/vector (gen/elements pool-ids) 1 5)))

(def ^:private universe-and-refs-gen
  (gen/let [universe-ids universe-ids-gen
            ref-ids (gen/fmap (comp vec distinct)
                              (gen/vector (gen/elements pool-ids) 0 6))]
    {:universe-ids universe-ids
     :ref-ids ref-ids}))

(defn- request-for
  [universe-ids ref-ids]
  (request-builder/build-engine-request
   {:draft (assoc (defaults/default-draft)
                  :id "draft-reference-property"
                  :universe (mapv perp-instrument universe-ids)
                  :proxy-reference-instruments (mapv perp-instrument ref-ids))
    :history-data history-data
    :market-cap-by-coin {}
    :as-of-ms 7000}))

(defn- ids-of
  [instruments]
  (mapv :instrument-id instruments))

(deftest build-engine-request-ignores-references-that-are-universe-members-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [universe-ids ref-ids]} universe-and-refs-gen]
                  (let [universe-set (set universe-ids)
                        outside-ref-ids (filterv #(not (contains? universe-set %)) ref-ids)
                        with-stale (request-for universe-ids ref-ids)
                        without-stale (request-for universe-ids outside-ref-ids)]
                    (and (= universe-ids (ids-of (:universe with-stale)))
                         (= (ids-of (:universe without-stale))
                            (ids-of (:universe with-stale)))
                         (= (ids-of (get-in without-stale [:history :eligible-instruments]))
                            (ids-of (get-in with-stale [:history :eligible-instruments])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hydrate-scenario-gen
  (gen/let [universe-ids universe-ids-gen
            assumed-flags (gen/vector gen/boolean (count universe-ids))
            existing-ref-ids (gen/fmap (comp vec distinct)
                                       (gen/vector (gen/elements pool-ids) 0 6))
            entry-ref-ids (gen/vector (gen/fmap (comp vec distinct)
                                                (gen/vector (gen/elements pool-ids) 0 3))
                                      (count universe-ids))]
    (let [assumed-ids (set (keep (fn [[idx id assumed?]]
                                   (when (and assumed? (pos? idx)) id))
                                 (map vector (range) universe-ids assumed-flags)))]
      {:universe-ids universe-ids
       :assumptions (into {}
                          (map (fn [id] [id {:behavior :conservative}]))
                          assumed-ids)
       :entries (into {}
                      (map (fn [id refs]
                             [id {:instrument-id id
                                  :entry {:behavior :conservative :source id}
                                  :reference-instruments (mapv perp-instrument refs)}])
                           universe-ids
                           entry-ref-ids))
       :existing-ref-ids existing-ref-ids})))

(deftest hydrate-assumptions-never-carries-universe-members-as-references-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [universe-ids assumptions entries existing-ref-ids]} hydrate-scenario-gen]
                  (let [universe-set (set universe-ids)
                        hydrated (assumption-library/hydrate-assumptions
                                  {:assumptions assumptions
                                   :universe (mapv perp-instrument universe-ids)
                                   :entries entries
                                   :reference-instruments (mapv perp-instrument existing-ref-ids)})
                        out-ids (ids-of (:reference-instruments hydrated))]
                    (and (some? hydrated)
                         (not-any? universe-set out-ids)
                         (= out-ids (vec (sort (distinct out-ids))))
                         (every? (set out-ids)
                                 (remove universe-set existing-ref-ids))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest history-request-fetches-each-universe-and-reference-instrument-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [universe-ids ref-ids]} universe-and-refs-gen]
                  (let [state {:portfolio
                               {:optimizer
                                {:draft {:universe (mapv perp-instrument universe-ids)
                                         :proxy-reference-instruments (mapv perp-instrument ref-ids)}
                                 :runtime {:as-of-ms 3000
                                           :stale-after-ms 60000}}}}
                        universe-set (set universe-ids)
                        request-ids (ids-of (:universe (history-workflow/history-request state {})))]
                    (and (= request-ids (vec (distinct request-ids)))
                         (= request-ids
                            (into universe-ids (remove universe-set) ref-ids))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- proxy-entry
  [proxy-ids]
  {:behavior :proxy
   :expected-return 0
   :volatility 0.8
   :max-weight 0.05
   :proxy {:instrument-ids proxy-ids
           :relationship-strength :medium}})

(def ^:private assumption-edit-scenario-gen
  (gen/let [universe-ids universe-ids-gen
            proxied-flags (gen/vector gen/boolean (count universe-ids))
            proxy-baskets (gen/vector (gen/fmap (comp vec distinct)
                                                (gen/vector (gen/elements pool-ids) 0 3))
                                      (count universe-ids))
            stale-ref-ids (gen/fmap (comp vec distinct)
                                    (gen/vector (gen/elements pool-ids) 0 6))
            edit (gen/elements [:expected-return :volatility :max-weight
                                :relationship-strength :apply])
            edit-text (gen/elements ["5" "12.5" "40"])]
    (let [proxied (keep (fn [[idx id proxied? basket]]
                          (when (or (zero? idx) proxied?)
                            [id (proxy-entry (vec (remove #{id} basket)))]))
                        (map vector (range) universe-ids proxied-flags proxy-baskets))]
      {:universe-ids universe-ids
       :assumptions (into {} proxied)
       :target (first universe-ids)
       :stale-ref-ids stale-ref-ids
       :edit edit
       :edit-text edit-text})))

(defn- run-assumption-edit
  [state target edit edit-text]
  (case edit
    :expected-return
    (draft-actions/set-portfolio-optimizer-history-assumption-expected-return state target edit-text)

    :volatility
    (draft-actions/set-portfolio-optimizer-history-assumption-expected-volatility state target edit-text)

    :max-weight
    (draft-actions/set-portfolio-optimizer-history-assumption-max-weight-cap state target edit-text)

    :relationship-strength
    (draft-actions/set-portfolio-optimizer-history-assumption-relationship-strength state target :high)

    :apply
    (draft-actions/apply-portfolio-optimizer-history-assumption state target)))

(defn- saved-value
  [effects path]
  (some (fn [effect]
          (when (= :effects/save-many (first effect))
            (some (fn [[saved-path value]]
                    (when (= path saved-path) [value]))
                  (second effect))))
        effects))

(defn- referenced-proxy-ids
  [assumptions]
  (into #{}
        (mapcat (fn [[_ entry]]
                  (when (= :proxy (:behavior entry))
                    (get-in entry [:proxy :instrument-ids]))))
        assumptions))

(deftest history-assumption-edits-reconcile-stale-reference-instruments-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [universe-ids assumptions target stale-ref-ids edit edit-text]}
                               assumption-edit-scenario-gen]
                  (let [state {:portfolio
                               {:optimizer
                                {:draft {:universe (mapv perp-instrument universe-ids)
                                         :history-assumptions assumptions
                                         :proxy-reference-instruments (mapv perp-instrument
                                                                            stale-ref-ids)}}}}
                        effects (run-assumption-edit state target edit edit-text)
                        [saved-assumptions] (saved-value effects contracts/draft-history-assumptions-path)
                        effective-refs (if-let [[refs] (saved-value effects
                                                                    contracts/draft-proxy-reference-instruments-path)]
                                         refs
                                         (mapv perp-instrument stale-ref-ids))
                        effective-ids (ids-of effective-refs)
                        referenced (referenced-proxy-ids saved-assumptions)
                        universe-set (set universe-ids)]
                    (and (map? saved-assumptions)
                         (not-any? universe-set effective-ids)
                         (every? referenced effective-ids)
                         (= (set effective-ids)
                            (set (filter (set stale-ref-ids)
                                         (remove universe-set referenced))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
