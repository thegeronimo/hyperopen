(ns hyperopen.portfolio.optimizer.application.execution-refusal
  "Why the orders of a plan that has not been sent yet must not be sent now."
  (:require [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def replaced-plan-message
  "These orders come from an earlier recommendation. Open the Execution tab again to plan from the current one.")

(defn replaced?
  "True when another recommendation is shown than the one `plan` was made from."
  [state plan]
  (let [computed-at-ms (get-in state (conj contracts/last-successful-run-path :computed-at-ms))]
    (and (some? (:computed-at-ms plan))
         (not= computed-at-ms (:computed-at-ms plan)))))

(defn new-orders
  "Why no order of `plan` must be sent now, or nil. `stale-message` says that its
  recommendation is out of date."
  [state {:keys [plan stale-message]}]
  (or (execution-account/send-refusal state {:plan plan :stale-message stale-message})
      (when (replaced? state plan)
        replaced-plan-message)
      (execution-holdings/changed-refusal state plan)))
