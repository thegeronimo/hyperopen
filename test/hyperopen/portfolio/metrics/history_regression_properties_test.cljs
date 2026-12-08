(ns hyperopen.portfolio.metrics.history-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.metrics.history :as history]))

(defn- close?
  [expected actual]
  (<= (js/Math.abs (- expected actual))
      (* 1e-6 (max 1 (js/Math.abs expected)))))

(def ^:private account-value-gen
  (gen/frequency [[1 (gen/return 0)]
                  [5 (gen/choose 0 10000)]]))

(def ^:private step-gen
  (gen/tuple account-value-gen
             (gen/frequency [[3 (gen/return nil)]
                             [4 (gen/choose -10000 10000)]])))

(def ^:private series-gen
  (gen/tuple (gen/choose 1 10000)
             (gen/vector step-gen 1 12)))

(defn- series->points
  [[start-av steps]]
  (loop [prev-av start-av
         pnl 0
         remaining steps
         acc [{:av start-av :pnl 0}]]
    (if-let [[av pnl-delta] (first remaining)]
      (let [pnl* (+ pnl (if (nil? pnl-delta) (- av prev-av) pnl-delta))]
        (recur av pnl* (rest remaining) (conj acc {:av av :pnl pnl*})))
      acc)))

(defn- points->summary
  [points]
  {:accountValueHistory (vec (map-indexed (fn [i {:keys [av]}] [(inc i) av]) points))
   :pnlHistory (vec (map-indexed (fn [i {:keys [pnl]}] [(inc i) pnl]) points))})

(defn- reference-period-return
  [previous current]
  (let [p (:av previous)
        c (:av current)
        d-pnl (- (:pnl current) (:pnl previous))
        flow (- (- c p) d-pnl)
        ratio (js/Math.abs (/ flow (max p 1)))
        denominator (+ p (* 0.5 flow))]
    (max -0.999999
         (cond
           (and (pos? c) (>= ratio 0.5)) 0
           (and (< ratio 0.5) (pos? denominator)) (/ d-pnl denominator)
           (pos? p) (/ d-pnl p)
           :else 0))))

(defn- reference-cumulative-percents
  [points]
  (->> (map vector points (rest points))
       (reductions (fn [factor [previous current]]
                     (* factor (+ 1 (reference-period-return previous current))))
                   1)
       (mapv (fn [factor] (* 100 (- factor 1))))))

(deftest large-implied-cash-flow-neutralizes-the-step-return-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [series series-gen]
                  (let [points (series->points series)
                        rows (history/returns-history-rows {} (points->summary points) :all)
                        values (mapv second rows)]
                    (and (= (count points) (count rows))
                         (every? true?
                                 (map (fn [i [previous current]]
                                        (let [flow (- (- (:av current) (:av previous))
                                                      (- (:pnl current) (:pnl previous)))
                                              ratio (js/Math.abs (/ flow (max (:av previous) 1)))]
                                          (if (and (pos? (:av current)) (>= ratio 0.5))
                                            (= (nth values i) (nth values (inc i)))
                                            true)))
                                      (range)
                                      (map vector points (rest points))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest returns-history-rows-match-reference-compounding-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [series series-gen]
                  (let [points (series->points series)
                        rows (history/returns-history-rows {} (points->summary points) :all)
                        expected (reference-cumulative-percents points)]
                    (and (= (count expected) (count rows))
                         (every? true? (map (fn [e [_ actual]] (close? e actual))
                                            expected
                                            rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest value-fall-with-large-implied-inflow-never-wipes-out-return-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [start-av (gen/choose 100 10000)
                               drop-av (gen/choose 1 99)
                               pnl-jump (gen/choose 5000 50000)]
                  (let [points [{:av start-av :pnl 0}
                                {:av (- start-av (quot (* start-av drop-av) 100)) :pnl pnl-jump}
                                {:av (- start-av (quot (* start-av drop-av) 100)) :pnl pnl-jump}]
                        rows (history/returns-history-rows {} (points->summary points) :all)]
                    (and (= 3 (count rows))
                         (every? #(= 0 (second %)) rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest wipe-to-zero-with-large-implied-flow-still-clamps-the-loss-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [start-av (gen/choose 1 10000)
                               excess-pct (gen/choose 50 500)]
                  (let [loss (+ start-av (quot (* start-av excess-pct) 100))
                        points [{:av start-av :pnl 0}
                                {:av 0 :pnl (- loss)}]
                        rows (history/returns-history-rows {} (points->summary points) :all)]
                    (and (= 2 (count rows))
                         (close? -99.9999 (second (second rows)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
