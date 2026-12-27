(ns hyperopen.views.portfolio.optimize.results-pane-line
  "The line between the allocation table and the charts on the optimizer's
  results page, its menu of set widths, and the label and guides that show
  while it moves. The results are taller than the window, so the grip, the
  menu, the label and the guides stay in the part that is in view."
  (:require [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.pane-layout :as pane-layout]
            [hyperopen.ui.pane-line-steps :as steps]
            [hyperopen.views.ui.pane-line :as pane-line]
            [hyperopen.views.ui.pane-line-drag :as pane-line-drag]))

(def ^:private role-prefix "portfolio-optimizer-results-pane")
(def ^:private grid-selector "[data-role='portfolio-optimizer-results-grid']")
(def ^:private marks-selector "[data-role='portfolio-optimizer-results-pane-marks']")
(def ^:private table-selector "[data-role='portfolio-optimizer-results-left-panel']")
(def ^:private grip-selector "[data-role='portfolio-optimizer-results-pane-line-table'] > .pane-grip")
(def ^:private label-gap-px 14)
(def ^:private label-end-gap-px 60)

(defn- rect
  [^js grid selector]
  (.getBoundingClientRect (.querySelector grid selector)))

(defn- width-geometry
  [grid]
  (select-keys (pane-line-drag/box-geometry grid) [:width :viewport-width]))

(defn- drag-geometry
  "With where the grip is, and how far down the results are in view, from the
  top of the box that the label is drawn in."
  [grid]
  (let [^js marks (rect grid marks-selector)
        ^js table (rect grid table-selector)
        ^js grip (rect grid grip-selector)
        top (.-top marks)]
    (assoc (width-geometry grid)
           :grip-y (- (/ (+ (.-top grip) (.-bottom grip)) 2) top)
           :height-in-view (- (min (.-bottom table) (.-innerHeight js/window)) top))))

(defn- on-screen-sizes
  [grid _geometry _saved]
  (let [^js table (rect grid table-selector)]
    {:table-width (steps/round (.-width table))}))

(defn- px
  [value]
  (str (steps/round value) "px"))

(defn- guide
  [{:keys [text size active?]}]
  [:div {:class (into (pane-line/guide-classes active?) ["top-0" "h-screen" "border-l"])
         :style {:left (px size)}
         :data-role (str role-prefix "-guide")}
   (pane-line/guide-text {:text text
                          :active? active?
                          :style {:left "6px" :top "7px"}})])

(defn- marks
  "`pointer` is where the pointer is in the box these are drawn in, or nil when
  keys moved the line."
  [{:keys [grip-y height-in-view] :as geometry} _line {:keys [table-width] :as on-screen} pointer]
  (into [:div
         (pane-line/label
          (merge (pane-layout/label geometry on-screen)
                 {:role-prefix role-prefix
                  :style {:left (px (+ table-width label-gap-px))
                          :top (px (steps/clamp label-end-gap-px
                                                (or (:y pointer) grip-y)
                                                (- height-in-view label-end-gap-px)))
                          :transform "translateY(-50%)"}}))]
        (map guide)
        (pane-layout/guides geometry on-screen)))

(defn- set-panes
  [patch]
  [[:actions/set-portfolio-optimizer-results-panes patch]])

(defn- set-menu
  [line]
  [[:actions/set-portfolio-optimizer-results-pane-menu line]])

(def ^:private handlers
  (pane-line-drag/handlers
   {:grid grid-selector
    :marks marks-selector
    :drag-attribute "data-results-pane-drag"
    :geometry drag-geometry
    :box-geometry width-geometry
    :saved #(get-in % contracts/ui-results-panes-path)
    :on-screen on-screen-sizes
    :sizes pane-layout/sizes
    :drag pane-layout/drag
    :press pane-layout/press
    :live-sizes (fn [{:keys [table-width]}] {"--optimizer-live-table" (px table-width)})
    :draw marks
    :save (fn [_geometry from to] (set-panes (pane-layout/patch from to)))
    :save-default (fn [_line] (set-panes pane-layout/default-patch))
    :open-menu set-menu
    :close-menu (set-menu nil)
    :measured (fn [geometry] [[:actions/measure-portfolio-optimizer-results-panes geometry]])}))

(defn grid-attrs
  "What the grid of the results needs for its line."
  [state]
  {:style (pane-layout/grid-style (get-in state contracts/ui-results-panes-path))
   :replicant/on-mount (:on-box-mount handlers)})

(defn line
  [state]
  (let [geometry (get-in state contracts/ui-results-pane-geometry-path)
        panes (get-in state contracts/ui-results-panes-path)]
    (pane-line/line
     {:id :table
      :role-prefix role-prefix
      :label "Allocation table width"
      :orientation "vertical"
      :classes ["pane-line-vertical" "optimizer-results-pane" "optimizer-results-pane-line"]
      :handlers handlers
      :values (when (pane-layout/measured? geometry)
                (pane-layout/separator-values geometry (pane-layout/sizes geometry panes)))
      :menu-open? (some? (get-in state contracts/ui-results-pane-menu-path))})))

(defn marks-host
  []
  [:div {:class ["optimizer-results-pane" "optimizer-results-pane-marks"]
         :aria-hidden "true"}
   [:div {:class ["optimizer-results-pane-marks-in-view"]
          :data-role (str role-prefix "-marks")}]])

(defn size-menu
  [state]
  (let [geometry (get-in state contracts/ui-results-pane-geometry-path)
        panes (get-in state contracts/ui-results-panes-path)
        menu (get-in state contracts/ui-results-pane-menu-path)]
    (when (and menu
               (pane-layout/measured? geometry)
               (pane-layout/charts-beside? geometry))
      (pane-line/size-menu
       (merge (pane-layout/menu geometry (pane-layout/sizes geometry panes))
              {:id menu
               :role-prefix role-prefix
               :classes ["optimizer-results-pane" "optimizer-results-pane-menu"]
               :handlers handlers
               :save set-panes
               :close (set-menu nil)})))))
