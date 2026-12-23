(ns hyperopen.app.back-navigation-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.app.startup :as app-startup]
            [hyperopen.portfolio.optimizer.contracts :as optimizer-contracts]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.route-query-state :as route-query-state]
            [nexus.registry :as nxr]))

(def ^:private new-scenario "/portfolio/optimize/new")

(defn- visits-that-restore-the-draft
  "Opens the app on the first of `paths` and moves to the others with Back.
   Returns, per page, whether the optimizer's draft is restored."
  [draft paths]
  (let [store (atom (assoc-in {} optimizer-contracts/draft-path draft))
        dispatched (atom [])]
    (with-redefs [route-query-state/restore-current-route-query-state! (fn [_] nil)
                  nxr/dispatch (fn [_ _ effects] (swap! dispatched into effects))]
      (let [open! (#'app-startup/make-route-change-handler
                   store {:defer-initial-trade-module-loads? true})]
        (mapv (fn [path]
                (reset! dispatched [])
                (swap! store assoc-in [:router :path] path)
                (open! path)
                (= 1 (count (filter #{[:effects/restore-portfolio-optimizer-draft]}
                                    @dispatched))))
              paths)))))

(deftest a-page-load-and-back-restore-the-draft-of-an-untouched-scenario-test
  (doseq [draft [nil (optimizer-defaults/default-draft)]
          optimizer-page [new-scenario "/portfolio/optimize"]]
    (is (= [true false true]
           (visits-that-restore-the-draft
            draft [optimizer-page "/portfolio" optimizer-page])))))

(deftest back-leaves-a-started-scenario-alone-test
  (is (= [false false false]
         (visits-that-restore-the-draft
          (assoc (optimizer-defaults/default-draft)
                 :universe [{:instrument-id "perp:BTC"}])
          [new-scenario "/portfolio" new-scenario]))))

(deftest back-to-other-pages-restores-no-draft-test
  (is (= [false false false false]
         (visits-that-restore-the-draft
          nil ["/trade" "/portfolio" "/portfolio/optimize/scn_1" "/trade"]))))
