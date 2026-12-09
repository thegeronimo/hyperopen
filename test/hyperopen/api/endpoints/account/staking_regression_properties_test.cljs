(ns hyperopen.api.endpoints.account.staking-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.account.staking :as staking]))

(def ^:private validator-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private numeric-string-gen
  (gen/fmap (fn [[whole frac]] (str whole "." frac))
            (gen/tuple (gen/choose 0 9) (gen/choose 0 99999))))

(def ^:private window-payload-gen
  (gen/let [uptime numeric-string-gen
            apr numeric-string-gen
            samples (gen/choose 0 100000)]
    {:uptimeFraction uptime
     :predictedApr apr
     :nSamples samples}))

(def ^:private windows-gen
  (gen/let [day window-payload-gen
            week window-payload-gen
            month window-payload-gen]
    {"day" day "week" week "month" month}))

(def ^:private case-flags-gen
  (gen/vector gen/boolean 3))

(defn- cased-name
  [window-name upper?]
  (if upper?
    (str/upper-case window-name)
    window-name))

(defn- keyword-map-stats
  [windows]
  (into {} (map (fn [[k v]] [(keyword k) v])) windows))

(defn- pair-stats
  [windows flags order]
  (let [named (map (fn [[k v] upper?] [(cased-name k upper?) v])
                   (sort-by key windows)
                   flags)]
    (vec (map #(nth (vec named) %) order))))

(defn- window-map-stats
  [windows flags order key-field payload-field]
  (let [named (vec (map (fn [[k v] upper?]
                          {key-field (cased-name k upper?)
                           payload-field v})
                        (sort-by key windows)
                        flags))]
    (vec (map #(nth named %) order))))

(defn- flat-entry-stats
  [windows flags order key-field]
  (let [named (vec (map (fn [[k v] upper?]
                          (assoc v key-field (cased-name k upper?)))
                        (sort-by key windows)
                        flags))]
    (vec (map #(nth named %) order))))

(def ^:private order-gen
  (gen/shuffle [0 1 2]))

(defn- normalized-stats
  [raw-stats]
  (:stats (#'staking/normalize-validator-summary-row
           {:validator validator-address
            :stats raw-stats})))

(deftest validator-stats-shape-does-not-change-normalized-windows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [windows windows-gen
                               flags case-flags-gen
                               order order-gen]
                  (let [baseline (normalized-stats windows)
                        shapes [(keyword-map-stats windows)
                                (pair-stats windows flags order)
                                (window-map-stats windows flags order :window :stats)
                                (window-map-stats windows flags order :name :value)
                                (window-map-stats windows flags order :period :stats)
                                (window-map-stats windows flags order :key :value)
                                (flat-entry-stats windows flags order :window)
                                (flat-entry-stats windows flags order :period)
                                (flat-entry-stats windows flags order :key)]]
                    (and (every? some? (vals baseline))
                         (every? #(= baseline (normalized-stats %)) shapes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest validator-stats-array-shape-never-yields-nil-windows-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [windows windows-gen
                               flags case-flags-gen
                               order order-gen]
                  (let [stats (normalized-stats (pair-stats windows flags order))]
                    (and (= #{:day :week :month} (set (keys stats)))
                         (every? (fn [[k n]]
                                   (= (js/parseFloat (:uptimeFraction (get windows n)))
                                      (:uptime-fraction (get stats k))))
                                 [[:day "day"] [:week "week"] [:month "month"]])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
