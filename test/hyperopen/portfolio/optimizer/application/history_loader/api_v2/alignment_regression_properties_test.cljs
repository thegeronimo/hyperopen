(ns hyperopen.portfolio.optimizer.application.history-loader.api-v2.alignment-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2 :as api-v2]))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private d0
  (.getTime (js/Date. "2026-01-01T00:00:00.000Z")))

(defn- day
  [n]
  (+ d0 (* n day-ms)))

(def ^:private max-day
  30)

(def ^:private day-gen
  (gen/choose 0 max-day))

(defn- member-local-id
  [idx]
  (str "perp:M" idx))

(defn- member-backend-id
  [idx]
  (str "hl:perp:M" idx))

(defn- extra-backend-id
  [idx]
  (str "hl:perp:X" idx))

(defn- member-instrument
  [idx]
  {:instrument-id (member-local-id idx)
   :market-type :perp
   :coin (str "M" idx)
   :optimizer-history/instrument-id (member-backend-id idx)})

(defn- return-on-day
  [n]
  (/ (inc (mod n 7)) 1000))

(defn- api-points
  [{:keys [days first-return?]}]
  (vec (map-indexed (fn [idx n]
                      {:time_ms (day n)
                       :close (+ 100 n)
                       :return (when (or (pos? idx) first-return?)
                                 (return-on-day n))})
                    (sort days))))

(defn- api-series
  [backend-id spec]
  {:instrument_id backend-id
   :lineage_kind "native"
   :series_kind "market_price"
   :points (api-points spec)
   :funding {:status "available" :annualized_carry 0}
   :warnings []})

(defn- return-days
  [{:keys [days first-return?]}]
  (let [sorted-days (sort days)]
    (set (if first-return? sorted-days (rest sorted-days)))))

(defn- shared-calendar
  [specs]
  (vec (sort (apply set/intersection (map (comp set :days) specs)))))

(defn- shared-return-calendar
  [specs calendar-days]
  (let [return-sets (map return-days specs)]
    (filterv (fn [n] (every? #(contains? % n) return-sets)) calendar-days)))

(def ^:private member-specs-gen
  (gen/let [core (gen/set day-gen {:min-elements 2 :max-elements 8})
            member-count (gen/choose 2 3)
            extras (gen/vector (gen/set day-gen {:max-elements 12}) member-count)
            first-returns (gen/vector gen/boolean member-count)]
    (mapv (fn [extra first-return?]
            {:days (set/union core extra)
             :first-return? first-return?})
          extras
          first-returns)))

(def ^:private extra-specs-gen
  (gen/vector (gen/let [days (gen/set day-gen {:min-elements 1 :max-elements 12})
                        first-return? gen/boolean]
                {:days days
                 :first-return? first-return?})
              1
              2))

(defn- aligned-entry
  [backend-id return-calendar-days]
  {:instrument_id backend-id
   :returns (mapv return-on-day return-calendar-days)})

(defn- align-scenario
  [{:keys [members extras common-days return-days* aligned-returns?]}]
  (let [universe (mapv member-instrument (range (count members)))
        member-entries (map-indexed (fn [idx spec]
                                      [(member-backend-id idx) spec])
                                    members)
        extra-entries (map-indexed (fn [idx spec]
                                     [(extra-backend-id idx) spec])
                                   extras)
        all-entries (concat member-entries extra-entries)
        normalized (api-v2/normalize-history-bundle
                    {:universe universe}
                    {:contract_version "optimizer-history-api-v2"
                     :request_id "rid-alignment-properties"
                     :dataset_version "dv-alignment-properties"
                     :status "ok"
                     :common_calendar (mapv day common-days)
                     :return_calendar (mapv day return-days*)
                     :aligned_returns_by_instrument
                     (if aligned-returns?
                       (into {}
                             (map (fn [[backend-id _]]
                                    [backend-id (aligned-entry backend-id return-days*)]))
                             all-entries)
                       {})
                     :series_by_instrument
                     (into {}
                           (map (fn [[backend-id spec]]
                                  [backend-id (api-series backend-id spec)]))
                           all-entries)
                     :warnings []})]
    (api-v2/align-api-v2-history-inputs
     {:universe universe
      :api-v2-history normalized
      :min-observations 2})))

(defn- expected-member-window
  [members]
  (let [calendar-days (shared-calendar members)]
    {:calendar (mapv day calendar-days)
     :return-calendar (mapv day (shared-return-calendar members calendar-days))}))

(defn- extra-local-ids
  [extras]
  (set (map extra-backend-id (range (count extras)))))

(defn- members-only-result?
  [aligned members extras]
  (let [member-ids (mapv member-local-id (range (count members)))
        extra-ids (extra-local-ids extras)]
    (and (= member-ids (mapv :instrument-id (:eligible-instruments aligned)))
         (= (set member-ids) (set (keys (:return-series-by-instrument aligned))))
         (empty? (set/intersection extra-ids
                                   (set (keys (:return-series-by-instrument aligned)))))
         (empty? (set/intersection extra-ids
                                   (set (map :instrument-id (:eligible-instruments aligned))))))))

(defn- window-equals-member-window?
  [aligned members]
  (let [{:keys [calendar return-calendar]} (expected-member-window members)]
    (and (= calendar (:calendar aligned))
         (= return-calendar (:return-calendar aligned))
         (= (count return-calendar)
            (get-in aligned [:history-window :return-observations])))))

(def ^:private superset-backend-scenario-gen
  (gen/let [members member-specs-gen
            extras extra-specs-gen
            aligned-returns? gen/boolean]
    (let [all-specs (concat members extras)
          common-days (shared-calendar all-specs)]
      {:members members
       :extras extras
       :common-days common-days
       :return-days* (shared-return-calendar all-specs common-days)
       :aligned-returns? aligned-returns?})))

(deftest superset-backend-calendar-never-truncates-member-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [members extras] :as scenario} superset-backend-scenario-gen]
                  (let [aligned (align-scenario scenario)]
                    (and (window-equals-member-window? aligned members)
                         (members-only-result? aligned members extras)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- calendar-variant-gen
  [days]
  (let [days (vec days)]
    (gen/one-of [(gen/return days)
                 (gen/return (vec (rest days)))
                 (gen/return (vec (butlast days)))
                 (gen/fmap (fn [keep-flags]
                             (vec (keep-indexed (fn [idx n]
                                                  (when (nth keep-flags idx) n))
                                                days)))
                           (gen/vector gen/boolean (count days)))])))

(def ^:private member-subset-response-scenario-gen
  (gen/let [members member-specs-gen
            extras extra-specs-gen
            aligned-returns? gen/boolean
            common-days (calendar-variant-gen (shared-calendar members))
            return-days* (calendar-variant-gen
                          (let [calendar-days (shared-calendar members)]
                            (shared-return-calendar members calendar-days)))]
    {:members members
     :extras extras
     :common-days common-days
     :return-days* return-days*
     :aligned-returns? aligned-returns?}))

(deftest response-calendars-omitting-member-timestamps-are-recomputed-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [members extras] :as scenario} member-subset-response-scenario-gen]
                  (let [aligned (align-scenario scenario)]
                    (and (window-equals-member-window? aligned members)
                         (members-only-result? aligned members extras)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private arbitrary-response-scenario-gen
  (gen/let [members member-specs-gen
            extras extra-specs-gen
            aligned-returns? gen/boolean
            common-days (gen/fmap (comp vec sort) (gen/set (gen/choose 0 (+ 5 max-day)) {:max-elements 20}))
            return-days* (gen/fmap (comp vec sort) (gen/set (gen/choose 0 (+ 5 max-day)) {:max-elements 20}))]
    {:members members
     :extras extras
     :common-days common-days
     :return-days* return-days*
     :aligned-returns? aligned-returns?}))

(deftest arbitrary-superset-response-never-drops-a-member-timestamp-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [members extras] :as scenario} arbitrary-response-scenario-gen]
                  (let [aligned (align-scenario scenario)
                        {:keys [calendar return-calendar]} (expected-member-window members)]
                    (and (set/subset? (set calendar) (set (:calendar aligned)))
                         (set/subset? (set return-calendar) (set (:return-calendar aligned)))
                         (members-only-result? aligned members extras)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest exact-member-response-is-adopted-as-served-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [members member-specs-gen]
                  (let [calendar-days (shared-calendar members)
                        return-days* (shared-return-calendar members calendar-days)
                        aligned (align-scenario {:members members
                                                 :extras []
                                                 :common-days calendar-days
                                                 :return-days* return-days*
                                                 :aligned-returns? true})]
                    (and (window-equals-member-window? aligned members)
                         (= :api-v2-aligned-returns
                            (get-in aligned [:alignment-source :kind]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private extra-only-days
  (vec (range (inc max-day) (+ 41 max-day))))

(defn- extra-only-days-gen
  [day-count]
  (gen/fmap #(set (take day-count %)) (gen/shuffle extra-only-days)))

(defn- non-empty-subset-gen
  [values]
  (gen/such-that seq
                 (gen/fmap (fn [keep-flags]
                             (set (keep-indexed (fn [idx value]
                                                  (when (nth keep-flags idx) value))
                                                values)))
                           (gen/vector gen/boolean (count values)))
                 100))

(def ^:private padded-return-calendar-scenario-gen
  (gen/let [members (gen/such-that
                     (fn [specs]
                       (seq (shared-return-calendar specs (shared-calendar specs))))
                     member-specs-gen
                     100)
            padding-surplus (gen/choose 0 3)
            extra-first-return? gen/boolean]
    (let [calendar-days (shared-calendar members)
          member-return-days (shared-return-calendar members calendar-days)]
      (gen/let [omitted (non-empty-subset-gen member-return-days)
                padding (extra-only-days-gen (+ (count omitted) padding-surplus))]
        {:members members
         :extras [{:days padding :first-return? extra-first-return?}]
         :common-days (vec (sort (into (set calendar-days) padding)))
         :return-days* (vec (sort (into (set (remove omitted member-return-days)) padding)))
         :aligned-returns? true}))))

(deftest return-calendar-padded-past-an-omitted-member-return-day-is-recomputed-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [members extras] :as scenario}
                               padded-return-calendar-scenario-gen]
                  (let [aligned (align-scenario scenario)]
                    (and (window-equals-member-window? aligned members)
                         (members-only-result? aligned members extras)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
