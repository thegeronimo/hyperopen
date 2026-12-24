(ns hyperopen.strategies.domain.attention-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.application.inbox-model :as inbox-model]
            [hyperopen.strategies.domain.attention :as attention]))

(def hour 3600000)
(def exit-step {:id :exit :kind :exit :at-ms 1000000 :window-end-ms 1600000})
(def run {:id "r1" :sleeve-id "s1" :state :holding})

(deftest lateness-format-test
  (is (= "0m" (attention/format-lateness 0)))
  (is (= "14h 12m" (attention/format-lateness (+ (* 14 hour) (* 12 60000)))))
  (is (= "3d 2h" (attention/format-lateness (+ (* 74 hour) 5000)))))

(deftest one-entry-per-kind-test
  (let [once (attention/note run :late-exit 5 "first")
        twice (attention/note once :late-exit 6 "second")]
    (is (= [{:id "r1/late-exit/5" :kind :late-exit :at-ms 5 :message "first"}] (:attention twice)))
    (is (= 2 (count (:attention (attention/note twice :missed-entry 7 "other")))))))

(deftest hold-rule-test
  (let [just-late (+ 1600000 1)
        past-ttl (+ 1600000 attention/resume-ttl-ms 1)]
    (is (not (attention/needs-hold? run exit-step :missed just-late)) "inside the resume window it resumes")
    (is (attention/needs-hold? run exit-step :missed past-ttl))
    (is (not (attention/needs-hold? run exit-step :live past-ttl)) "a live step is never held")
    (is (not (attention/needs-hold? run (assoc exit-step :kind :reconcile :id :reconcile) :missed past-ttl)) "only the exit holds")
    (is (not (attention/needs-hold? (assoc run :confirmed-steps #{:exit}) exit-step :missed past-ttl)) "a confirmed exit is not held again")
    (is (not (attention/needs-hold? (assoc run :runner-health :fills-lost) exit-step :missed past-ttl)) "one that was given up has nothing to confirm")
    (testing "hold then confirm"
      (let [held (attention/hold-for-confirmation run exit-step past-ttl)
            confirmed (attention/confirm-resume held (+ past-ttl 1))]
        (is (attention/held? held))
        (is (= :exit (get-in held [:held-step :step-id])))
        (is (= [:held-exit] (mapv :kind (:attention held))))
        (is (re-find #"1d 0h late, past the 1d 0h automatic resume" (:message (first (:attention held)))))
        (is (= :held (:outcome (last (:step-log held)))))
        (is (not (attention/held? confirmed)))
        (is (= #{:exit} (:confirmed-steps confirmed)))
        (is (not (attention/needs-hold? confirmed exit-step :missed past-ttl)))
        (is (= run (attention/confirm-resume run 1)) "confirming an unheld run changes nothing")))))

(deftest late-exit-note-test
  (is (= run (attention/note-late-exit run exit-step 1500000)) "inside the window nothing is noted")
  (is (re-find #"ran 2h 0m late" (:message (first (:attention (attention/note-late-exit run exit-step (+ 1600000 (* 2 hour)))))))))

(deftest an-interrupted-flatten-waits-for-another-press-test
  (let [pressed (assoc run :flatten-requested? true :flatten-requested-at-ms 1000 :flatten-active-at-ms 5000 :flatten-passes 0)
        lapsed? (fn [run after-ms] (attention/flatten-lapsed? run (+ after-ms attention/flatten-lapses-after-ms)))]
    (is (= [false true] (map #(lapsed? pressed %) [5000 5001])))
    (is (= [false true] (map #(lapsed? (dissoc pressed :flatten-active-at-ms) %) [1000 1001]))
        "one that an earlier version stored counts from its press")
    (let [ended (attention/end-lapsed-flatten pressed 9000000)]
      (is (false? (:flatten-requested? ended)))
      (is (= {:kind :flatten-exhausted :label "Flatten again" :action [[:actions/strategies-flatten "s1"]]}
             (inbox-model/pending-action ended))
          "it is offered again, also when no pass was made")
      (is (= [:flatten :lapsed] ((juxt :step-id :outcome) (last (:step-log ended))))))))
