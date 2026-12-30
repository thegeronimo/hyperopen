(ns hyperopen.views.app-view.reminder-notices-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.app-view :as app-view]
            [hyperopen.views.trade.test-support :as support]))

(def ^:private due
  [{:coin "BTC" :revision "a"} {:coin "@107" :label "HYPE" :revision "b"}])

(defn- alerts
  [path notices]
  (hiccup/find-all-nodes (app-view/app-view (assoc (support/base-state) :router {:path path} :risk-notices notices))
                         #(= "alert" (get-in % [1 :role]))))

(deftest reminders-show-once-on-every-page-test
  (doseq [path ["/trade" "/trade/BTC" "/portfolio" "/portfolio/optimize" "/vaults" "/leaderboard" "/staking" "/unknown"]
          :let [[notice & others] (alerts path due)]]
    (is (= "Review BTC · Your position stays open.DismissReview HYPE · Spot holdingDismiss"
           (apply str (hiccup/collect-strings notice)))
        path)
    (is (empty? others) path)
    (is (= [[] []] [(alerts path nil) (alerts path [])]) path)))

(deftest each-reminder-is-dismissed-by-itself-test
  (let [[notice] (alerts "/portfolio" due)
        buttons (hiccup/find-all-nodes notice #(= :button (first %)))]
    (is (= [["Dismiss BTC" [[:actions/position-risk :dismiss "a"]]]
            ["Dismiss HYPE" [[:actions/position-risk :dismiss "b"]]]]
           (map (fn [[_ attrs]] [(:aria-label attrs) (get-in attrs [:on :click])]) buttons)))))
