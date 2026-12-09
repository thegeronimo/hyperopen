(ns hyperopen.portfolio.optimizer.application.view-model.setup-history-assumption-exposure-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model.setup-history-assumption-exposure :as exposure]))

(defn- window-cell
  [args]
  (->> (exposure/proxy-diagnostics (merge {:relationship-strength :medium :preview nil} args))
       (filter #(= :history-window (:key %)))
       first))

(defn- days-label
  [k]
  (if (and k (pos? k))
    (str k " days of returns")
    "No usable native returns"))

(def ^:private overlap-gen
  (gen/one-of [(gen/return nil) (gen/return 0) (gen/choose 1 2000)]))

(deftest proxy-window-cell-shows-covariance-window-never-overlap-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c (gen/choose 1 2000)
                               o overlap-gen
                               loading? gen/boolean]
                  (let [cell (window-cell {:covariance-observations c
                                           :observations o
                                           :history-loading? loading?})]
                    (and (= "Covariance window" (:label cell))
                         (= (days-label c) (:value cell))
                         (or (= o c) (not= (days-label o) (:value cell)))
                         (not (str/includes? (:value cell) "Loading"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest proxy-window-cell-falls-back-to-overlap-without-covariance-window-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [o overlap-gen
                               loading? gen/boolean]
                  (let [cell (window-cell {:covariance-observations nil
                                           :observations o
                                           :history-loading? loading?})
                        known? (and o (pos? o))]
                    (and (= (cond
                              known? (days-label o)
                              loading? "Loading history…"
                              :else (days-label o))
                            (:value cell))
                         (if (and loading? (not known?))
                           (= "Proxy history is still downloading" (:detail cell))
                           (nil? (:detail cell)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest proxy-window-detail-names-overlap-only-as-calibration-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c (gen/choose 1 2000)
                               o overlap-gen]
                  (let [detail (:detail (window-cell {:covariance-observations c
                                                      :observations o
                                                      :history-loading? false}))]
                    (= detail
                       (if (and o (pos? o))
                         (str "Extended via proxies · " o "-day overlap calibrates weights")
                         "Extended via proxies · no native overlap (prior weights only)")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
