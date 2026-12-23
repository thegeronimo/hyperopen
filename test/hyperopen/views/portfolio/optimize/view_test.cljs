(ns hyperopen.views.portfolio.optimize.view-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.views.portfolio.optimize.view :as optimize-view]
            [hyperopen.views.portfolio.optimize.test-support
             :refer [collect-strings node-by-role]]
            [hyperopen.views.portfolio.test-support
             :refer [class-values find-first-node sample-state]]))

(deftest optimizer-root-lands-on-workspace-test
  (let [view-node (optimize-view/route-view
                   {:router {:path "/portfolio/optimize"}})]
    (is (some? (node-by-role view-node "portfolio-optimizer-setup-route-surface")))
    (is (nil? (node-by-role view-node "portfolio-optimizer-index")))
    (is (nil? (node-by-role view-node "portfolio-account-table")))
    (is (not (contains? (set (collect-strings view-node))
                        "Optimization Scenarios")))))

(deftest optimizer-route-uses-dark-route-frame-test
  (let [view-node (optimize-view/route-view
                   (assoc sample-state :router {:path "/portfolio/optimize/draft"}))
        root-node (find-first-node view-node #(= "portfolio-root" (get-in % [1 :data-parity-id])))
        scenario-surface (find-first-node view-node #(= "portfolio-optimizer-scenario-detail-surface"
                                                        (get-in % [1 :data-role])))]
    (is (some? root-node))
    (is (= "portfolio-optimizer-route-frame" (get-in root-node [1 :data-role])))
    (is (contains? (set (class-values root-node)) "portfolio-optimizer"))
    (is (contains? (set (class-values root-node)) "w-full"))
    (is (not (contains? (set (class-values root-node)) "app-shell-gutter")))
    (is (not (contains? (set (class-values root-node)) "py-4")))
    (is (= "var(--optimizer-bg)" (get-in root-node [1 :style :background-color])))
    (is (= "calc(100vh - 3.5rem)" (get-in root-node [1 :style :min-height])))
    (is (= "3.5rem" (get-in root-node [1 :style :padding-bottom])))
    (is (nil? (get-in root-node [1 :style :background-image])))
    (is (some? scenario-surface))))

(deftest portfolio-optimizer-route-content-has-stable-element-root-test
  (let [view-node (optimize-view/route-view
                   {:router {:path "/portfolio/optimize/new"}})
        route-content (nth view-node 2)]
    (is (= "portfolio-optimizer-route-content"
           (get-in route-content [1 :data-role])))
    (is (not= :<> (first route-content)))
    (is (some? (node-by-role view-node
                              "portfolio-optimizer-setup-route-surface")))))
