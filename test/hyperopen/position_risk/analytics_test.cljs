(ns hyperopen.position-risk.analytics-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.hip3 :as hip3]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.spot :as spot]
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

(deftest only-an-expanded-position-in-the-current-account-requests-history
  (let [account {:wallet {:address "0x1111111111111111111111111111111111111111"}}
        state (assoc account :account-info
                     {:selected-tab :positions
                      :positions {:expanded-risk "xyz:GOLD" :risk? true
                                  :expanded-scope (controls/scope account)}})
        selected (fn [k v] (assoc-in state (conj controls/path k) v))]
    (is (= "xyz:GOLD" (controls/expanded-coin state)))
    (is (= "BTC" (controls/expanded-coin (selected :expanded-risk ["mainnet" "alice" :base "BTC" 123 :long]))))
    (is (nil? (controls/expanded-coin (selected :expanded-risk nil))))
    (is (nil? (controls/expanded-coin (selected :risk? false))))
    (is (nil? (controls/expanded-coin (assoc-in state [:account-info :selected-tab] :balances))))
    (is (nil? (controls/expanded-coin (assoc state :network :testnet))))
    (is (nil? (controls/expanded-coin (assoc-in state [:wallet :address] "0x2222222222222222222222222222222222222222"))))))

(deftest reuse-previously-fetched-price-history
  (let [window [:1m 300000 5]
        cached {[:1m 0] {} [:1m 60000] {} [:1m 240000] {}}]
    (is (= window (history/uncached-window nil window)))
    (is (= [:1m 240000 2] (history/uncached-window cached window)))
    (is (nil? (history/uncached-window cached [:1m 120000 2])))))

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

(deftest weighted-entries-respect-market-precision
  (doseq [side [1 -1] coin ["ETH" "xyz:NVDA"]]
    (let [rows (mapv #(assoc % :coin coin)
                     [(fill 1 0 0 side 100)
                      (fill 2 5000 side (* side 2) 101)
                      (fill 3 10000 (* side 3) (- side) 103)])
          p {:coin coin :szi (* side 2) :entryPx "100.66" :szDecimals 4}
          replay #(trade/reconcile scope %1 %2 nil)
          t (replay p rows)]
      (is (= start (:opened-at t)))
      (is (near? (/ 302 3) (:entry t)))
      (is (= 3 (count (:segments t))))
      (is (nil? (replay (assoc p :szDecimals 3) rows)))
      (is (nil? (replay (dissoc p :szDecimals) rows)))
      (is (nil? (replay (assoc p :entryPx "100.65") rows)))
      (is (nil? (replay (assoc p :entryPx "100.99") (assoc-in rows [0 :px] 101))))
      (is (nil? (replay p (subvec rows 1))))
      (is (nil? (replay p (assoc-in rows [1 :startPosition] 0))))
      (is (nil? (replay (assoc p :szi side :entryPx "100.001") [(first rows)]))))))

(deftest observed-window-excursions-for-an-older-position
  (let [t (run-trade 1 100 [(fill 1 0 0 1 100)])
        now (* 124 24 vol/hour)
        width (* 15 history/minute)
        start-of-window (- now (* 4998 width))
        candle (fn [time] (history/candle :15m {:t time :h 95 :l 80 :c 90}))
        bars (into {} (map (fn [at] [[:15m at] (candle at)]) (range start-of-window now width)))
        path (history/evaluate t [] bars now nil)
        priced (history/with-current path t 87 now)
        later (history/with-current path t 105 now)]
    (is (= [[:15m now 4998]] (history/windows t [] now)))
    (is (= [:partial start-of-window] ((juxt :coverage :coverage-start) path)))
    (is (= 4998 (count (:points path))))
    (is (= (* 4998 width) (:underwater-ms path)))
    (is (every? nil? ((juxt :mae :mfe :giveback) priced)))
    (is (= [-20 0 8 nil] ((juxt :mae :mfe :giveback :giveback-pct) (:observed priced))))
    (is (= [5 0] ((juxt :mfe :giveback) (:observed later))))
    (is (= [-20 10 nil] ((juxt :mae :mfe :giveback) (:observed (history/with-last-price path t {:mark 110 :at now})))))
    (is (nil? (:observed (history/evaluate t [] {} now nil))))))

(deftest the-last-live-price-widens-the-path-without-reordering-it
  (let [t {:segments [{:at 0 :id 1 :q 1 :entry 100 :realized 0}] :opened-at 0}
        path (history/evaluate t [(history/sample 5000 [5000 100]) (history/sample 10000 [10000 90])] {} 10000 nil)
        seen (fn [mark at] (history/with-last-price path t {:mark mark :at at}))
        times #(map :at (:points %))]
    (is (= [-10 0] ((juxt :mae :mfe) path)))
    (is (= [-10 50 nil] ((juxt :mae :mfe :giveback) (seen 150 7000))))
    (is (= [-40 0] ((juxt :mae :mfe) (seen 60 12000))))
    (is (= [-10 0] ((juxt :mae :mfe) (seen 95 12000))))
    (is (= [(times path) 10000] [(times (seen 150 7000)) (:as-of (seen 150 7000))]))
    (is (= [(concat (times path) [12000]) 12000] [(times (seen 60 12000)) (:as-of (seen 60 12000))]))
    (is (= 15000 (:as-of (history/with-last-price (assoc path :as-of 15000) t {:mark 95 :at 12000}))))))

(deftest following-ignores-prices-from-before-the-latest-fill
  (let [t {:segments [{:at 5000 :id 1 :q 1 :entry 100 :realized 0} {:at 12000 :id 2 :q 2 :entry 100 :realized 0}]
           :opened-at 5000}
        marks [(history/sample 10000 [10000 100]) (history/sample 15000 [15000 101])]
        path (assoc (history/evaluate t marks {} 15000 nil) :evaluated-at 15000)
        follow (fn [received] (history/follow path t (conj marks (history/sample 20000 [received 150])) 20000))]
    (is (= 100 (:mfe (follow 12000))))
    (is (= 2 (:mfe (follow 11999))))))

(deftest following-measures-gaps-from-the-last-price-in-the-path
  (let [t {:segments [{:at 0 :id 1 :q 1 :entry 100 :realized 0}] :opened-at 0}
        path (fn [last-price] {:evaluated-at 960000 :coverage :estimated :coverage-start 0
                               :points [{:at 0 :from 0} last-price]})
        coverage (fn [last-price at]
                   (:coverage (history/follow (path last-price) t [(history/sample at [at 100])] at)))
        mark {:at 910000 :from 910000 :source :mark}
        bar (fn [width] {:at 900000 :from (- 900000 width) :source :bar})]
    (is (= :estimated (coverage mark 965000)))
    (is (= :partial (coverage mark 970000)) "no price for 50 seconds before the row closed and 10 after")
    (is (= :partial (coverage (bar 60000) 965000)))
    (is (= :estimated (coverage (bar 900000) 965000)) "the latest long candle has not finished yet")
    (is (= :partial (coverage (bar 900000) 1800000)))
    (let [t2 (history/follow (path mark) t [(history/sample 965000 [965000 100])] 965000)]
      (is (= 965000 (:through t2)))
      (is (= t2 (history/follow t2 t [(history/sample 965000 [965000 900])] 970000)) "a price counts once")
      (is (= :partial (:coverage (history/follow t2 t [(history/sample 970000 [970000 100])
                                                       (history/sample 1040000 [1040000 100])] 1040000)))))))

(deftest following-a-path-matches-evaluating-it-again
  (let [prices [100 103 98 99 140 101 60 97 102 105 100 99]
        marks (vec (map-indexed (fn [i price] (history/sample (* 5000 (inc i)) [(* 5000 (inc i)) price])) prices))
        t {:segments [{:at 5000 :id 1 :q 2 :entry 100 :realized 3}] :opened-at 5000}
        shown (juxt :mae :mfe :peak-notional :coverage)
        whole #(history/evaluate t (subvec marks 0 %) {} (* 5000 %) nil)
        followed (fn [from step]
                   (reduce (fn [path n] (history/follow path t (subvec marks 0 n) (* 5000 n)))
                           (assoc (whole from) :evaluated-at (* 5000 from))
                           (concat (range (+ from step) 12 step) [12 12])))]
    (doseq [from [2 4 5 8] step [1 3]]
      (is (= (shown (whole 12)) (shown (followed from step))) [from step]))))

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

(deftest delta-one-market-identity
  (doseq [[asset market expected]
          [["BTC" nil "BTC"]
           ["xyz:GOLD" {:market-type :perp :dex "xyz"} "xyz:GOLD"]
           ["GOLD" {:market-type :perp :dex "xyz"} "xyz:GOLD"]
           ["hyna:BTC" nil "hyna:BTC"]
           ["xyz:GOLD" {:coin "xyz:GOLD" :dex "other"} nil]
           ["BTC" {:coin "xyz:BTC" :dex "xyz"} nil]
           ["@107" {:market-type :spot :symbol "HYPE/USDC"} "@107"]
           ["HYPE/USDC" {:market-type :spot :idx 107} "@107"]
           ["PURR/USDC" {:market-type :spot :idx 0} "PURR/USDC"]
           ["HYPE/USDC" nil nil]
           ["@107" {:market-type :perp} nil]
           ["HYPE" {:market-type :option} nil]
           ["#201" nil nil] ["+201" nil nil] ["outcome:123" nil nil]
           ["xyz:BTC" {:market-type :outcome} nil]
           [" " nil nil] [nil nil nil]]]
    (is (= expected (vol/market-coin asset market)) (str asset " " market))))

(deftest forecasts-stay-on-their-own-venue-and-pair
  (let [now (* 721 vol/hour)
        bars (fn [coin] (mapv (fn [i] {:t (* i vol/hour) :c (+ 100 i) :s coin :i "1h"}) (range 721)))
        model (fn [coin] (vol/forecast "mainnet" coin (bars coin) now))]
    (doseq [[coin venue] [["BTC" :base] ["xyz:BTC" "xyz"] ["hyna:BTC" "hyna"]
                          ["@107" :spot] ["PURR/USDC" :spot]]]
      (let [result (model coin)]
        (is (= ["mainnet" venue coin :1h now :ewma-v1 72] (:key result)))
        (is (= :ready (:status result)))
        (is (every? number? ((juxt :annual :realized-7d :realized-30d) result)))))
    (is (nil? (:annual (vol/forecast "mainnet" "xyz:BTC" (bars "BTC") now))))
    (is (nil? (:annual (vol/forecast "mainnet" "@107" (bars "@108") now))))
    (is (nil? (:annual (vol/forecast "mainnet" "BTC" (assoc-in (bars "BTC") [700 :i] "1m") now))))))

(deftest named-position-volatility-uses-only-fresh-data
  (let [position {:coin "GOLD" :szi "-2" :positionValue "200" :liquidationPx "105"
                  :leverage {:type "isolated"}}
        snapshot {:time start :assetPositions [{:position position}]}
        rows (hip3/positions snapshot {"xyz" snapshot "other" snapshot})
        row (get rows "xyz:GOLD")
        p (assoc (:position row) :snapshot-at (:at row))
        later (+ start 12000)]
    (is (= #{"xyz:GOLD" "other:GOLD"} (set (keys rows))))
    (is (= 100 (hip3/live-mark p nil start true)))
    (is (= 110 (hip3/live-mark p [later 110] later true)))
    (is (nil? (hip3/live-mark p nil later true)))
    (is (nil? (hip3/live-mark p [start 100] start false)))))

(deftest named-venue-replay-keeps-the-instrument-and-fee-units
  (let [p {:coin "xyz:NVDA" :quote "USDH" :szi 1 :entryPx 105 :cumFunding {:sinceOpen "3"}}
        rows (mapv #(assoc % :coin "xyz:NVDA" :feeToken "USDH")
                   [(fill 1 0 0 1 100) (fill 2 1000 1 1 110) (fill 3 2000 2 -1 125)])
        t (trade/reconcile scope p (conj rows (assoc (peek rows) :coin "other:NVDA" :px 50)) nil)
        mixed (trade/reconcile scope p (assoc-in rows [0 :feeToken] "HYPE") nil)]
    (is (= [start 105 20 3] ((juxt :opened-at :entry :realized :fees) t)))
    (is (= (conj scope "xyz" "xyz:NVDA" 1 :long) (:key t)))
    (is (= 29 (:net (trade/totals t p nil 120 start))))
    (is (= {"USDH" 2 "HYPE" 1} (:fee-totals mixed)))
    (is (nil? (:net (trade/totals mixed p nil 120 start))))
    (is (nil? (trade/reconcile scope (assoc p :coin "other:NVDA") rows nil)))))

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

(deftest holding-selection-belongs-to-the-current-account-even-before-replay
  (let [account {:wallet {:address "0x1111111111111111111111111111111111111111"}}
        actions (controls/action account :holding "HYPE")
        state (reduce (fn [s [path value]] (assoc-in s path value)) account (second (first actions)))]
    (is (= "HYPE" (controls/selected-holding state)))
    (is (nil? (controls/selected-holding (assoc state :network :testnet))))
    (is (nil? (controls/selected-holding
               (assoc-in state [:wallet :address] "0x2222222222222222222222222222222222222222"))))))

(def spot-state
  {:spot {:meta {:tokens [{:index 0 :name "USDC"} {:index 1 :name "HYPE"} {:index 2 :name "USDH"}]
                 :universe [{:name "@9" :tokens [1 2]} {:name "@2" :tokens [1 0]}]}
          :clearinghouse-state {:balances [{:coin "HYPE" :token 1 :total "1" :entryNtl "101"}]}}})

(defn spot-fill [id offset before size price]
  (assoc (fill id offset before size price) :coin "@2" :fee "0"))

(deftest spot-holding-average-cost-and-transfers
  (let [holding (spot/lookup spot-state "HYPE")
        a (spot-fill 1 0 0 2 100)
        b (spot-fill 2 5000 2 1 130)
        c (spot-fill 3 10000 3 -1 150)
        transfer {:time (+ start 15000) :hash "out" :delta {:type "spotTransfer" :user "alice"
                                                            :destination "bob" :token "HYPE" :amount "1"}}
        current (spot/reconcile scope holding [b a c a (fill 11 4000 0 1 10)] {:rows [transfer]})
        path (history/evaluate current (marks [100 90 150 120 140 120]) {} (+ start 25000) nil)]
    (is (= ["@2" "USDC" 101 #{"@2" "@9"}] ((juxt :coin :quote :entryPx :pairs) holding)))
    (is (= [1 110 40 start] ((juxt :q :entry :realized :opened-at) current)))
    (is (= [2 3 2 1] (mapv :q (:segments current))))
    (is (= 50 (:gross (trade/totals current {} nil 120 start))))
    (is (= 50 (:p (peek (:points path)))))
    (is (nil? (spot/lookup spot-state "USDC")))
    (is (not (spot/eligible? "HYPE" "0")))
    (is (not (spot/eligible? "#123" "1")))
    (is (:reason (spot/reconcile scope holding [a b c] {:rows []})))
    (is (:reason (spot/reconcile scope holding [a b c] {:rows [(assoc-in transfer [:delta :user] "bob")]})))
    (is (:reason (spot/reconcile scope holding [a b c] {:rows [transfer] :partial? true})))))

(deftest spot-fee-currencies-and-reopening
  (let [holding (spot/lookup spot-state "HYPE")
        a (assoc (spot-fill 1 0 0 1 100) :feeToken "HYPE" :fee "0.1")
        b (assoc (spot-fill 2 1000 0.9 0.1 100) :fee "1")
        c (spot-fill 3 2000 1 -1 120)
        d (spot-fill 4 3000 0 1 90)
        replay #(spot/reconcile scope holding % {:rows []})
        t (replay [a b])
        reopened (replay [a b c d])]
    (is (= 111 (:entry t)))
    (is (= {"HYPE" 0.1 "USDC" 1} (:fee-totals t)))
    (is (= [90 0 (+ start 3000)] ((juxt :entry :realized :opened-at) reopened)))
    (is (not= (:key t) (:key reopened)))
    (is (:reason (replay [d (assoc d :px 200)])))
    (is (= {:reason spot/unpriced-transfer :opened-at start}
           (spot/reconcile scope holding []
                           {:rows [{:time start :delta {:token "HYPE:0x123" :type "send" :amount "1"
                                                       :user "bob" :destination "alice"}}]})))
    (is (:reason (replay [(assoc d :coin "@9")])))
    (is (:reason (replay [(assoc d :feeToken "USDH" :fee 1)])))
    (is (:reason (replay [(assoc d :startPosition 4)])))
    (is (:reason (replay [])))))
