(ns hyperopen.position-risk.analytics-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]))

(def scope ["mainnet" "alice"])
(def start 600000)
(defn fill [id ms start-position size price]
  {:coin "BTC" :tid id :time (+ start ms) :startPosition start-position :sz (abs size)
   :side (if (pos? size) "B" "A") :px price :fee (abs size) :feeToken "USDC"})

(defn position [size entry]
  {:coin "BTC" :szi size :entryPx entry})

(defn run-trade [q entry rows]
  (trade/reconcile scope (position q entry) rows nil))

(defn marks [prices]
  (vec (keep-indexed (fn [i price]
                       (let [at (+ start (* i 5000))]
                         (history/sample at [at price])))
                     prices)))

(defn near? [a b] (< (abs (- a b)) 1e-8))

(deftest long-and-short
  (doseq [[q mae mfe gross back pct] [[1 -4 12 5 7 (/ 700 12)] [-1 -12 4 -5 9 225]]]
    (let [t (run-trade q 100 [(fill 1 0 0 q 100)])
          series (marks [100 96 112 105])
          path (history/evaluate t series {} (+ start 15000) (peek series))]
      (is (= [mae mfe back] ((juxt :mae :mfe :giveback) path)))
      (is (near? pct (:giveback-pct path)))
      (is (= gross (:gross (trade/totals t {} nil 105 start))))
      (is (nil? (:giveback (history/evaluate t series {} (+ start 15000) nil)))))))

(deftest trimming-and-costs
  (let [a (assoc (fill 1 0 0 1 100) :fee 40 :builderFee 1)
        b (assoc (fill 2 5000 1 1 110) :fee -5)
        c (assoc (fill 3 10000 2 -1 120) :closedPnl 15 :fee 0)
        t (run-trade 1 105 [c b a a])
        costs {:cumFunding {:sinceOpen 80 :allTime 200}}]
    (is (= [start 105 15 35] ((juxt :opened-at :entry :realized :fees) t)))
    (is (= [15 30] ((juxt :unrealized :gross) (trade/totals t costs nil 120 start))))
    (is (= -15 (:net (trade/totals t costs nil 190 start))))
    (is (nil? (:net (trade/totals t {:cumFunding {:allTime 80}} nil 190 start))))
    (is (nil? (:fees (run-trade 1 100 [(assoc a :feeToken "HYPE")]))))
    (is (= 0 (:giveback (history/evaluate t (marks [100 120 120 120]) {} (+ start 15000)
                                         (peek (marks [100 120 120 120]))))))))

(deftest flips-resets-and-overlap
  (doseq [q [1 -1]]
    (let [opening (fill 1 0 0 (* 2 q) 100)
          reverse-fill (fill 2 5000 (* 2 q) (* -3 q) 120)
          t (run-trade (- q) 120 [opening reverse-fill])
          add (fill 3 10000 (- q) (- q) 110)
          later (run-trade (* -2 q) 115 [opening reverse-fill add])
          trim-fill (fill 4 15000 (* -2 q) q 115)
          p (position (- q) 115)]
      (is (= [(+ start 5000) 1 0 true] ((juxt :opened-at :fees :realized :flip?) t)))
      (is (nil? (:net (trade/totals t {:cumFunding {:sinceOpen 10}} nil 121 start))))
      (is (nil? (trade/reconcile scope p [trim-fill] later)))
      (is (= (:key t) (:key (trade/reconcile scope p [add trim-fill] later))))
      (is (nil? (trade/reconcile ["mainnet" "bob"] p [add trim-fill] later)))
      (is (nil? (run-trade (- q) 119 [reverse-fill])))
      (is (nil? (run-trade (- q) 120 [reverse-fill (assoc reverse-fill :tid 3)]))))))

(deftest custody-of-time-and-peak
  (let [t (run-trade 1 100 [(fill 1 0 0 1 100)])
        evaluate #(history/evaluate t (marks %) {} (+ start 20000) nil)
        reminder (controls/reminder t 240 "r1")]
    (is (= 10000 (:underwater-ms (evaluate [100 98 99 100 101]))))
    (is (= 0 (:underwater-ms (evaluate [100 98 nil 100 101]))))
    (is (= (+ start 5000) (get-in (evaluate [100 110 110 110 105]) [:peak :at])))
    (is (= 1080000 (- (:deadline reminder) (+ start (* 222 60000)))))
    (is (controls/due? t reminder (+ start (* 252 60000))))
    (is (not (controls/due? t (assoc reminder :delivered "r1") (+ start (* 252 60000)))))
    (is (not (controls/due? (assoc t :key [:new]) reminder (+ start (* 252 60000)))))
    (is (= {:giveback 2002 :giveback-pct nil} (trade/giveback 2 100000 -2000)))
    (is (nil? (:giveback-pct (trade/giveback 50 100000 -5))))
    (is (= 150 (:giveback-pct (trade/giveback 100 100000 -50))))
    (is (= {:giveback 25 :giveback-pct nil} (trade/giveback 0 100000 -25)))))

(deftest candle-boundaries
  (let [t (run-trade -1 100 [(fill 1 0 0 -1 100)])
        bar (fn [at high low] (history/candle :1m {:t at :h high :l low :c 100}))
        candles {[:1m start] (bar start 120 80)
                 [:1m (+ start 60000)] (bar (+ start 60000) 103 95)}
        now (+ start 120000)
        complete (history/evaluate t [] candles now nil)
        late (run-trade -1 100 [(fill 1 50000 0 -1 100)])
        boundary (history/evaluate late [] candles now nil)
        changed (run-trade -2 100 [(fill 1 0 0 -1 100) (fill 2 55000 -1 -1 100)])
        corrected (history/evaluate changed [] candles now nil)]
    (is (= [:estimated -20 20] ((juxt :coverage :mae :mfe) complete)))
    (is (= [10000 -3 5] ((juxt :excluded-ms :mae :mfe) boundary)))
    (is (= :partial (:coverage corrected)))
    (is (nil? (:mae corrected)))
    (is (= 10 (get-in corrected [:peak :best])))
    (is (= :partial (:coverage (history/evaluate t [] (dissoc candles [:1m start]) now nil))))
    (is (= :3m (history/interval-for (* 4 24 vol/hour) 0)))
    (is (= :15m (history/interval-for (* 18 24 vol/hour) 0)))
    (is (nil? (history/interval-for (* 60 24 vol/hour) 0)))))

(deftest completed-closes-and-forecast
  (let [now (* 1000 vol/hour)
        bars (mapv (fn [i] {:t (* i vol/hour) :c (js/Math.exp (* 0.01 i))}) (range 1000))
        forecast #(vol/forecast "mainnet" "BTC" % now)
        model (forecast (conj bars {:t now :c 0} (peek bars)))
        gap (forecast (conj bars {:t (* 799 vol/hour) :c 8}))
        stale (vol/forecast "mainnet" "BTC" (pop bars) (+ now 120001))]
    (is (near? 0.0001 (:hourly-variance model)))
    (is (near? (:annual model) (:realized-30d model)))
    (is (near? 0.000043449107 (vol/ewma-step 0.00004 0.02)))
    (is (number? (:realized-7d gap)))
    (is (nil? (:hourly-variance gap)))
    (is (= :stale (:status stale)))
    (is (nil? (:hourly-variance stale)))
    (is (nil? (:annual (forecast []))))))

(deftest adverse-distance
  (let [model {:hourly-variance 0.000064}]
    (doseq [[q l] [[1 95] [-1 105]]]
      (let [v (vol/valuation model q 100 l :cross)]
        (is (= 6.25 (:distance v)))
        (is (= 0.8 (:risk v)))
        (is (nil? (vol/valuation model q nil l :cross)))
        (is (nil? (:distance (vol/valuation model q 100 l nil))))
        (is (:crossed? (vol/valuation model q 100 100 :isolated)))))
    (is (nil? (vol/valuation {:hourly-variance 0} 1 100 95 :cross)))))

(deftest gross-sorting-and-unknowns
  (let [rows [{:row-key "x" :analytics {:giveback 7.005 :giveback-pct 1}}
              {:row-key "y" :analytics {:giveback 7.004 :giveback-pct 250}}
              {:row-key "z"}]
        order #(mapv :row-key (controls/sort-rows rows {:direction % :column :giveback}))]
    (is (= ["x" "y" "z"] (order :desc)))
    (is (= ["y" "x" "z"] (order :asc)))))

(deftest ledger-sign-and-coverage
  (doseq [side [1 -1]]
    (let [t (run-trade side 100 [(fill 2 5000 (* -2 side) (* 3 side) 100)])
          row {:time-ms vol/hour :payment-usdc-raw (* side -3) :position-size-raw side :coin "BTC"}
          now (+ vol/hour 2000)
          ledger {:from start :through now :rows [row]}
          totals #(trade/totals t {:cumFunding {:sinceOpen 55}} % 100 now)]
      (is (= (* side -3) (:funding (totals ledger))))
      (is (= (- (* side -3) 1) (:net (totals ledger))))
      (is (nil? (:net (totals (assoc ledger :rows [])))))
      (is (nil? (:net (totals (update ledger :rows conj row)))))
      (is (nil? (:funding (totals (assoc ledger :rows [(assoc row :position-size-raw (- side))]))))))))

(deftest compacted-replay-corrections-and-handoff
  (let [t (run-trade 1 100 [(fill 1 0 0 1 100)])
        series (marks (take 29 (cycle [100 98 99 111 104])))
        now (+ start 140000)
        original (history/evaluate t series {} now nil)
        compacted (history/compact (:points original) now)
        restored (history/evaluate t (conj compacted (peek series)) {} now nil)
        fields (juxt :mae :mfe :peak-notional :underwater-ms :observed-ms)
        corrected (run-trade 2 100 [(fill 1 0 0 1 100) (fill 2 55000 1 1 100)])
        handoff (drop 12 series)
        bar #(history/candle :1m {:t % :h 500 :l 1 :c 100})
        overlapping {[:1m start] (bar start) [:1m (+ start 60000)] (bar (+ start 60000))}]
    (is (= (fields original) (fields restored)))
    (is (= :partial (:coverage (history/evaluate corrected compacted {} now nil))))
    (is (= 222 (:peak-notional (history/evaluate corrected series {} now nil))))
    (is (= 11 (:mfe (history/evaluate t series overlapping now nil))))
    (is (= 400 (:mfe (history/evaluate t handoff overlapping now nil))))
    (is (= 1 (count (filter #(= :1m (:source %))
                            (:points (history/evaluate t handoff overlapping now nil))))))))

(deftest same-time-fill-continuity
  (let [opening (fill 5 0 0 1 100)
        more (fill 6 0 1 1 110)
        reopened (fill 7 8000 0 1 100)
        prior (run-trade 1 100 [opening])]
    (is (= [5 6] (mapv :id (:chain (run-trade 2 105 [more opening])))))
    (is (nil? (run-trade 1 100 [opening (assoc opening :px 110)])))
    (is (not= (:key prior) (:key (trade/reconcile scope (position 1 100) [reopened] prior))))
    (is (nil? (history/sample start [(inc start) 105])))
    (is (nil? (history/sample start [(- start 10001) 105])))))
