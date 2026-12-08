(ns hyperopen.portfolio.optimizer.application.history-merge-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-merge :as history-merge]
            [hyperopen.portfolio.optimizer.application.history-workflow :as workflow]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.history :as history-adapter]))

(def ^:private id-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:HYPE" "perp:POL" "perp:STRK" "perp:XRP" "perp:KAS"])

(def ^:private calendar-gen
  (gen/fmap (fn [days] (mapv #(* 1000 %) (sort days)))
            (gen/set (gen/choose 1 12) {:min-elements 2 :max-elements 8})))

(def ^:private warning-gen
  (gen/let [code (gen/elements [:stale-history :proxy-validation-failed :missing-candle-history])
            id (gen/elements id-pool)]
    {:code code :instrument-id id}))

(defn- trailing-return-calendars
  [common-calendar]
  [common-calendar (vec (rest common-calendar))])

(def ^:private calendars-gen
  (gen/fmap trailing-return-calendars calendar-gen))

(defn- api-v2-response-gen
  [ids response-calendars-gen]
  (gen/let [[common-calendar return-calendar] response-calendars-gen
            tag (gen/elements ["a" "b" "c"])
            warnings (gen/vector warning-gen 0 3)
            returns (gen/vector (gen/double* {:min -0.05 :max 0.05 :NaN? false :infinite? false}) 12)]
    {:status (keyword (str "status-" tag))
     :dataset-version (str "dv-" tag)
     :common-calendar common-calendar
     :return-calendar return-calendar
     :series-by-instrument (into {}
                                 (map (fn [id]
                                        [id {:instrument-id (str "hl:" id)
                                             :tag tag
                                             :points (mapv (fn [t] {:time-ms t :close 1}) common-calendar)}]))
                                 ids)
     :aligned-returns-by-instrument (into {}
                                          (map (fn [id]
                                                 [id {:instrument-id (str "hl:" id)
                                                      :tag tag
                                                      :returns (vec (take (count return-calendar) returns))}]))
                                          ids)
     :warnings warnings}))

(def ^:private delta-scenario-gen
  (gen/let [ids (gen/shuffle id-pool)
            existing-count (gen/choose 2 5)
            kept-count (gen/choose 0 (dec existing-count))
            new-count (gen/choose 0 2)
            existing-calendar calendar-gen
            incoming-calendar-kind (gen/elements [:same :same-common-shorter-return
                                                  :earlier-common-same-return :independent])
            existing (api-v2-response-gen (take existing-count ids)
                                          (gen/return (trailing-return-calendars existing-calendar)))
            incoming (api-v2-response-gen (concat (take kept-count ids)
                                                  (take (if (and (zero? kept-count) (zero? new-count)) 1 new-count)
                                                        (drop existing-count ids)))
                                          (let [[common returns] (trailing-return-calendars existing-calendar)]
                                            (case incoming-calendar-kind
                                              :same (gen/return [common returns])
                                              :same-common-shorter-return (gen/return [common (vec (rest returns))])
                                              :earlier-common-same-return (gen/return [(into [(- (first common) 500)] common)
                                                                                      returns])
                                              :independent calendars-gen)))]
    {:existing existing
     :incoming incoming}))

(def ^:private full-refresh-scenario-gen
  (gen/let [ids (gen/shuffle id-pool)
            existing-count (gen/choose 1 4)
            extra-count (gen/choose 0 2)
            existing (api-v2-response-gen (take existing-count ids) calendars-gen)
            incoming (api-v2-response-gen (take (+ existing-count extra-count) ids) calendars-gen)]
    {:existing existing
     :incoming incoming}))

(defn- merged-api-v2
  [existing incoming]
  (:api-v2-history
   (history-merge/merge-history-bundle {:api-v2-history existing}
                                       {:api-v2-history incoming}
                                       5000)))

(deftest delta-merge-keeps-cached-calendars-and-never-mixes-aligned-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [existing incoming]} delta-scenario-gen]
                  (let [merged (merged-api-v2 existing incoming)
                        calendars-match? (and (= (:common-calendar existing) (:common-calendar incoming))
                                              (= (:return-calendar existing) (:return-calendar incoming)))]
                    (and (= (:common-calendar existing) (:common-calendar merged))
                         (= (:return-calendar existing) (:return-calendar merged))
                         (= (:status existing) (:status merged))
                         (= (:dataset-version existing) (:dataset-version merged))
                         (= (merge (:series-by-instrument existing) (:series-by-instrument incoming))
                            (:series-by-instrument merged))
                         (= (if calendars-match?
                              (merge (:aligned-returns-by-instrument existing)
                                     (:aligned-returns-by-instrument incoming))
                              (:aligned-returns-by-instrument existing))
                            (:aligned-returns-by-instrument merged))
                         (= (into (vec (:warnings existing)) (:warnings incoming))
                            (:warnings merged))
                         (set/subset? (set (keys (:series-by-instrument existing)))
                                      (set (keys (:series-by-instrument merged))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest full-refresh-replaces-cached-api-v2-history-wholesale-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [existing incoming]} full-refresh-scenario-gen]
                  (= (assoc incoming :warnings (into (vec (:warnings existing)) (:warnings incoming)))
                     (merged-api-v2 existing incoming))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- perp
  [id]
  {:instrument-id id :market-type :perp :coin (subs id 5)})

(def ^:private aligned-only-cache-states
  #{:aligned-empty-points :aligned-nil-point-returns})

(def ^:private prefetch-scenario-gen
  (gen/let [ids (gen/shuffle id-pool)
            universe-count (gen/choose 1 4)
            reference-count (gen/choose 0 2)
            cache-by-index (gen/vector (gen/frequency [[3 (gen/return :uncached)]
                                                       [4 (gen/return :point-returns)]
                                                       [1 (gen/return :aligned-empty-points)]
                                                       [1 (gen/return :aligned-nil-point-returns)]
                                                       [2 (gen/return :nil-point-returns-without-aligned)]])
                                       6)
            queued-count (gen/choose 1 3)
            queue-order (gen/shuffle (range 8))]
    (let [universe-ids (vec (take universe-count ids))
          reference-ids (vec (take reference-count (drop universe-count ids)))
          member-ids (into universe-ids reference-ids)
          outside-ids (drop (count member-ids) ids)
          cache-by-id (zipmap member-ids cache-by-index)
          uncached-ids (filter #(= :uncached (cache-by-id %)) member-ids)
          queue-pool (vec (distinct (concat uncached-ids outside-ids member-ids)))
          queued (take queued-count queue-pool)]
      {:universe-ids universe-ids
       :reference-ids reference-ids
       :cache-by-id cache-by-id
       :queued-ids (vec (sort-by #(nth queue-order (.indexOf queue-pool %)) queued))})))

(def ^:private finite-return-points
  [{:time-ms 1000 :close 1 :return nil}
   {:time-ms 2000 :close 1.01 :return 0.01}])

(def ^:private nil-return-points
  [{:time-ms 1000 :close 1 :return nil}
   {:time-ms 2000 :close 1.01 :return nil}])

(defn- cached-series
  [id cache-state]
  (when-let [points (case cache-state
                      :point-returns finite-return-points
                      :aligned-empty-points []
                      :aligned-nil-point-returns nil-return-points
                      :nil-point-returns-without-aligned nil-return-points
                      nil)]
    {:instrument-id (str "hl:" id)
     :lineage-kind :native
     :points points}))

(defn- cached-aligned-returns
  [id cache-state]
  (case cache-state
    (:point-returns :aligned-empty-points :aligned-nil-point-returns)
    {:instrument-id (str "hl:" id) :returns [0.01]}

    :nil-point-returns-without-aligned
    {:instrument-id (str "hl:" id) :returns []}

    nil))

(defn- prefetch-state
  [{:keys [universe-ids reference-ids cache-by-id queued-ids]}]
  {:portfolio
   {:optimizer
    {:draft {:universe (mapv perp universe-ids)
             :proxy-reference-instruments (mapv perp reference-ids)}
     :history-data
     {:api-v2-history
      {:status :partial
       :series-by-instrument (into {}
                                   (keep (fn [[id cache-state]]
                                           (when-let [series (cached-series id cache-state)]
                                             [id series])))
                                   cache-by-id)
       :aligned-returns-by-instrument (into {}
                                            (keep (fn [[id cache-state]]
                                                    (when-let [row (cached-aligned-returns id cache-state)]
                                                      [id row])))
                                            cache-by-id)}}
     :history-prefetch {:queue (mapv perp queued-ids)
                        :active-instrument-id nil
                        :by-instrument-id (into {}
                                                (map (fn [id] [id {:status :queued}]))
                                                queued-ids)}
     :runtime {:as-of-ms 3000 :stale-after-ms 60000}}}})

(deftest selection-prefetch-fetches-only-the-queued-delta-unless-a-member-is-aligned-only-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [universe-ids reference-ids cache-by-id queued-ids] :as scenario}
                               prefetch-scenario-gen]
                  (let [started (workflow/begin-selection-prefetch
                                 {:state (prefetch-state scenario)
                                  :opts {:source :selection-prefetch :queue? true :merge? true}
                                  :now-ms 2000})
                        command (first (:commands started))
                        requested-ids (mapv :instrument-id (get-in command [:request :universe]))
                        aligned-only? (some aligned-only-cache-states (vals cache-by-id))]
                    (and (= queued-ids (:instrument-ids command))
                         (= (if aligned-only?
                              (into universe-ids reference-ids)
                              queued-ids)
                            requested-ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private holdings-scenario-gen
  (gen/let [selected (gen/set (gen/elements id-pool))
            current (gen/set (gen/elements id-pool))]
    {:selected selected :current current}))

(deftest current-portfolio-history-fetched-only-for-uncovered-holdings-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [selected current]} holdings-scenario-gen]
                  (let [uncovered (remove selected current)]
                    (= (boolean (seq uncovered))
                       (boolean (#'history-adapter/current-history-needed?
                                 (mapv perp selected)
                                 (mapv perp current)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
