(ns hyperopen.strategies.domain.schedule-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.schedule :as schedule]
            [hyperopen.strategies.fixtures :as fixtures]))

(def weekend-schedule (:schedule fixtures/document))
(def zone (:zone weekend-schedule))

(defn- instant [anchor id]
  (schedule/step-instant-ms weekend-schedule anchor (schedule/step-by-id weekend-schedule id)))

(deftest zone-wall-clock-ignores-process-time-zone-test
  (is (= {:weekday :friday :year 2027 :month 1 :day 15 :hour 16 :minute 0 :label "Fri 16:00"}
         (schedule/zone-wall-clock zone (:friday-16-00 fixtures/january))))
  (is (= {:weekday :friday :year 2026 :month 7 :day 17 :hour 16 :minute 0 :label "Fri 16:00"}
         (schedule/zone-wall-clock zone (:friday-16-00 fixtures/july))))
  (is (= "Sat 11:00" (:label (schedule/zone-wall-clock zone (:saturday-11-00 fixtures/january)))))
  (is (= "Sun 20:30" (:label (schedule/zone-wall-clock zone (:sunday-20-30 fixtures/january))))))

(deftest week-anchor-is-zone-monday-midnight-test
  (testing "January (EST): Monday 11 January 2027 00:00 ET is 05:00 UTC"
    (is (= 1799643600000 (schedule/week-anchor-ms zone (:friday-16-00 fixtures/january))))
    (is (= 1799643600000 (schedule/week-anchor-ms zone (:sunday-20-30 fixtures/january)))))
  (testing "July (EDT): Monday 13 July 2026 00:00 ET is 04:00 UTC"
    (is (= 1783915200000 (schedule/week-anchor-ms zone (:saturday-11-00 fixtures/july)))))
  (testing "the holiday Monday starts the next week"
    (is (= 1800248400000 (schedule/week-anchor-ms zone (:monday-09-00 fixtures/january))))))

(deftest step-instants-follow-daylight-saving-test
  (let [jan-anchor (schedule/week-anchor-ms zone (:friday-16-00 fixtures/january))
        jul-anchor (schedule/week-anchor-ms zone (:friday-16-00 fixtures/july))]
    (testing "Friday 16:00 ET is 21:00 UTC in January and 20:00 UTC in July"
      (is (= (:friday-16-00 fixtures/january) (instant jan-anchor :reference)))
      (is (= (:friday-16-00 fixtures/july) (instant jul-anchor :reference))))
    (testing "every January fixture step lands exactly"
      (is (= (:saturday-11-00 fixtures/january) (instant jan-anchor :signal)))
      (is (= (:saturday-12-00 fixtures/january) (instant jan-anchor :entry)))
      (is (= (:sunday-20-00 fixtures/january) (instant jan-anchor :exit)))
      (is (= (:sunday-20-30 fixtures/january) (instant jan-anchor :reconcile))))
    (testing "July signal and exit"
      (is (= (:saturday-11-00 fixtures/july) (instant jul-anchor :signal)))
      (is (= (:sunday-20-00 fixtures/july) (instant jul-anchor :exit))))))

(deftest step-instants-across-a-clock-change-sunday-test
  (testing "spring forward on Sunday 14 March 2027: Friday is EST, Sunday evening is EDT"
    (let [anchor (schedule/week-anchor-ms zone 1804885200000)]
      (is (= 1804482000000 anchor))
      (is (= 1804885200000 (instant anchor :reference)))
      (is (= 1805068800000 (instant anchor :exit)))
      (is (= 1805070600000 (instant anchor :reconcile)))))
  (testing "fall back on Sunday 1 November 2026: Friday is EDT, Sunday evening is EST"
    (let [anchor (schedule/week-anchor-ms zone 1793390400000)]
      (is (= 1792987200000 anchor))
      (is (= 1793390400000 (instant anchor :reference)))
      (is (= 1793581200000 (instant anchor :exit)))))
  (testing "a wall clock inside the skipped hour resolves past the gap"
    (is (= 1805009400000
           (schedule/zone-local->utc-ms zone {:year 2027 :month 3 :day 14 :hour 2 :minute 30})))))

(deftest steps-in-order-and-lookup-test
  (is (= [:reference :signal :entry :hold :exit :reconcile]
         (mapv :id (schedule/steps-in-order weekend-schedule))))
  (is (= :enter (:kind (schedule/step-by-id weekend-schedule :entry))))
  (is (nil? (schedule/step-by-id weekend-schedule :missing))))

(deftest iso-week-id-test
  (is (= "2027-W02" (schedule/iso-week-id {:year 2027 :month 1 :day 11})))
  (is (= "2026-W53" (schedule/iso-week-id {:year 2026 :month 12 :day 28})))
  (is (= "2027-W01" (schedule/iso-week-id {:year 2027 :month 1 :day 4}))))

(deftest step-at-saturday-signal-test
  (let [now (:saturday-11-00 fixtures/january)
        status (schedule/step-at weekend-schedule now #{:reference})]
    (is (= "2027-W02" (:cycle-id status)))
    (is (= 1799643600000 (:week-anchor-ms status)))
    (is (= {:id :signal :kind :snapshot :at-ms now} (:current status)))
    (is (= {:id :entry :kind :enter :at-ms (:saturday-12-00 fixtures/january)} (:next status)))
    (is (true? (:in-window? status)))
    (is (= [] (:missed status)))
    (is (= "Sat 11:00" (:wall-clock status))))
  (testing "the reference snapshot is missed when not done, with its rule"
    (is (= [{:id :reference :at-ms (:friday-16-00 fixtures/january) :rule :reconstruct}]
           (:missed (schedule/step-at weekend-schedule (:saturday-11-00 fixtures/january)))))))

(deftest step-at-window-edges-test
  (let [signal (:saturday-11-00 fixtures/january)]
    (is (true? (:in-window? (schedule/step-at weekend-schedule (+ signal (* 10 fixtures/minute-ms))))))
    (is (false? (:in-window? (schedule/step-at weekend-schedule (+ signal (* 10 fixtures/minute-ms) 1)))))
    (is (= [{:id :signal :at-ms signal :rule :reconstruct}]
           (:missed (schedule/step-at weekend-schedule (+ signal (* 10 fixtures/minute-ms) 1) #{:reference}))))))

(deftest step-at-sunday-reconcile-test
  (let [status (schedule/step-at weekend-schedule (:sunday-20-30 fixtures/january)
                                 #{:reference :signal :entry :hold})]
    (is (= :reconcile (get-in status [:current :id])))
    (is (nil? (:next status)))
    (is (true? (:in-window? status)))
    (is (= [{:id :exit :at-ms (:sunday-20-00 fixtures/january) :rule :resume}] (:missed status)))))

(deftest step-at-missed-rules-test
  (is (= [[:reference :reconstruct] [:signal :reconstruct] [:entry :skip-run] [:hold :resume] [:exit :resume]]
         (mapv (juxt :id :rule) (:missed (schedule/step-at weekend-schedule (:sunday-20-30 fixtures/january)))))))

(deftest step-at-holiday-monday-is-next-cycle-test
  (let [status (schedule/step-at weekend-schedule (:monday-09-00 fixtures/january))]
    (is (= "2027-W03" (:cycle-id status)))
    (is (nil? (:current status)))
    (is (= {:id :reference :kind :snapshot :at-ms 1800651600000} (:next status)))
    (is (false? (:in-window? status)))
    (is (= [] (:missed status)))
    (is (= "Mon 09:00" (:wall-clock status)))))

(deftest step-at-july-exit-test
  (let [status (schedule/step-at weekend-schedule (:sunday-20-00 fixtures/july))]
    (is (= "2026-W29" (:cycle-id status)))
    (is (= {:id :exit :kind :exit :at-ms (:sunday-20-00 fixtures/july)} (:current status)))
    (is (= :reconcile (get-in status [:next :id])))
    (is (= "Sun 20:00" (:wall-clock status)))))
