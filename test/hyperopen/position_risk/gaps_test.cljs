(ns hyperopen.position-risk.gaps-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.position-risk.analytics-test :refer [fill run-trade start]]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.volatility :as vol]))

(defn at [seconds] (+ start (* 1000 seconds)))
(defn prices [saved? seconds price]
  (mapv #(history/sample (at %) [(at %) price]) (filter saved? (range 0 (inc seconds) 5))))
(defn outside [a b] #(not (< a % b)))

(defn bars [step seconds high low close]
  (into {} (map (fn [from]
                  [[step (at from)] (history/candle step {:t (at from) :h high :l low :c close})]))
        seconds))

(defn minutes [numbers] (bars :1m (map #(* 60 %) numbers) 120 80 100))

(def held (run-trade 1 100 [(fill 1 0 0 1 100)]))
(def shown (juxt :coverage :mae :mfe :excluded-ms))
(defn evaluate [trade marks candles seconds] (history/evaluate trade marks candles (at seconds) nil))

(deftest a-gap-without-a-whole-clock-minute-takes-the-candles-around-it
  (doseq [end [170 155]
          :let [marks (prices (outside 95 end) 240 100)]]
    (is (= [[:1m (at 180) 2]] (history/windows held marks (at 240))))
    (is (= [:estimated -20 20 0] (shown (evaluate held marks (minutes [1 2]) 240))))
    (is (= 240000 (:observed-ms (evaluate held marks (minutes [1 2]) 240))) "each moment counts once")
    (is (= :partial (:coverage (evaluate held marks (minutes [1]) 240))))
    (is (= :partial (:coverage (evaluate held marks {} 240))))))

(deftest other-gaps-take-only-whole-candles
  (doseq [end [100 145]
          :let [start (- end (if (= end 100) 30 50))
                marks (prices (outside start end) 240 100)]]
    (is (= [] (history/windows held marks (at 240))) "too short to need one")
    (is (= [:boundary 0 0 (* 1000 (- end start))] (shown (evaluate held marks {} 240)))))
  (let [marks (prices (outside 95 210) 300 100)]
    (is (= [[:1m (at 180) 1]] (history/windows held marks (at 300))))
    (is (= [:estimated -20 20 55000] (shown (evaluate held marks (minutes [2]) 300))))))

(deftest candles-reaching-past-a-fill-or-the-present-stay-out
  (let [late (run-trade 1 100 [(fill 1 35000 0 1 100)])
        added (run-trade 2 100 [(fill 1 0 0 1 100) (fill 2 170000 1 1 100)])]
    (let [marks (prices #(>= % 110) 240 100)]
      (is (= [[:1m (at 120) 1]] (history/windows late marks (at 240))))
      (is (= [:estimated 25000] ((juxt :coverage :excluded-ms) (evaluate late marks (minutes [1]) 240)))))
    (is (= [[:1m (at 120) 1]] (history/windows added (prices (outside 95 170) 240 100) (at 240))))
    (is (= [[:1m (at 120) 1]] (history/windows held (prices (outside 95 165) 170 100) (at 172)))
        "the current minute is unfinished")
    (let [ahead (run-trade 2 100 [(fill 1 0 0 1 100) (fill 2 185000 1 1 100)])]
      (is (= [[:1m (at 120) 1]] (history/windows ahead (prices (outside 95 160) 170 100) (at 175)))
          "nor when a fill is stamped later than this clock"))
    (is (= [] (history/windows held (prices #(<= % 95) 170 100) (at 170)))
        "the gap has not ended")))

(deftest older-gaps-round-to-their-own-candles
  (let [now (+ start (* 4 24 vol/hour))
        through (quot (- now start) 1000)
        marks (prices (outside 130 470) through 100)]
    (is (= [[:3m (at 480) 2]] (history/windows held marks now)))
    (is (= [:estimated -20 20 0]
           (shown (history/evaluate held marks (bars :3m [120 300] 120 80 100) now nil))))))

(deftest a-gap-reaching-a-candle-limit-stays-complete
  (let [marks (prices (outside 95 170) (* 60 5002) 100)]
    (is (= :1m (ffirst (history/windows held marks (at (+ 95 (* 60 4998)))))))
    (doseq [seconds (map #(+ 95 (* 60 4998) %) [-65 -25 0 5 25 45 60 65 125])
            :let [now (at seconds)
                  candles (into {} (mapcat (fn [[step end n]]
                                             (let [width (if (= step :1m) 60 180)
                                                   end (quot (- end start) 1000)]
                                               (bars step (range (- end (* n width)) end width) 120 80 100))))
                                (history/windows held marks now))]]
      (is (contains? #{:estimated :boundary} (:coverage (history/evaluate held marks candles now nil)))
          (str seconds " seconds")))))

(def once-a-minute (prices #(or (< % 60) (= 35 (mod % 60))) 515 90))

(deftest a-price-a-minute-needs-one-request-and-counts-all-its-time
  (let [candles (bars :1m (range 0 540 60) 95 85 90)
        measured (juxt :coverage :observed-ms :underwater-ms :excluded-ms)]
    (is (= [[:1m (at 480) 7]] (history/windows held once-a-minute (at 520))))
    (is (= [:estimated 440000 440000 75000] (measured (evaluate held once-a-minute candles 520))))
    (is (= [:estimated 440000 380000 75000]
           (measured (evaluate held once-a-minute (into candles (bars :1m [120] 115 85 110)) 520)))
        "a candle that closed in profit was not under water")
    (is (= [:partial 55000 55000] (take 3 (measured (evaluate held once-a-minute {} 520)))))))

(deftest a-long-gap-is-not-held-back-by-short-ones
  (let [marks (into once-a-minute (map #(history/sample (at %) [(at %) 90]) (range 9000 9060 5)))]
    (is (= [[:1m (at 9000) 149]] (history/windows held marks (at 9055))))
    (is (= [[:1m (at 120) 1] [:1m (at 540) 2]]
           (history/windows held (prices #(or (<= % 35) (<= 170 % 425) (>= % 500)) 600 90) (at 600))))))

(deftest missing-candles-hide-only-the-gap-itself
  (let [marks (prices (outside 95 170) 240 100)
        gaps #(:gaps (evaluate held marks % 240))]
    (is (= [[(at 95) (at 170)]] (gaps {})))
    (is (= [[(at 120) (at 170)]] (gaps (minutes [1]))))
    (is (= [[(at 95) (at 120)]] (gaps (minutes [2])))))
  (let [partial (evaluate held (prices #(or (<= 35 % 45) (>= % 110)) 240 100) (minutes [0]) 240)]
    (is (= [:partial start start] ((juxt :coverage :coverage-start (comp :from :peak)) partial))
        "the chart starts no later than its best price")))
