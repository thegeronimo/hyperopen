(ns hyperopen.portfolio.optimizer.application.history-loader.alignment-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader :as history-loader]
            [hyperopen.portfolio.optimizer.application.history-loader-fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.application.history-loader.alignment :as alignment]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]))

(def ^:private base-ms
  (fixtures/day-start-ms "2025-01-01"))

(def ^:private day-ms
  fixtures/day-ms)

(defn- day-time
  [day offset-ms]
  (+ base-ms (* day day-ms) offset-ms))

(defn- vault-address
  [idx]
  (str "0x" (apply str (repeat 40 (nth "abcdef" idx)))))

(defn- vault-instrument
  [idx]
  (let [address (vault-address idx)
        instrument-id (fixtures/vault-instrument-id address)]
    {:instrument-id instrument-id
     :market-type :vault
     :coin instrument-id
     :vault-address address}))

(defn- perp-instrument
  [idx]
  (let [coin (str "C" idx)]
    {:instrument-id (str "perp:" coin) :market-type :perp :coin coin}))

(defn- summary-at
  [times pnls]
  (fixtures/summary-from-points (mapv (fn [t pnl] [t (+ 100 pnl) pnl]) times pnls)))

(def ^:private offset-gen
  (gen/one-of [(gen/return 0) (gen/choose 0 (dec day-ms))]))

(def ^:private day-set-gen
  (gen/fmap (comp vec sort) (gen/set (gen/choose 0 60) {:min-elements 2 :max-elements 12})))

(defn- pnl-vector-gen
  [n]
  (gen/vector (gen/choose -40 40) n))

(def ^:private intraday-case-gen
  (gen/bind (gen/tuple day-set-gen (gen/choose 2 4) gen/boolean)
            (fn [[days perp-count with-vault?]]
              (let [instrument-count (+ perp-count (if with-vault? 1 0))]
                (gen/hash-map :days (gen/return days)
                              :perp-count (gen/return perp-count)
                              :with-vault? (gen/return with-vault?)
                              :offsets (gen/vector offset-gen instrument-count)
                              :pnls (gen/vector (pnl-vector-gen (count days)) instrument-count)
                              :min-observations (gen/choose 2 (count days)))))))

(defn- intraday-inputs
  [{:keys [days perp-count with-vault? offsets pnls min-observations private-day-count]}]
  (let [private-days (fn [idx] (map #(+ 100 (* 20 idx) %) (range (or private-day-count 0))))
        times-for (fn [idx] (mapv #(day-time % (nth offsets idx))
                                  (concat days (private-days idx))))
        pnls (mapv #(vec (take (+ (count days) (or private-day-count 0)) (cycle %))) pnls)
        perps (mapv perp-instrument (range perp-count))
        vault (vault-instrument 0)]
    {:universe (cond-> perps with-vault? (conj vault))
     :candle-history-by-coin (into {}
                                   (map (fn [idx]
                                          [(:coin (nth perps idx))
                                           (fixtures/candle-rows
                                            (mapv (fn [t pnl] [t (+ 100 pnl)])
                                                  (times-for idx)
                                                  (nth pnls idx)))]))
                                   (range perp-count))
     :vault-details-by-address (when with-vault?
                                 {(:vault-address vault)
                                  {:portfolio {:one-year (summary-at (times-for perp-count)
                                                                     (nth pnls perp-count))}}})
     :min-observations min-observations
     :as-of-ms (day-time (inc (peek days)) 0)
     :stale-after-ms (* 2 day-ms)}))

(defn- strictly-increasing?
  [xs]
  (every? (fn [[a b]] (< a b)) (partition 2 1 xs)))

(defn- common-history-gap?
  [aligned]
  (boolean (some #(= :insufficient-common-history (:code %)) (:warnings aligned))))

(defn- every-series-fills-calendar?
  [aligned]
  (let [n (count (:calendar aligned))]
    (every? (fn [series] (and (= n (count series)) (every? some? series)))
            (vals (:price-series-by-instrument aligned)))))

(defn- eligible-ids
  [aligned]
  (mapv :instrument-id (:eligible-instruments aligned)))

(defn- quick-check-passes?
  ([property] (quick-check-passes? 100 property))
  ([n property]
   (let [result (tc/quick-check n property)]
     (is (true? (:pass? result)) (pr-str (:shrunk result))))))

(deftest same-days-at-different-intraday-times-align-on-every-shared-day-property-test
  (quick-check-passes?
   (prop/for-all [scenario intraday-case-gen]
     (let [inputs (intraday-inputs scenario)
           aligned (alignment/align-history-inputs inputs)
           calendar (:calendar aligned)
           offsets (:offsets scenario)]
       (and (= (count (:days scenario)) (count calendar))
            (strictly-increasing? calendar)
            (= (mapv :instrument-id (:universe inputs)) (eligible-ids aligned))
            (not (common-history-gap? aligned))
            (every-series-fills-calendar? aligned)
            (= {:kind :preferred-history :observations (count calendar)}
               (:alignment-source aligned))
            (or (not (apply = offsets))
                (= (mapv #(day-time % (first offsets)) (:days scenario)) calendar)))))))

(deftest unreachable-minimum-reports-the-best-day-aligned-overlap-property-test
  (quick-check-passes?
   (prop/for-all [scenario intraday-case-gen
                  shortfall (gen/choose 1 5)]
     (let [inputs (intraday-inputs (assoc scenario
                                          :min-observations (+ (count (:days scenario)) shortfall)
                                          :private-day-count (inc shortfall)))
           aligned (alignment/align-history-inputs inputs)
           gap (first (filter #(= :insufficient-common-history (:code %)) (:warnings aligned)))]
       (and (empty? (:calendar aligned))
            (empty? (:eligible-instruments aligned))
            (= {:code :insufficient-common-history
                :observations (count (:days scenario))
                :required (:min-observations inputs)}
               gap))))))

(def ^:private lone-vault-case-gen
  (gen/bind (gen/tuple day-set-gen
                       (gen/fmap (comp vec sort) (gen/set (gen/choose 200 400) {:min-elements 2 :max-elements 10}))
                       gen/boolean)
            (fn [[one-year-days all-time-days all-time-first?]]
              (gen/hash-map :one-year-days (gen/return one-year-days)
                            :all-time-days (gen/return all-time-days)
                            :all-time-first? (gen/return all-time-first?)
                            :one-year-pnls (pnl-vector-gen (count one-year-days))
                            :all-time-pnls (pnl-vector-gen (count all-time-days))))))

(deftest lone-vault-aligns-on-its-one-year-history-over-all-time-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [one-year-days all-time-days all-time-first? one-year-pnls all-time-pnls]}
                  lone-vault-case-gen]
     (let [vault (vault-instrument 0)
           one-year-times (mapv #(day-time % 0) one-year-days)
           one-year (summary-at one-year-times one-year-pnls)
           all-time (summary-at (mapv #(day-time % 0) all-time-days) all-time-pnls)
           portfolio (if all-time-first?
                       (array-map :all-time all-time :one-year one-year)
                       (array-map :one-year one-year :all-time all-time))
           aligned (alignment/align-history-inputs
                    {:universe [vault]
                     :vault-details-by-address {(:vault-address vault) {:portfolio portfolio}}
                     :as-of-ms (day-time 500 0)
                     :stale-after-ms (* 2 day-ms)})]
       (= one-year-times (:calendar aligned))))))

(deftest engine-request-alignment-sees-vault-details-property-test
  (quick-check-passes?
   (prop/for-all [days day-set-gen
                  vault-count (gen/choose 1 2)
                  with-perp? gen/boolean
                  pnls (gen/vector (pnl-vector-gen 12) 3)]
     (let [times (mapv #(day-time % 0) days)
           pnls-for (fn [idx] (vec (take (count times) (nth pnls idx))))
           vaults (mapv vault-instrument (range vault-count))
           perp (perp-instrument 0)
           universe (cond-> vaults with-perp? (conj perp))
           history-data {:candle-history-by-coin
                         {(:coin perp) (fixtures/candle-rows
                                        (mapv (fn [t pnl] [t (+ 100 pnl)]) times (pnls-for 2)))}
                         :vault-details-by-address
                         (into {}
                               (map-indexed (fn [idx vault]
                                              [(:vault-address vault)
                                               {:portfolio {:one-year (summary-at times (pnls-for idx))}}]))
                               vaults)}
           aligned (#'request-builder/align-history {:universe universe
                                                      :history-data history-data
                                                      :as-of-ms (day-time 70 0)
                                                      :stale-after-ms (* 2 day-ms)})
           loader-aligned (history-loader/align-history-inputs
                           (merge history-data {:universe universe}))]
       (and (= (mapv :instrument-id universe) (eligible-ids aligned))
            (= times (:calendar aligned))
            (= (:calendar loader-aligned) (:calendar aligned)))))))

(def ^:private shared-window-gen
  (gen/elements [:six-month :three-month :month :week :day]))

(def ^:private private-days-gen
  (gen/fmap (comp vec sort) (gen/set (gen/choose 0 30) {:min-elements 2 :max-elements 6})))

(def ^:private short-windows-longest-first
  [:six-month :three-month :month :week :day])

(def ^:private shared-short-windows-gen
  (gen/fmap (fn [chosen] (filterv (set chosen) short-windows-longest-first))
            (gen/set shared-window-gen {:min-elements 1 :max-elements 4})))

(defn- window-days-gen
  [window-idx]
  (let [block-start (+ 400 (* 40 window-idx))]
    (gen/fmap (comp vec sort)
              (gen/set (gen/choose block-start (+ block-start 30))
                       {:min-elements 2 :max-elements 8}))))

(def ^:private common-window-case-gen
  (gen/bind (gen/tuple (gen/choose 2 3) shared-short-windows-gen)
            (fn [[vault-count shared-windows]]
              (gen/hash-map :vault-count (gen/return vault-count)
                            :private-days (gen/vector private-days-gen vault-count)
                            :shared-windows (gen/return shared-windows)
                            :days-by-window (gen/fmap #(zipmap shared-windows %)
                                                      (apply gen/tuple
                                                             (map window-days-gen
                                                                  (range (count shared-windows)))))
                            :declared-shortest-first? gen/boolean
                            :pnls (gen/vector (pnl-vector-gen 8) vault-count)))))

(defn- private-block-times
  [idx days]
  (mapv #(day-time (+ (* 100 idx) %) 0) days))

(def ^:private shared-window-shortfall-case-gen
  (gen/bind (gen/tuple (gen/choose 2 3) (gen/choose 1 6))
            (fn [[vault-count shared-count]]
              (gen/hash-map :vault-count (gen/return vault-count)
                            :shared-window shared-window-gen
                            :shared-days (gen/fmap (comp vec sort)
                                                   (gen/set (gen/choose 400 430)
                                                            {:num-elements shared-count}))
                            :preferred-common-count (gen/choose 0 (dec shared-count))
                            :shortfall (gen/choose 1 3)
                            :extra-private (gen/choose 0 2)
                            :pnls (gen/vector (pnl-vector-gen 40) vault-count)))))

(deftest unreachable-minimum-reports-the-larger-shared-window-overlap-over-the-preferred-overlap-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [vault-count shared-window shared-days preferred-common-count
                          shortfall extra-private pnls]}
                  shared-window-shortfall-case-gen]
     (let [shared-count (count shared-days)
           min-observations (+ shared-count shortfall)
           private-count (+ min-observations extra-private)
           common-times (mapv #(day-time (+ 300 %) 0) (range preferred-common-count))
           shared-times (mapv #(day-time % 0) shared-days)
           vaults (mapv vault-instrument (range vault-count))
           details (into {}
                         (map (fn [idx]
                                (let [one-year-times (vec (concat (private-block-times idx (range private-count))
                                                                  common-times))
                                      pnl (cycle (nth pnls idx))]
                                  [(:vault-address (nth vaults idx))
                                   {:portfolio {:one-year (summary-at one-year-times (take (count one-year-times) pnl))
                                                shared-window (summary-at shared-times (take shared-count pnl))}}])))
                         (range vault-count))
           aligned (alignment/align-history-inputs
                    {:universe vaults
                     :vault-details-by-address details
                     :min-observations min-observations
                     :as-of-ms (day-time 431 0)
                     :stale-after-ms (* 2 day-ms)})
           gap (first (filter #(= :insufficient-common-history (:code %)) (:warnings aligned)))]
       (and (empty? (:calendar aligned))
            (= {:code :insufficient-common-history
                :observations shared-count
                :required min-observations}
               gap))))))

(deftest vaults-without-overlapping-preferred-windows-fall-back-to-the-longest-shared-window-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [vault-count private-days shared-windows days-by-window
                          declared-shortest-first? pnls]}
                  common-window-case-gen]
     (let [vaults (mapv vault-instrument (range vault-count))
           longest-window (first shared-windows)
           times-for (fn [window] (mapv #(day-time % 0) (get days-by-window window)))
           declared-windows (if declared-shortest-first? (reverse shared-windows) shared-windows)
           details (into {}
                         (map (fn [idx]
                                (let [private-times (private-block-times idx (nth private-days idx))
                                      pnl (nth pnls idx)
                                      summary (fn [times] (summary-at times (take (count times) pnl)))]
                                  [(:vault-address (nth vaults idx))
                                   {:portfolio (into (array-map :one-year (summary private-times))
                                                     (map (fn [window] [window (summary (times-for window))]))
                                                     declared-windows)}])))
                         (range vault-count))
           aligned (alignment/align-history-inputs
                    {:universe vaults
                     :vault-details-by-address details
                     :as-of-ms (day-time 600 0)
                     :stale-after-ms (* 2 day-ms)})]
       (and (= (times-for longest-window) (:calendar aligned))
            (= (mapv :instrument-id vaults) (eligible-ids aligned))
            (not (common-history-gap? aligned))
            (every-series-fills-calendar? aligned)
            (= {:kind :common-vault-window
                :window longest-window
                :observations (count (times-for longest-window))}
               (:alignment-source aligned)))))))

(def ^:private derived-one-year-case-gen
  (gen/bind (gen/choose 2 3)
            (fn [vault-count]
              (gen/hash-map :vault-count (gen/return vault-count)
                            :private-days (gen/vector private-days-gen vault-count)
                            :prior-gap (gen/choose 1 60)
                            :window-days (gen/fmap (comp vec sort)
                                                   (gen/set (gen/choose 1 299)
                                                            {:min-elements 1 :max-elements 5}))
                            :pnls (gen/vector (pnl-vector-gen 6) vault-count)
                            :shared-pnls (pnl-vector-gen 7)))))

(def ^:private end-day
  1000)

(deftest vaults-share-a-derived-one-year-history-when-direct-one-year-windows-are-disjoint-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [vault-count private-days prior-gap window-days pnls shared-pnls]}
                  derived-one-year-case-gen]
     (let [vaults (mapv vault-instrument (range vault-count))
           all-time-times (vec (concat [(day-time (- end-day 366 prior-gap) 0)]
                                       (map #(day-time (- end-day %) 0) (reverse window-days))
                                       [(day-time end-day 0)]))
           all-time (summary-at all-time-times (take (count all-time-times) shared-pnls))
           details (into {}
                         (map (fn [idx]
                                (let [private-times (private-block-times idx (nth private-days idx))]
                                  [(:vault-address (nth vaults idx))
                                   {:portfolio {:one-year (summary-at private-times
                                                                      (take (count private-times) (nth pnls idx)))
                                                :all-time all-time}}])))
                         (range vault-count))
           aligned (alignment/align-history-inputs
                    {:universe vaults
                     :vault-details-by-address details
                     :as-of-ms (day-time (inc end-day) 0)
                     :stale-after-ms (* 2 day-ms)})
           calendar (:calendar aligned)]
       (and (seq calendar)
            (strictly-increasing? calendar)
            (every? #(< (day-time (- end-day 367) 0) % (day-time (inc end-day) 0)) calendar)
            (= (mapv :instrument-id vaults) (eligible-ids aligned))
            (not (common-history-gap? aligned))
            (every-series-fills-calendar? aligned)
            (= {:kind :common-vault-window :window :one-year :observations (count calendar)}
               (:alignment-source aligned)))))))
