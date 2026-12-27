(ns hyperopen.portfolio.optimizer.application.paused-run-resume-test
  "A paused run is never recorded as fully executed: the rows the pause held
   back were never sent, so the run lands halted and Resume re-arms them. A
   spot exit sells only the balance not held by open orders, through to the
   wire."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-workflow :as workflow]
            [hyperopen.portfolio.optimizer.application.rebalance-preview :as rebalance-preview]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private filled
  {:row-id "perp:A" :instrument-id "perp:A" :instrument-type :perp :coin "A"
   :side :buy :quantity 1 :price 100 :delta-notional-usd 100 :status :submitted
   :response {:status "ok" :response {:data {:statuses [{:filled {:avgPx "100" :totalSz "1"}}]}}}})

(def ^:private paused
  {:row-id "perp:B" :instrument-id "perp:B" :instrument-type :perp :coin "B"
   :side :sell :quantity 2 :price 50 :delta-notional-usd -100
   :intent {:kind :perp-order :side :sell :quantity 2 :order-type :market}
   :request {:action {:type "order"}}
   :status :skipped :reason :aborted})

(deftest a-paused-run-is-not-fully-executed-test
  (let [ledger (workflow/execution-ledger {:scenario-id "scn"} 1 2 [filled paused])
        state' (workflow/apply-execution-ledger {} ledger)]
    (is (= :partially-executed (:status ledger)))
    (is (= :partially-executed (get-in state' contracts/active-scenario-status-path)))
    (is (nil? (get-in state' contracts/execution-modal-error-path)))
    (is (nil? (get-in (workflow/apply-execution-ledger
                       (assoc-in {} contracts/execution-abort-requested-path true) ledger)
                      contracts/execution-abort-requested-path))
        "the pause request ends with the run, so Resume is not aborted again"))
  (testing "paused before anything was sent: halted, without a failure message"
    (let [ledger (workflow/execution-ledger {:scenario-id "scn"} 1 2 [paused])
          state' (workflow/apply-execution-ledger {} ledger)]
      (is (= :blocked (:status ledger)))
      (is (nil? (get-in state' (conj contracts/execution-path :error))))
      (is (nil? (get-in state' contracts/active-scenario-status-path)))))
  (testing "paused while an earlier order rests on the book"
    (is (= :partially-executed
           (execution/final-ledger-status [(assoc filled :status :resting) paused]))))
  (is (= :executed (execution/final-ledger-status [filled]))))

(deftest resume-re-arms-the-rows-a-pause-held-back-test
  (let [ledger (workflow/execution-ledger {:scenario-id "scn"} 1 2 [filled paused])
        resume (execution/build-resume-plan {:rows [] :summary {}} ledger)
        by-id (into {} (map (juxt :row-id identity)) (:rows resume))]
    (is (= 1 (get-in resume [:summary :ready-count])))
    (is (= :ready (:status (get by-id "perp:B"))))
    (is (nil? (:reason (get by-id "perp:B"))))
    (is (nil? (:request (get by-id "perp:B"))))
    (is (= (:intent paused) (:intent (get by-id "perp:B"))))
    (is (= [:skipped :already-filled] ((juxt :status :reason) (get by-id "perp:A")))))
  (testing "the Resume action sends the held-back row"
    (let [ledger (workflow/execution-ledger {:scenario-id "scn"} 1 2 [filled paused])
          state (-> {:wallet {:agent {:status :ready}}}
                    (assoc-in contracts/execution-modal-path {:plan {:rows [filled paused] :summary {}}})
                    (assoc-in contracts/execution-history-path [ledger]))
          effects (execution-actions/resume-portfolio-optimizer-execution state)
          executed (some #(when (= :effects/execute-portfolio-optimizer-plan (first %)) (second %)) effects)]
      (is (some? executed))
      (is (= ["perp:B"] (mapv :row-id (filter #(= :ready (:status %)) (:rows executed))))))))

(def ^:private hype-spot-state
  {:wallet {:address "0x1111111111111111111111111111111111111111"}
   :router {:path "/portfolio"}
   :spot {:clearinghouse-state
          {:balances [{:coin "USDC" :total "1000" :hold "0"}
                      {:coin "HYPE" :total "100" :hold "40"}]}}
   :asset-selector {:market-by-key {"spot:HYPE/USDC" {:key "spot:HYPE/USDC" :market-type :spot
                                                      :coin "HYPE/USDC" :symbol "HYPE/USDC"
                                                      :base "HYPE" :quote "USDC" :asset-id 10107
                                                      :szDecimals 2 :mark "25"}}}})

(deftest a-spot-exit-sells-only-the-unheld-balance-test
  (let [snapshot (current-portfolio/current-portfolio-snapshot hype-spot-state)
        refreshed (rebalance-preview/result-with-refreshed-rebalance-preview
                   {:current-portfolio snapshot}
                   {:status :solved :instrument-ids [] :target-weights []}
                   {:exit-instrument-ids #{"spot:HYPE/USDC"}})
        plan (execution/build-execution-plan {:scenario-id "s" :rebalance-preview (:rebalance-preview refreshed)})
        attempt (execution/build-execution-attempt
                 {:plan plan :market-by-key (get-in hype-spot-state [:asset-selector :market-by-key])})
        plan-row (first (:rows plan))
        attempt-row (first (:rows attempt))]
    (is (= 60 (get-in snapshot [:by-instrument "spot:HYPE/USDC" :available-size])))
    (is (= [:ready :sell] ((juxt :status :side) plan-row)))
    (is (= 60 (get-in plan-row [:intent :quantity])))
    (is (= 60 (:quantity plan-row)))
    (is (= -1500 (js/Math.round (:delta-notional-usd plan-row))) "the row shows the notional it will sell")
    (is (= :ready (:status attempt-row)))
    (is (= "60" (get-in attempt-row [:request :action :orders 0 :s])))))
