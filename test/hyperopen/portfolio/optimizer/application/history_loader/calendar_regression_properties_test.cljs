(ns hyperopen.portfolio.optimizer.application.history-loader.calendar-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader :as history-loader]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2.alignment :as api-v2-alignment]
            [hyperopen.portfolio.optimizer.application.history-loader.calendar :as calendar]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe-vm]
            [hyperopen.portfolio.optimizer.instrument-keyed-codec :as keyed-codec]))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private t0
  (.getTime (js/Date. "2026-01-01T00:00:00.000Z")))

(defn- day->ms
  [day]
  (+ t0 (* day day-ms)))

(def ^:private guaranteed-core-days
  25)

(def ^:private min-return-observations
  20)

(def ^:private id-pool
  ["perp:AAA" "perp:BTC" "perp:ETH" "perp:GRAM" "perp:HYPE" "perp:KAS"
   "perp:MON" "perp:POL" "perp:SOL" "perp:STRK" "perp:XRP" "perp:ZRO"])

(def ^:private small-return-gen
  (gen/fmap #(/ % 1000) (gen/choose -50 50)))

(def ^:private gap-return-gen
  (gen/elements [nil ##NaN]))

(defn- base-member-gen
  [base-n]
  (gen/let [returns (gen/vector small-return-gen base-n)
            gap-days (gen/set (gen/choose guaranteed-core-days (dec base-n)) {:max-elements 6})]
    {:finite-days (into #{} (remove gap-days) (range base-n))
     :points (mapv (fn [day]
                     {:time-ms (day->ms day)
                      :close (+ 100 day)
                      :return (if (contains? gap-days day)
                                nil
                                (nth returns day))})
                   (range base-n))
     :gap-days gap-days}))

(defn- with-nan-gaps
  [member]
  (update member :points
          (fn [points]
            (mapv (fn [{:keys [time-ms] :as point}]
                    (if (and (nil? (:return point))
                             (odd? (quot (- time-ms t0) day-ms)))
                      (assoc point :return ##NaN)
                      point))
                  points))))

(defn- poison-member-gen
  [day-range]
  (gen/let [days (gen/set (apply gen/choose day-range) {:min-elements 1 :max-elements 8})
            returns (gen/vector small-return-gen 8)]
    (let [sorted-days (vec (sort days))]
      {:finite-days (set sorted-days)
       :points (vec (map-indexed (fn [idx day]
                                   {:time-ms (day->ms day)
                                    :close (+ 50 idx)
                                    :return (nth returns idx)})
                                 sorted-days))})))

(defn- universe-gen
  [{:keys [min-poison overlap-allowed? max-base-n max-base-count]
    :or {max-base-n 40 max-base-count 4}}]
  (gen/let [base-n (gen/choose 28 max-base-n)
            base-count (gen/choose 2 max-base-count)
            poison-count (gen/choose min-poison 2)
            ids (gen/shuffle id-pool)
            base-members (gen/vector (base-member-gen base-n) base-count)
            first-poison (poison-member-gen (if overlap-allowed?
                                              [(- base-n 6) (+ base-n 30)]
                                              [(inc base-n) (+ base-n 30)]))
            second-poison (poison-member-gen [(inc base-n) (+ base-n 30)])]
    (let [base-ids (vec (take base-count ids))
          poison-ids (vec (take poison-count (drop base-count ids)))]
      {:base-n base-n
       :base (zipmap base-ids (map with-nan-gaps base-members))
       :poison (zipmap poison-ids (take poison-count [first-poison second-poison]))})))

(defn- base-shared-days
  [{:keys [base]}]
  (apply set/intersection (map :finite-days (vals base))))

(defn- points-by-id
  [{:keys [base poison]}]
  (into {}
        (map (fn [[id member]] [id (:points member)]))
        (merge base poison)))

(defn- expected-peel
  [universe]
  (let [shared-days (base-shared-days universe)]
    {:kept-ids (set (keys (:base universe)))
     :peeled-observations (into {}
                                (map (fn [[id member]]
                                       [id (count (set/intersection
                                                   (:finite-days member)
                                                   shared-days))]))
                                (:poison universe))
     :return-calendar (mapv day->ms (sort shared-days))}))

(deftest peel-returns-nil-without-a-poisoning-member-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [universe (universe-gen {:min-poison 0 :overlap-allowed? true})]
                  (let [clean (assoc universe :poison {})]
                    (nil? (calendar/peel-poisoning-members (points-by-id clean) min-return-observations)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest peel-removes-exactly-the-poisoning-members-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [universe (universe-gen {:min-poison 1 :overlap-allowed? true})]
                  (let [peel (calendar/peel-poisoning-members (points-by-id universe) min-return-observations)
                        expected (expected-peel universe)
                        peeled-ids (set (map :instrument-id (:peeled peel)))]
                    (and (some? peel)
                         (= (:kept-ids expected) (:kept-ids peel))
                         (= (set (keys (:poison universe))) peeled-ids)
                         (empty? (set/intersection (:kept-ids peel) peeled-ids))
                         (= (:return-calendar expected) (:return-calendar peel))
                         (>= (count (:return-calendar peel)) min-return-observations)
                         (= (:peeled-observations expected)
                            (into {}
                                  (map (juxt :instrument-id :observations))
                                  (:peeled peel)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- perp-instrument
  [id]
  (let [symbol (subs id 5)]
    {:instrument-id id
     :market-type :perp
     :coin symbol
     :optimizer-history/instrument-id (str "hl:" id)}))

(defn- poisoned-api-v2-history
  [points-by-id*]
  {:status :partial
   :common-calendar []
   :return-calendar []
   :aligned-returns-by-instrument (into {}
                                        (map (fn [id] [id {:returns []}]))
                                        (keys points-by-id*))
   :series-by-instrument (into {}
                               (map (fn [[id points]]
                                      [id {:instrument-id (str "hl:" id)
                                           :lineage-kind :native
                                           :points points
                                           :funding {:status :available
                                                     :annualized-carry 0.01}
                                           :warnings []}]))
                               points-by-id*)
   :warnings []})

(def ^:private disjoint-poison-universe-gen
  (gen/let [universe (universe-gen {:min-poison 1 :overlap-allowed? false :max-base-n 32 :max-base-count 3})
            ids (gen/shuffle (concat (keys (:base universe)) (keys (:poison universe))))]
    (assoc universe :universe-ids (vec ids))))

(deftest alignment-excludes-only-poisoning-members-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [universe disjoint-poison-universe-gen]
                  (let [by-id (points-by-id universe)
                        ids (:universe-ids universe)
                        aligned (api-v2-alignment/align-api-v2-history-inputs
                                 {:universe (mapv perp-instrument ids)
                                  :api-v2-history (poisoned-api-v2-history by-id)})
                        base-ids (set (keys (:base universe)))
                        poison-ids (set (keys (:poison universe)))
                        peel-warning-ids (set (keep (fn [warning]
                                                      (when (= :insufficient-common-history
                                                               (:code warning))
                                                        (:instrument-id warning)))
                                                    (:warnings aligned)))]
                    (and (= base-ids (set (map :instrument-id (:eligible-instruments aligned))))
                         (= poison-ids (set (map :instrument-id (:excluded-instruments aligned))))
                         (= poison-ids peel-warning-ids)
                         (= (:return-calendar (expected-peel universe))
                            (:return-calendar aligned))
                         (= base-ids (set (keys (:return-series-by-instrument aligned))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private served-series-gen
  (gen/let [ids (gen/fmap #(vec (take 4 %)) (gen/shuffle id-pool))
            starts (gen/vector (gen/choose 0 10) 4)
            lengths (gen/vector (gen/choose 1 12) 4)
            returns (gen/vector small-return-gen 12)]
    (into {}
          (map (fn [id start n]
                 [id (mapv (fn [idx]
                             {:time-ms (day->ms (+ start idx))
                              :close (+ 100 idx)
                              :return (when (pos? idx) (nth returns idx))})
                           (range n))])
               ids starts lengths))))

(deftest alignment-publishes-served-observations-for-every-served-member-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [by-id served-series-gen]
                  (let [aligned (api-v2-alignment/align-api-v2-history-inputs
                                 {:universe (mapv perp-instrument (sort (keys by-id)))
                                  :api-v2-history (poisoned-api-v2-history by-id)})]
                    (= (into {} (map (fn [[id points]] [id (count points)])) by-id)
                       (:served-observations-by-instrument aligned)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private candle-history-gen
  (gen/let [ids (gen/fmap #(vec (take 3 %)) (gen/shuffle id-pool))
            lengths (gen/vector (gen/choose 1 30) 3)]
    (into {}
          (map (fn [id n]
                 [id (mapv (fn [day] {:t (day->ms day) :c (+ 100 day)}) (range n))])
               ids lengths))))

(deftest legacy-alignment-publishes-served-observations-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [candles-by-id candle-history-gen]
                  (let [aligned (history-loader/align-history-inputs
                                 {:universe (mapv (fn [id]
                                                    {:instrument-id id
                                                     :market-type :perp
                                                     :coin (subs id 5)})
                                                  (keys candles-by-id))
                                  :candle-history-by-coin
                                  (into {}
                                        (map (fn [[id rows]] [(subs id 5) rows]))
                                        candles-by-id)})]
                    (= (into {} (map (fn [[id rows]] [id (count rows)])) candles-by-id)
                       (:served-observations-by-instrument aligned)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private observation-layers-gen
  (gen/let [ids (gen/fmap #(vec (take 5 %)) (gen/shuffle id-pool))
            raw-flags (gen/vector gen/boolean 5)
            served-flags (gen/vector gen/boolean 5)
            regression-flags (gen/vector gen/boolean 5)
            raw-counts (gen/vector (gen/choose 1 40) 5)
            served-counts (gen/vector (gen/choose 1 2000) 5)
            regression-counts (gen/vector (gen/choose 1 400) 5)]
    (let [pick (fn [flags values]
                 (into {}
                       (keep (fn [[id flag value]] (when flag [id value])))
                       (map vector ids flags values)))]
      {:ids ids
       :raw (pick raw-flags (map (fn [n] (vec (repeat n {:close 1}))) raw-counts))
       :served (pick served-flags served-counts)
       :regression (pick regression-flags regression-counts)})))

(deftest readiness-observations-fall-back-to-served-counts-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [ids raw served]} observation-layers-gen]
                  (let [request {:history {:raw-price-series-by-instrument raw
                                           :served-observations-by-instrument served}}
                        observed (#'setup-readiness/native-observations-by-id request)]
                    (every? (fn [id]
                              (= (cond
                                   (contains? raw id) (count (get raw id))
                                   (contains? served id) (get served id)
                                   :else nil)
                                 (get observed id)))
                            ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest universe-badge-observations-fall-back-to-served-counts-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [ids raw served regression]} observation-layers-gen]
                  (let [readiness {:request
                                   {:history {:raw-price-series-by-instrument raw
                                              :served-observations-by-instrument served}
                                    :history-assumptions
                                    (into {}
                                          (map (fn [[id n]]
                                                 [id {:regression-series {:observations n}}]))
                                          regression)}}]
                    (every? (fn [id]
                              (= (cond
                                   (contains? raw id) (count (get raw id))
                                   (contains? regression id) (get regression id)
                                   (contains? served id) (get served id)
                                   :else nil)
                                 (universe-vm/native-history-observations
                                  {}
                                  readiness
                                  (perp-instrument id))))
                            ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest served-observations-keys-normalize-to-instrument-ids-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [served (gen/map (gen/elements id-pool) (gen/choose 1 2000))]
                  (= served
                     (get-in (keyed-codec/normalize-instrument-keyed-maps
                              {:history {:served-observations-by-instrument
                                         (into {}
                                               (map (fn [[id n]] [(keyword id) n]))
                                               served)}})
                             [:history :served-observations-by-instrument]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
