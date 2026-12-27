(ns hyperopen.views.portfolio.optimize.execution-run-text-test
  (:require [cljs.test :refer-macros [are deftest is testing]]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as recovery]
            [hyperopen.views.portfolio.optimize.execution-run-text :as run-text]))

(def ^:private filled {:status :submitted})
(def ^:private resting {:status :resting})
(def ^:private refused {:status :failed :submit-outcome :rejected})
(def ^:private unconfirmed {:status :failed :submit-outcome :unknown})
(def ^:private not-sent (recovery/not-sent {:status :ready} "Offline."))
(def ^:private paused {:status :skipped :reason :aborted})

(deftest a-stopped-run-names-each-way-an-order-ended-test
  (are [text rows] (= text (run-text/stopped-run-counts (run-text/fill-counts rows)))
    "1 filled · 1 failed" [filled refused]
    "0 filled · 2 not sent" [not-sent not-sent]
    "1 filled · 2 not sent" [filled paused not-sent]
    "1 filled · 1 resting · 1 failed · 1 not confirmed · 1 not sent"
    [filled resting refused unconfirmed not-sent]
    "0 filled · 1 not confirmed" [unconfirmed]
    "0 filled · 0 failed" [{:status :skipped}]))

(deftest a-stopped-run-speaks-of-fills-only-when-there-are-any-test
  (are [text rows] (= text (run-text/subtitle :halted rows))
    "· halted — partial fills sent" [filled refused]
    "· halted — partial fills sent" [filled unconfirmed]
    "· halted — not every order confirmed" [unconfirmed refused]
    "· halted — no orders filled" [refused not-sent]
    "· halted — no orders filled" [paused]))

(deftest every-order-of-a-run-is-in-its-total-test
  (testing "whatever became of it"
    (is (= 6 (:total (run-text/fill-counts [filled resting refused unconfirmed not-sent paused])))))
  (testing "but not what never belonged to it"
    (is (= 1 (:total (run-text/fill-counts [filled {:status :blocked} {:status :skipped}]))))))
