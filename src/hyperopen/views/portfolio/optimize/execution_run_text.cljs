(ns hyperopen.views.portfolio.optimize.execution-run-text
  "How many orders of a run ended in which way, and what the Execution tab says about it."
  (:require [clojure.string :as str]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as recovery]))

(def fill-counts recovery/fill-counts)

(defn stopped-run-counts
  "The orders of a run that did not get through, by how they ended."
  [{:keys [filled resting failed unconfirmed not-sent paused]}]
  (let [held-back (+ paused not-sent)
        refused (- failed unconfirmed not-sent)]
    (->> [[filled "filled" true]
          [resting "resting"]
          [refused "failed" (zero? (+ unconfirmed held-back))]
          [unconfirmed "not confirmed"]
          [held-back "not sent"]]
         (keep (fn [[n label always?]]
                 (when (or always? (pos? n))
                   (str n " " label))))
         (str/join " · "))))

(defn subtitle
  [phase rows]
  (case phase
    :done "· all orders filled"
    :resting "· orders resting on the book"
    :halted (let [{:keys [filled unconfirmed]} (fill-counts rows)]
              (cond
                (pos? filled) "· halted — partial fills sent"
                (pos? unconfirmed) "· halted — not every order confirmed"
                :else "· halted — no orders filled"))
    :partial "· partial — resting orders still working"
    :running "· sending live orders"
    :armed "· armed — confirm to send"
    "· staged from the rebalance"))
