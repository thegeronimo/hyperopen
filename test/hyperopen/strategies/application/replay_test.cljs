(ns hyperopen.strategies.application.replay-test
  "Replay walks the document's schedule over past zone weeks from hourly
  candles: the worked example's four moves give a reconciled run per week
  with four eligible rows, and week anchors are whole zone weeks before now."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.application.replay :as replay]
            [hyperopen.strategies.fixtures :as fixtures]))

(def ^:private day-ms 86400000)
(def ^:private week-ms (* 7 day-ms))
(def ^:private hour-ms fixtures/hour-ms)

(def ^:private moves {"xyz:A" 1.02 "xyz:B" 1.005 "xyz:C" 0.995 "xyz:D" 0.98})
(def ^:private exits {"xyz:A" 101.0 "xyz:B" 100.5 "xyz:C" 99.8 "xyz:D" 99.0})

(def ^:private markets
  (into {} (map (fn [row] [(:coin row) (:market row)])) fixtures/worked-example-rows))

(def ^:private sleeve
  {:id "sleeve-1" :strategy-id :weekend-reversal :strategy-version 1
   :allocated-usd fixtures/worked-example-gross-usd
   :parameters fixtures/worked-example-parameters})

(def ^:private now-ms (:monday-09-00 fixtures/january))

(defn- weekend-prices
  [coin week-offset-ms]
  (let [{:keys [friday-16-00 saturday-11-00 sunday-20-00]} fixtures/january]
    {(+ friday-16-00 week-offset-ms) 100.0
     (+ saturday-11-00 week-offset-ms) (* 100.0 (get moves coin))
     (+ sunday-20-00 week-offset-ms) (get exits coin)}))

(defn- hourly-candles
  [coin from-ms to-ms]
  (let [prices (merge (weekend-prices coin 0) (weekend-prices coin (- week-ms)))]
    (mapv (fn [t]
            (let [px (str (get prices t 100.0))]
              {:t t :T (+ t hour-ms -1) :s coin :i "1h" :o px :c px :h px :l px :v "10.0" :n 25}))
          (range from-ms to-ms hour-ms))))

(def ^:private candles
  (into {}
        (map (fn [coin] [coin (hourly-candles coin (- now-ms (* 3 week-ms)) now-ms)]))
        (keys moves)))

(deftest week-anchors-are-whole-weeks-before-now-test
  (let [anchors (replay/week-anchors fixtures/document now-ms 3)]
    (is (= 3 (count anchors)))
    (is (= [week-ms week-ms] (mapv - (rest anchors) anchors)) "7 days apart in EST")
    (is (< (last anchors) (:friday-16-00 fixtures/january) (+ (last anchors) week-ms))
        "the last anchor is the week before now, containing the January weekend")
    (is (< (+ (last anchors) week-ms) now-ms))
    (testing "a week across the November DST change is still re-anchored to Monday 00:00 ET"
      (let [nov (replay/week-anchors fixtures/document 1794600000000 2)]
        (is (= 2 (count nov)))
        (is (= (+ week-ms hour-ms) (- (second nov) (first nov))))))))

(deftest replay-runs-reconcile-the-worked-example-test
  (let [anchors (replay/week-anchors fixtures/document now-ms 2)
        runs (replay/replay-runs {:document fixtures/document :sleeve sleeve :candles candles
                                  :markets markets :week-anchors anchors :now-ms now-ms})]
    (is (= 2 (count runs)))
    (doseq [run runs]
      (is (= :reconciled (:state run)))
      (is (= :replay (:provenance run)))
      (is (= 4 (count (filter :eligible? (:signal-table run)))))
      (is (= 4 (count (get-in run [:fills :entry]))) "every eligible row fills on candle-only snapshots")
      (is (js/isFinite (get-in run [:result :net-return-bps])))
      (is (not (zero? (get-in run [:result :gross-return-bps])))))
    (testing "the snapshots read the candle opens"
      (let [run (last runs)
            row (some #(when (= "xyz:A" (:coin %)) %) (:signal-table run))]
        (is (= (:monday-09-00 fixtures/january) (+ (:cycle-start-ms run) week-ms (* 9 hour-ms))))
        (is (= 100 (:reference-mid row)))
        (is (= 102 (:signal-mid row)))
        (is (neg? (:target-usd row)) "the biggest riser is shorted")
        (is (= :reconstructed (get-in run [:snapshots :signal "xyz:A" :provenance])))
        (is (= 101 (get-in run [:exit-px "xyz:A"])))))
    (is (= (mapv :id runs) (distinct (mapv :id runs))) "one run id per week")))

(deftest replay-sizes-an-unallocated-sleeve-at-the-reference-test
  (let [anchors (replay/week-anchors fixtures/document now-ms 1)
        runs (replay/replay-runs {:document fixtures/document :sleeve (assoc sleeve :allocated-usd 0) :candles candles
                                  :markets markets :week-anchors anchors :now-ms now-ms})
        run (first runs)]
    (is (= replay/reference-allocated-usd (:allocated-usd run)))
    (is (not (zero? (get-in run [:result :gross-return-bps]))))
    (is (= sleeve (replay/replay-sleeve sleeve)) "an allocated sleeve replays as itself")))

(deftest replay-stops-at-a-terminal-state-test
  (let [anchors (replay/week-anchors fixtures/document now-ms 1)
        [run] (replay/replay-runs {:document fixtures/document :sleeve sleeve :candles {}
                                   :markets markets :week-anchors anchors :now-ms now-ms})]
    (is (= :skipped (:state run)) "no candles means no eligible markets")
    (is (not (contains? (:steps-done run) :entry)))))
