(ns hyperopen.portfolio.optimizer.application.execution-recovery-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as recovery]))

(def ^:private sent-row
  {:row-id "perp:BTC"
   :status :ready
   :request {:action {:type "order"
                      :orders [{:a 0 :c "0x0770c0de000000000000000000000001"}]}}})

(defn- rejection
  [message]
  {:status "ok"
   :response {:type "order" :data {:statuses [{:error message}]}}})

(deftest duplicate-cloid-refusal-is-an-unknown-outcome-not-a-fill-test
  (let [row (recovery/sent-order-failure sent-row (rejection "Duplicate cloid") "Duplicate cloid")]
    (is (= [:failed :unknown] ((juxt :status :submit-outcome) row)))
    (is (= [:skipped :outcome-unknown]
           ((juxt :status :reason) (recovery/recover-failed-row row))))))

(deftest a-refused-request-is-rearmed-and-an-unclear-one-is-not-test
  (doseq [[resp outcome status] [[{:status "err" :response "Too many requests."} :rejected :ready]
                                 [{:status "err" :response "Duplicate cloid"} :unknown :skipped]
                                 [{:response "?"} :unknown :skipped]
                                 [nil :unknown :skipped]]
          :let [row (recovery/sent-order-failure sent-row resp "refused")]]
    (is (= outcome (:submit-outcome row)) (pr-str resp))
    (is (= (= :unknown outcome) (recovery/unconfirmed? row)) (pr-str resp))
    (is (= status (:status (recovery/recover-failed-row row))) (pr-str resp))))

(deftest explicit-rejection-is-rearmed-on-resume-test
  (let [row (recovery/sent-order-failure sent-row (rejection "Insufficient margin") "Insufficient margin")]
    (is (= [:failed :rejected] ((juxt :status :submit-outcome) row)))
    (is (= :ready (:status (recovery/recover-failed-row row))))))
