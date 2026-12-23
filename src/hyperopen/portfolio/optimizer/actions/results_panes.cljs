(ns hyperopen.portfolio.optimizer.actions.results-panes
  (:require [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.pane-layout :as pane-layout]))

(defn set-portfolio-optimizer-results-panes
  "Save the width in `patch` on this device; a nil one goes back to the
  default."
  [state patch]
  (let [panes (pane-layout/normalize
               (merge (get-in state contracts/ui-results-panes-path) patch))]
    [[:effects/save-many [[contracts/ui-results-panes-path panes]
                          [contracts/ui-results-pane-menu-path nil]]]
     [:effects/local-storage-set-json pane-layout/storage-key panes]]))

(defn set-portfolio-optimizer-results-pane-menu
  "Open the menu of `line`, or close it when that is nil."
  [_state line]
  [[:effects/save contracts/ui-results-pane-menu-path line]])

(defn measure-portfolio-optimizer-results-panes
  "Keep the measured size of the results. A menu left open from before closes."
  [state geometry]
  (cond-> []
    (and (pane-layout/measured? geometry)
         (not= geometry (get-in state contracts/ui-results-pane-geometry-path)))
    (conj [:effects/save contracts/ui-results-pane-geometry-path geometry])

    (get-in state contracts/ui-results-pane-menu-path)
    (conj [:effects/save contracts/ui-results-pane-menu-path nil])))
