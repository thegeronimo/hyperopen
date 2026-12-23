(ns hyperopen.portfolio.optimizer.application.view-model.scenario-gave-up-test
  "A Rerun that ended because the account's holdings were not there."
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.portfolio.optimizer.application.view-model.scenario :as scenario]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private gave-up
  {:wallet {:address "0x1111111111111111111111111111111111111111"}
   :portfolio {:optimizer
               {:active-scenario {:loaded-id "scn_1" :status :computed :read-only? false}
                :draft {:id "scn_1"
                        :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}]
                        :objective {:kind :minimum-variance}
                        :return-model {:kind :historical-mean}
                        :risk-model {:kind :diagonal-shrink}
                        :constraints {:long-only? true}
                        :metadata {:dirty? false}}
                :optimization-progress {:status :failed
                                        :run-id "run-1"
                                        :scenario-id "scn_1"
                                        :steps []}}}})

(defn- gave-up?
  ([state]
   (gave-up? state "scn_1"))
  ([state scenario-id]
   (:gave-up-on-holdings? (scenario/scenario-detail-model state {:scenario-id scenario-id}))))

(defn- progress
  [state k value]
  (assoc-in state (conj contracts/optimization-progress-path k) value))

(deftest says-so-until-the-holdings-are-there-or-it-runs-again-test
  (is (true? (gave-up? gave-up)))
  (is (false? (gave-up? (arrived-holdings/with-arrived-holdings gave-up))))
  (is (false? (gave-up? (progress gave-up :status :running))))
  (is (false? (gave-up? (progress gave-up :status :succeeded))))
  (is (false? (gave-up? (assoc-in gave-up contracts/run-state-path {:status :running})))))

(deftest says-nothing-about-a-scenario-that-did-not-give-up-test
  (is (false? (gave-up? (progress gave-up :scenario-id "scn_2"))))
  (is (false? (gave-up? (progress gave-up :scenario-id nil))))
  (is (false? (gave-up? (progress gave-up :scenario-id nil) "scn_2"))
      "a draft without a name gave up, and scenario 2 is being loaded"))

(deftest says-nothing-where-a-rerun-cannot-be-asked-for-test
  (is (false? (gave-up? (assoc-in gave-up contracts/draft-universe-path [])))))
