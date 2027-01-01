(ns hyperopen.release.actions-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.release.actions :as actions]))

(def ^:private closed
  [[:effects/save-many [[[:release :popover-open?] false]
                        [[:release :copy-status] nil]]]
   [:effects/restore-dialog-focus]])

(deftest opening-the-popover-asks-for-the-live-release-test
  (is (= [[:effects/save-many [[[:release :popover-open?] true]
                               [[:release :copy-status] nil]]]
          [:effects/check-release]]
         (actions/toggle-release-popover {})))
  (is (= closed (actions/toggle-release-popover {:release {:popover-open? true}})))
  (is (= closed (actions/close-release-popover {}))))

(deftest only-escape-closes-the-popover-test
  (is (= closed (actions/handle-release-popover-keydown {} "Escape")))
  (is (= [] (actions/handle-release-popover-keydown {} "Enter"))))

(deftest refresh-reloads-the-page-test
  (is (= [[:effects/reload-page]] (actions/refresh-to-latest-release {}))))
