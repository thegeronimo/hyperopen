(ns hyperopen.funding.submit-outcome-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.funding.submit-outcome :as submit-outcome]
            [hyperopen.order.feedback-runtime :as feedback-runtime]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.notifications-view :as notifications-view]))

(deftest an-answer-that-no-dialog-shows-can-be-read-whole-and-stays-test
  (let [store (atom {})
        dismissals (atom 0)
        message (str "Your deposit was sent, but it is not confirmed yet. Check your wallet before "
                     "you deposit again.")]
    (feedback-runtime/show-order-feedback-toast! store
                                                 :error
                                                 (submit-outcome/lasting-toast message)
                                                 (fn [& _] (swap! dismissals inc)))
    (is (zero? @dismissals))
    (let [detail (-> (notifications-view/notifications-view @store)
                     (hiccup/find-by-data-role "global-toast-detail"))]
      (is (= message (hiccup/node-text detail)))
      (is (contains? (hiccup/node-class-set detail) "break-words")))))
