(ns hyperopen.vaults.adapters.fill-direction-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vaults.adapters.fill-direction :as fill-direction]
            [hyperopen.vaults.adapters.webdata :as webdata]
            [hyperopen.vaults.detail.activity :as activity]))

(def ^:private canonical-cases
  [["open" "long" "Open Long" :long :long]
   ["close" "long" "Close Long" :long :short]
   ["open" "short" "Open Short" :short :short]
   ["close" "short" "Close Short" :short :long]])

(defn- random-case
  [text flips]
  (apply str
         (map (fn [c flip?]
                (if flip? (str/upper-case c) (str/lower-case c)))
              text
              (concat flips (repeat false)))))

(def ^:private direction-spec-gen
  (gen/let [[action side label position-key action-key] (gen/elements canonical-cases)
            action-flips (gen/vector gen/boolean 5)
            side-flips (gen/vector gen/boolean 5)
            gap (gen/choose 1 3)
            lead (gen/choose 0 2)
            trail (gen/choose 0 2)]
    {:raw (str (apply str (repeat lead " "))
               (random-case action action-flips)
               (apply str (repeat gap " "))
               (random-case side side-flips)
               (apply str (repeat trail " ")))
     :label label
     :position-key position-key
     :action-key action-key}))

(def ^:private fill-side-gen
  (gen/elements ["A" "B" "S" "Buy" "Sell"]))

(deftest direction-label-canonicalizes-case-and-spacing-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [raw label]} direction-spec-gen]
                  (and (= label (fill-direction/direction-label {:dir raw}))
                       (= label (fill-direction/direction-label {:direction raw})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest position-direction-key-follows-long-short-word-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [raw position-key]} direction-spec-gen]
                  (= position-key
                     (fill-direction/position-direction-key
                      (fill-direction/direction-label {:dir raw})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest action-side-key-maps-open-long-and-close-short-to-long-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [raw action-key]} direction-spec-gen]
                  (= action-key
                     (fill-direction/action-side-key
                      (fill-direction/direction-label {:dir raw})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest adapter-fills-carry-position-direction-independent-of-side-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [raw label position-key action-key]} direction-spec-gen
                               side fill-side-gen
                               sz (gen/choose 1 100)
                               px (gen/choose 1 100)]
                  (let [[row] (webdata/fills [{:side side :dir raw :sz sz :px px :time 1}])]
                    (and (= label (:side row))
                         (= position-key (:direction-key row))
                         (= action-key (:side-key row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest trade-history-direction-filter-selects-by-position-direction-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector direction-spec-gen 1 8)
                               sides (gen/vector fill-side-gen 8)]
                  (let [raw-fills (map-indexed
                                   (fn [idx [{:keys [raw]} side]]
                                     {:coin (str "C" idx)
                                      :side side
                                      :dir raw
                                      :sz 1
                                      :px 1
                                      :time (inc idx)})
                                   (map vector specs sides))
                        rows (webdata/fills raw-fills)
                        sort-state {:column :time :direction :asc}
                        expected-coins (fn [k]
                                         (->> (map vector specs raw-fills)
                                              (filter (fn [[spec _]] (= k (:position-key spec))))
                                              (map (comp :coin second))
                                              set))
                        projected-coins (fn [k]
                                          (->> (activity/project-rows rows :trade-history k sort-state)
                                               (map :coin)
                                               set))]
                    (and (= (expected-coins :long) (projected-coins :long))
                         (= (expected-coins :short) (projected-coins :short))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest trade-history-filter-prefers-row-direction-key-over-side-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [entries (gen/vector (gen/tuple (gen/elements [:long :short])
                                                              (gen/elements ["Long" "Short" "Sell" "Buy" "Close Long" "Open Short"])
                                                              (gen/elements [:long :short]))
                                                   1 8)]
                  (let [rows (vec (map-indexed (fn [idx [direction-key side side-key]]
                                                 {:coin (str "C" idx)
                                                  :side side
                                                  :side-key side-key
                                                  :direction-key direction-key
                                                  :time-ms idx})
                                               entries))
                        sort-state {:column :time :direction :asc}
                        coins-for (fn [k]
                                    (set (map :coin (activity/project-rows rows :trade-history k sort-state))))
                        expected (fn [k]
                                   (set (map :coin (filter #(= k (:direction-key %)) rows))))]
                    (and (= (expected :long) (coins-for :long))
                         (= (expected :short) (coins-for :short))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private label-only-row-gen
  (gen/let [{:keys [raw position-key action-key]} direction-spec-gen
            side-key-mode (gen/elements [:action :absent :opposite-of-position])]
    {:position-key position-key
     :row (cond-> {:side raw}
            (= :action side-key-mode) (assoc :side-key action-key)
            (= :opposite-of-position side-key-mode) (assoc :side-key (if (= :long position-key) :short :long)))}))

(deftest trade-history-filter-reads-long-short-word-from-side-label-without-direction-key-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [entries (gen/vector label-only-row-gen 1 8)]
                  (let [rows (vec (map-indexed (fn [idx {:keys [row]}]
                                                 (assoc row :coin (str "C" idx) :time-ms idx))
                                               entries))
                        sort-state {:column :time :direction :asc}
                        coins-for (fn [k]
                                    (set (map :coin (activity/project-rows rows :trade-history k sort-state))))
                        expected (fn [k]
                                   (->> (map vector entries rows)
                                        (filter (fn [[{:keys [position-key]} _]] (= k position-key)))
                                        (map (comp :coin second))
                                        set))]
                    (and (= (expected :long) (coins-for :long))
                         (= (expected :short) (coins-for :short))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
