(ns hyperopen.order.submit-answer-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.order.submit-answer :as submit-answer]))

(def ^:private refused {:error "Insufficient margin to place order."})
(def ^:private resting {:resting {:oid 1}})

(defn- outcome
  [grouping statuses]
  (submit-answer/outcome (constantly "Refused.")
                         {:action {:type "order" :grouping grouping}}
                         {:status "ok" :response {:type "order" :data {:statuses statuses}}}))

(deftest an-order-with-legs-is-placed-when-the-order-itself-is-test
  (doseq [[grouping statuses ok? accepted placed? says]
          [["na" [resting] true nil true nil]
           ["na" [refused] false #{} false "Order not placed"]
           ["na" [refused resting] false #{1} true "Order partially placed"]
           ["normalTpsl" [resting refused "waitingForFill"] false #{0 2} true "Order partially placed"]
           ["normalTpsl" [refused "waitingForFill" "waitingForFill"] false #{1 2} false "Order not placed"]
           ["positionTpsl" [refused "waitingForTrigger"] false #{1} true "Order partially placed"]]]
    (testing (str grouping " " statuses)
      (is (= [ok? accepted placed? says]
             ((juxt :ok? :accepted :placed? (comp :headline :toast-message))
              (outcome grouping statuses)))))))

(deftest every-refusal-is-named-by-its-place-test
  (is (= "Order 1: Insufficient margin to place order.; Order 3: Bad price."
         (:error-text (outcome "na" [refused resting {:error {:message " Bad price. "}}]))))
  (let [whole (submit-answer/outcome :response {:action {}} {:status "err" :response "No."})]
    (is (= [false false 0 "No."]
           ((juxt :ok? :placed? :success-count :error-text) whole)))))
