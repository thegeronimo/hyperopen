(ns hyperopen.strategies.domain.evaluation-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.evaluation :as evaluation]
            [hyperopen.strategies.fixtures :as fixtures]))

(defn- near? [expected actual]
  (and (number? actual) (< (js/Math.abs (- expected actual)) 1e-9)))

(def expectation (:expectation fixtures/document))

(defn- run [id cycle-id state net & {:keys [realised intervention provenance]}]
  {:id id
   :cycle-id cycle-id
   :provenance (or provenance :paper)
   :state state
   :result {:gross-return-bps (+ net 4)
            :cost-bps 4
            :funding-bps 0
            :net-return-bps net
            :risk-intervention-bps (or intervention 0)
            :realised-cost-bps realised
            :allocated-usd 10000}})

(def runs
  [(run "r4" "2027-W04" :reconciled 40 :realised 4)
   (run "r1" "2027-W01" :reconciled 30 :realised 5)
   (run "r3" "2027-W03" :skipped 1000 :realised 99)
   (run "r2" "2027-W02" :reconciled -10 :realised 3 :intervention -5)
   (run "r5" "2027-W05" :aborted -500 :realised 99)
   (run "r6" "2027-W06" :holding 77 :realised 99)])

(deftest per-run-rows-test
  (let [rows (evaluation/per-run-rows runs)]
    (is (= ["2027-W01" "2027-W02" "2027-W04"] (mapv :cycle-id rows)) "sorted, skipped and unfinished ignored")
    (is (= [30 -10 40] (mapv :net-return-bps rows)))
    (is (= [30 20 60] (mapv :cumulative-net-bps rows)))
    (is (= ["r1" "r2" "r4"] (mapv :id rows)))
    (is (= 10000 (:allocated-usd (first rows))))))

(deftest sleeve-summary-test
  (let [s (evaluation/sleeve-summary runs expectation)]
    (is (= 3 (:runs s)))
    (is (= 20 (:mean-net-bps s)))
    (is (near? (/ 2 3) (:hit-rate s)))
    (is (= 60 (:cumulative-net-bps s)))
    (is (= -10 (:worst-run-bps s)))
    (is (near? (js/Math.sqrt 700) (:volatility-bps s)) "sample standard deviation")
    (is (= 4 (:mean-realised-cost-bps s)))
    (is (= 4 (:assumed-cost-bps s)))
    (is (near? (/ -5 60) (:share-from-risk-interventions s)))
    (is (near? 67.8 (:expected-cumulative-bps s)))
    (is (near? (/ (- 20 22.6) (/ (js/Math.sqrt 700) (js/Math.sqrt 3))) (:z-score s)))
    (is (true? (:inside-band? s)))))

(deftest sleeve-summary-band-test
  (testing "a record far below expectation is outside the band"
    (let [bad (mapv #(run (str "b" %) (str "2027-W1" %) :reconciled (if (even? %) -100 -110)) (range 6))
          s (evaluation/sleeve-summary bad expectation)]
      (is (< (:z-score s) -2))
      (is (false? (:inside-band? s)))))
  (testing "fewer than two runs has no volatility or z-score"
    (let [s (evaluation/sleeve-summary [(run "x" "2027-W01" :reconciled 10)] expectation)]
      (is (= 1 (:runs s)))
      (is (nil? (:volatility-bps s)))
      (is (nil? (:z-score s)))
      (is (nil? (:inside-band? s)))))
  (testing "no counted runs"
    (let [s (evaluation/sleeve-summary [(run "x" "2027-W01" :skipped 10)] expectation)]
      (is (= 0 (:runs s)))
      (is (nil? (:mean-net-bps s)))
      (is (nil? (:hit-rate s)))
      (is (= 0 (:cumulative-net-bps s)))
      (is (= 0 (:expected-cumulative-bps s))))))

(deftest paper-live-gap-test
  (let [live [(run "l1" "2027-W01" :reconciled 10 :realised 6 :provenance :live)
              (run "l2" "2027-W02" :reconciled 14 :realised 8 :provenance :live)
              (run "l3" "2027-W03" :skipped 999 :realised 99 :provenance :live)]
        gap (evaluation/paper-live-gap runs live)]
    (is (= -8 (:mean-net-gap-bps gap)) "live minus paper")
    (is (= 3 (:mean-realised-cost-gap-bps gap)))
    (is (= 3 (:paper-runs gap)))
    (is (= 2 (:live-runs gap))))
  (is (nil? (:mean-net-gap-bps (evaluation/paper-live-gap runs [])))))

(deftest review-rule-status-test
  (testing "shortfall 67.8 - 60 = 7.8 bps over three runs"
    (let [status (evaluation/review-rule-status runs expectation {:min-runs 3 :max-shortfall-bps 5})]
      (is (true? (:triggered? status)))
      (is (= 3 (:runs status)))
      (is (near? 7.8 (:shortfall-bps status)))))
  (testing "not enough runs"
    (is (false? (:triggered? (evaluation/review-rule-status runs expectation {:min-runs 4 :max-shortfall-bps 5})))))
  (testing "shortfall within the allowance"
    (is (false? (:triggered? (evaluation/review-rule-status runs expectation {:min-runs 3 :max-shortfall-bps 10})))))
  (testing "skipped runs never count toward the minimum"
    (is (= 3 (:runs (evaluation/review-rule-status runs expectation {:min-runs 1 :max-shortfall-bps 0}))))))
