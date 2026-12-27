(ns hyperopen.views.portfolio.optimize.results-pane-line-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.views.portfolio.optimize.results-pane-line :as results-pane-line]
            [hyperopen.views.portfolio.optimize.results-panel-equal-risk-fixtures
             :refer [render-with-state structured-result]]
            [hyperopen.views.portfolio.optimize.test-support
             :refer [collect-nodes collect-strings node-by-role]]))

(def ^:private desktop {:width 1440 :viewport-width 1440})
(def ^:private narrow {:width 1100 :viewport-width 1100})

(defn- ui-state
  [{:keys [geometry panes menu]}]
  (-> {}
      (assoc-in contracts/ui-results-pane-geometry-path geometry)
      (assoc-in contracts/ui-results-panes-path panes)
      (assoc-in contracts/ui-results-pane-menu-path menu)))

(defn- page
  [state]
  (render-with-state structured-result state))

(defn- part
  [view-node data-role]
  (second (node-by-role view-node (str "portfolio-optimizer-results-" data-role))))

(defn- text
  [node]
  (str/join (collect-strings node)))

(deftest the-line-tells-a-screen-reader-the-tables-width-test
  (let [view-node (page (ui-state {:geometry desktop :panes {:table-width 620}}))
        values (juxt :role :aria-orientation :tabindex :aria-label
                     :aria-valuemin :aria-valuemax :aria-valuenow :aria-valuetext)]
    (is (= ["separator" "vertical" 0 "Allocation table width" 420 880 620 "620 pixels"]
           (values (part view-node "pane-line-table"))))
    (is (= {:--optimizer-table-width "620px"} (:style (part view-node "grid"))))))

(deftest the-line-is-there-before-anything-is-measured-or-saved-test
  (doseq [state [nil {} (ui-state {:panes {:table-width 620}})]]
    (let [view-node (page state)
          line (part view-node "pane-line-table")]
      (is (= "separator" (:role line)))
      (is (nil? (:aria-valuenow line)))
      (is (some? (part view-node "pane-marks")))
      (is (nil? (part view-node "pane-menu")))))
  (is (= {} (:style (part (page nil) "grid"))))
  (is (= {:--optimizer-table-width "620px"}
         (:style (part (page (ui-state {:panes {:table-width 620}})) "grid")))
      "a saved width shows from the first paint"))

(deftest the-panels-keep-their-order-around-the-line-test
  (let [children (fn [state]
                   (->> (drop 2 (node-by-role (page state) "portfolio-optimizer-results-grid"))
                        (map #(when (vector? %)
                                (or (get-in % [1 :data-role]) (last (get-in % [1 :class])))))))
        resting ["portfolio-optimizer-results-left-panel"
                 "portfolio-optimizer-results-pane-line-table"
                 "portfolio-optimizer-results-center-panel"
                 "portfolio-optimizer-results-right-panel"
                 "optimizer-results-pane-marks"]]
    (is (= (conj resting nil) (children nil)))
    (is (= (conj resting "contents") (children (ui-state {:geometry desktop :menu :table})))
        "the menu comes last, so opening it moves nothing else")))

(deftest the-menu-offers-set-widths-test
  (let [menu (fn [state] (results-pane-line/size-menu (ui-state state)))
        choices (fn [menu-node]
                  (->> (collect-nodes menu-node #(= "menuitemradio" (get-in % [1 :role])))
                       (mapv (fn [item] [(first (collect-strings item))
                                         (get-in item [1 :aria-checked])
                                         (get-in item [1 :on :click])]))))
        open (menu {:geometry desktop :menu :table})
        save (fn [width] [[:actions/set-portfolio-optimizer-results-panes {:table-width width}]])]
    (is (= [["Narrow" "false" (save 420)]
            ["Default" "true" (save nil)]
            ["Wide" "false" (save 640)]]
           (choices open)))
    (is (= [[:actions/set-portfolio-optimizer-results-pane-menu nil]]
           (get-in (part open "pane-menu-backdrop") [:on :click])))
    (is (nil? (part open "pane-menu-reset")) "there is only this one line to reset")
    (is (nil? (menu {:geometry desktop})))
    (is (nil? (menu {:geometry narrow :menu :table})) "the table has the whole width there")
    (is (nil? (menu {:menu :table})) "nothing is measured yet")))

(deftest marks-show-the-width-and-where-the-line-catches-test
  (let [marks @#'results-pane-line/marks
        geometry (assoc desktop :grip-y 450 :height-in-view 860)
        label (fn [pointer]
                (node-by-role (marks geometry :table {:table-width 580} pointer)
                              "portfolio-optimizer-results-pane-label"))
        guides (collect-nodes (marks geometry :table {:table-width 640} nil)
                              #(= "portfolio-optimizer-results-pane-guide" (get-in % [1 :data-role])))]
    (is (= "Table 580 pxAllocation table width" (text (label nil))))
    (is (= [["Default" "500px"] ["Wide" "640px"]]
           (map (juxt text #(get-in % [1 :style :left])) guides)))
    (testing "the label is beside the pointer, or the grip when keys moved the line"
      (is (= ["594px" "450px"] ((juxt :left :top) (get-in (label nil) [1 :style]))))
      (is (= "300px" (get-in (label {:x 580 :y 300}) [1 :style :top]))))
    (testing "and stays in the part of the results that is in view"
      (is (= "60px" (get-in (label {:x 580 :y -40}) [1 :style :top])))
      (is (= "800px" (get-in (label {:x 580 :y 880}) [1 :style :top]))))))

(deftest the-correlation-text-breaks-in-the-middle-first-test
  (let [corr (node-by-role (page nil) "portfolio-optimizer-target-exposure-pnl-corr-perp-BTC")
        halves (collect-nodes corr #(some #{"inline-block"} (get-in % [1 :class])))]
    (is (= ["P&L corr. to portfolio" "+0.90 · amplifies"] (map text halves)))
    (is (= "P&L corr. to portfolio +0.90 · amplifies" (text corr)))))
