(ns hyperopen.pnl-share.round-trips-test
  (:require [cljs.test :refer [deftest is testing]]
            [hyperopen.pnl-share.round-trips :as round-trips]))

(defn- fill
  [tid time side size start price & [closed-pnl coin]]
  {:coin (or coin "BTC")
   :tid tid
   :time time
   :side side
   :sz (str size)
   :startPosition (str start)
   :px (str price)
   :closedPnl (str (or closed-pnl 0))})

(defn- trips
  [rows]
  (round-trips/closed-round-trips rows :tid))

(defn- close-to?
  [expected actual]
  (< (js/Math.abs (- expected actual)) 1e-9))

(deftest a-simple-long-round-trip
  (let [[trip :as all] (trips [(fill 1 1000 "B" 2 0 100)
                               (fill 2 5000 "A" 2 2 110 20)])]
    (is (= 1 (count all)))
    (is (= :long (:side trip)))
    (is (= 1000 (:opened-ms trip)))
    (is (= 5000 (:closed-ms trip)))
    (is (close-to? 100 (:entry-px trip)))
    (is (close-to? 110 (:exit-px trip)))
    (is (close-to? 2 (:size trip)))
    (is (close-to? 20 (:realized-pnl trip)))
    (is (close-to? 10 (:return-percent trip))
        "return is realized P&L over entry notional, with no leverage applied")
    (is (= [2] (:close-fill-ids trip)))))

(deftest scaling-in-and-out-averages-both-sides
  (let [[trip] (trips [(fill 1 1000 "A" 1 0 200)
                       (fill 2 2000 "A" 3 -1 180)
                       (fill 3 3000 "B" 2 -4 170 30)
                       (fill 4 4000 "B" 2 -2 150 70)])]
    (is (= :short (:side trip)))
    (is (close-to? 185 (:entry-px trip)) "(200 + 3 x 180) / 4")
    (is (close-to? 160 (:exit-px trip)) "(2 x 170 + 2 x 150) / 4")
    (is (close-to? 100 (:realized-pnl trip)))
    (is (close-to? (* 100 (/ 100 740)) (:return-percent trip)))
    (is (= [3 4] (:close-fill-ids trip)))))

(deftest realized-pnl-matches-the-price-difference-when-closedpnl-is-consistent
  (let [[trip] (trips [(fill 1 1000 "B" 1.5 0 2000)
                       (fill 2 2000 "B" 0.5 1.5 2100)
                       (fill 3 3000 "A" 1 2 2200 175)
                       (fill 4 4000 "A" 1 1 1900 -125)])
        entry-notional (* (:entry-px trip) (:size trip))
        exit-notional (* (:exit-px trip) (:size trip))]
    (is (close-to? (- exit-notional entry-notional) (:realized-pnl trip)))))

(deftest a-flip-closes-one-round-trip-and-opens-the-next
  (let [[long-trip short-trip :as all]
        (trips [(fill 1 1000 "B" 1 0 100)
                (fill 2 2000 "A" 3 1 120 20)
                (fill 3 3000 "B" 2 -2 110 20)])]
    (is (= 2 (count all)))
    (is (= :long (:side long-trip)))
    (is (close-to? 1 (:size long-trip)) "only the closing part of the flip belongs to the long")
    (is (close-to? 120 (:exit-px long-trip)))
    (is (= [2] (:close-fill-ids long-trip)))
    (is (= :short (:side short-trip)))
    (is (= 2000 (:opened-ms short-trip)))
    (is (close-to? 120 (:entry-px short-trip)) "the flip opens the short at its own price")
    (is (close-to? 2 (:size short-trip)))
    (is (= [3] (:close-fill-ids short-trip)))))

(deftest same-millisecond-fills-are-ordered-by-position-not-arrival
  (let [[trip] (trips [(fill 1 1000 "B" 1 0 100)
                       (fill 3 2000 "A" 0.4 0.4 105 2)
                       (fill 2 2000 "A" 0.6 1 104 2.4)])]
    (is (some? trip))
    (is (= [2 3] (:close-fill-ids trip)))))

(deftest an-opening-order-that-swept-the-book-is-chained-even-when-listed-newest-first
  (let [[trip :as all] (trips [(fill 3 5000 "A" 3 3 110 30)
                               (fill 2 1000 "B" 2 1 101)
                               (fill 1 1000 "B" 1 0 100)])]
    (is (= 1 (count all)))
    (is (= 1000 (:opened-ms trip)))
    (is (close-to? (/ 302 3) (:entry-px trip)))))

(deftest a-gap-in-the-chain-drops-the-round-trip
  (testing "a missing fill between open and close"
    (is (empty? (trips [(fill 1 1000 "B" 2 0 100)
                        (fill 3 3000 "A" 1 1 110 10)]))))
  (testing "a position already open when the history starts"
    (is (empty? (trips [(fill 1 1000 "A" 1 1 110 10)])))))

(deftest the-next-round-trip-after-a-gap-still-counts
  (let [all (trips [(fill 1 1000 "A" 1 3 110 10)
                    (fill 2 2000 "B" 1 0 100)
                    (fill 3 3000 "A" 1 1 90 -10)])]
    (is (= 1 (count all)))
    (is (= 2000 (:opened-ms (first all))))))

(deftest an-open-position-has-no-round-trip-yet
  (is (empty? (trips [(fill 1 1000 "B" 2 0 100)
                      (fill 2 2000 "A" 1 2 110 10)]))))

(deftest a-close-without-closed-pnl-cannot-be-summarised
  (is (empty? (trips [(fill 1 1000 "B" 1 0 100)
                      (assoc (fill 2 2000 "A" 1 1 110) :closedPnl nil)]))))

(deftest spot-and-outcome-fills-are-ignored
  (is (empty? (trips [(fill 1 1000 "B" 1 0 100 0 "@107")
                      (fill 2 2000 "A" 1 1 110 10 "@107")
                      (fill 3 1000 "B" 1 0 1 0 "PURR/USDC")
                      (fill 4 2000 "A" 1 1 2 1 "PURR/USDC")
                      (fill 5 1000 "B" 1 0 0.5 0 "#12")
                      (fill 6 2000 "A" 1 1 0.6 0.1 "#12")]))))

(deftest coins-are-walked-independently
  (let [all (trips [(fill 1 1000 "B" 1 0 100 0 "BTC")
                    (fill 2 1500 "A" 5 0 10 0 "xyz:NVDA")
                    (fill 3 2000 "A" 1 1 110 10 "BTC")
                    (fill 4 2500 "B" 5 -5 9 5 "xyz:NVDA")])]
    (is (= #{"BTC" "xyz:NVDA"} (set (map :coin all))))))

(deftest duplicate-rows-count-once
  (let [open (fill 1 1000 "B" 1 0 100)
        close (fill 2 2000 "A" 1 1 110 10)
        [trip :as all] (trips [open close open close])]
    (is (= 1 (count all)))
    (is (close-to? 10 (:realized-pnl trip)))))

(deftest float-noise-in-sizes-does-not-break-the-chain
  (let [all (trips [(fill 1 1000 "B" 0.1 0 100)
                    (fill 2 2000 "B" 0.2 0.1 100)
                    (fill 3 3000 "A" 0.3 0.3 101 0.3)])]
    (is (= 1 (count all)))))

(deftest every-closing-fill-finds-its-round-trip-by-id
  (let [rows [(fill 1 1000 "B" 2 0 100)
              (fill 2 2000 "A" 1 2 110 10)
              (fill 3 3000 "A" 1 1 120 20)]
        lookup (round-trips/round-trip-lookup [rows] :tid)
        trip-for #(round-trips/round-trip-for lookup % :tid)]
    (is (= #{2 3} (set (keys (:by-id lookup)))))
    (is (identical? (trip-for (nth rows 1)) (trip-for (nth rows 2))))
    (is (nil? (trip-for (first rows))) "an opening fill has no share card")))

(deftest a-row-from-another-store-matches-by-time-and-side
  (let [aggregated [(fill 10 1000 "B" 2 0 100)
                    (fill 11 3000 "A" 2 2 115 30)]
        per-trade [(fill 21 3000 "A" 0.5 2 115 7.5)]
        lookup (round-trips/round-trip-lookup [per-trade aggregated] :tid)
        trip (round-trips/round-trip-for lookup (first per-trade) :tid)]
    (is (some? trip)
        "a websocket row whose own store cannot rebuild the round trip still finds it")
    (is (= 1000 (:opened-ms trip)))))

(deftest a-flip-row-belongs-to-the-round-trip-it-closed
  (let [rows [(fill 1 1000 "B" 1 0 100)
              (fill 2 2000 "A" 3 1 120 20)
              (fill 3 3000 "B" 2 -2 110 20)]
        lookup (round-trips/round-trip-lookup [rows] :tid)
        by-time (update lookup :by-id empty)]
    (is (= :long (:side (round-trips/round-trip-for by-time (nth rows 1) :tid))))
    (is (= :short (:side (round-trips/round-trip-for by-time (nth rows 2) :tid))))))

(deftest the-same-round-trip-in-two-stores-counts-once
  (let [rows [(fill 1 1000 "B" 1 0 100)
              (fill 2 2000 "A" 1 1 110 10)]
        lookup (round-trips/round-trip-lookup [rows rows] :tid)]
    (is (= 1 (count (get-in lookup [:by-coin "BTC"]))))))

(deftest an-open-or-spot-row-matches-nothing
  (let [lookup (round-trips/round-trip-lookup [[(fill 1 1000 "B" 1 0 100)
                                                 (fill 2 2000 "A" 1 1 110 10)]]
                                               :tid)]
    (is (nil? (round-trips/round-trip-for lookup (fill 9 1500 "B" 1 1 105) :tid))
        "adding to a position closes nothing")
    (is (nil? (round-trips/round-trip-for lookup (fill 8 1500 "A" 1 1 105 5 "@107") :tid)))))
