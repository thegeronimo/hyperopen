(ns hyperopen.margin-rec.sent-topups-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.margin-rec.sent-topups :as sent-topups]
            [hyperopen.margin-rec.test-support :as support :refer [btc tsm]]))

(def ^:private now 1700000000000)

(defn- topped-up
  [state position-key at-ms]
  (assoc-in state
            sent-topups/path
            (sent-topups/note state
                              [{:position-key position-key :szi 100 :equity 40}]
                              at-ms)))

(deftest a-late-refusal-takes-back-only-its-own-topup-test
  (let [before (support/account-at-risk now)
        after (topped-up before tsm now)
        refused #(sent-topups/take-back % before after)]
    (is (= {} (get-in (refused after) sent-topups/path)))
    (is (= (topped-up after tsm (+ now 130000))
           (refused (topped-up after tsm (+ now 130000))))
        "A newer one for the same position stays.")
    (is (= (get-in (topped-up before btc (+ now 1000)) sent-topups/path)
           (get-in (refused (topped-up after btc (+ now 1000))) sent-topups/path))
        "So does one for another position.")))
