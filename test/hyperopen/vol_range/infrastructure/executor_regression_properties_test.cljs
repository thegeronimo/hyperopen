(ns hyperopen.vol-range.infrastructure.executor-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vol-range.infrastructure.executor :as executor]))

(def ^:private lookback executor/fills-lookback-ms)

(def ^:private gen-watermark
  (gen/one-of [(gen/return nil)
               (gen/return 0)
               (gen/fmap - gen/nat)
               (gen/choose 1 (* 3 lookback))
               (gen/choose 1600000000000 1900000000000)
               (gen/elements ["x" "" :k [] 0.0])]))

(def ^:private gen-created
  (gen/one-of [(gen/return nil)
               (gen/choose 0 (* 3 lookback))
               (gen/choose 1600000000000 1900000000000)]))

(defn- watermark-set? [w] (and (number? w) (pos? w)))

(deftest fills-window-start-is-never-negative-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [w gen-watermark created gen-created]
                  (let [start (executor/fills-window-start {:fills-through-ms w :created-at-ms created})]
                    (and (number? start) (not (js/isNaN start)) (>= start 0)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unusable-watermark-behaves-like-an-absent-one-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [w gen-watermark created gen-created]
                  (or (watermark-set? w)
                      (= (executor/fills-window-start {:created-at-ms created})
                         (executor/fills-window-start {:fills-through-ms w :created-at-ms created})
                         (max 0 (- (or created 0) lookback))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest positive-watermark-starts-one-lookback-earlier-and-is-monotone-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [w1 (gen/choose 1 1900000000000)
                               w2 (gen/choose 1 1900000000000)
                               created gen-created]
                  (let [start #(executor/fills-window-start {:fills-through-ms % :created-at-ms created})
                        [lo hi] (sort [w1 w2])]
                    (and (= (max 0 (- w1 lookback)) (start w1))
                         (<= (start lo) (start hi))
                         (or (<= w1 lookback) (< (start w1) w1))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- requested-start-time [grid]
  (let [sent (atom nil)
        deps {:now-ms! (constantly 1900000000000)
              :post-info! (fn [body _opts]
                            (when (nil? @sent) (reset! sent body))
                            (js/Promise. (fn [_ _])))}]
    (#'executor/read-fills! deps grid "barrier-1")
    (get @sent "startTime")))

(deftest reconcile-fills-read-never-asks-for-a-negative-start-time-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [w gen-watermark created gen-created]
                  (let [grid {:scope {:account-address "0xabc"} :fills-through-ms w :created-at-ms created}
                        from (if (watermark-set? w) w (or created 0))
                        start (requested-start-time grid)]
                    (and (number? start)
                         (>= start 0)
                         (= (max 0 (- from lookback)) start)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
