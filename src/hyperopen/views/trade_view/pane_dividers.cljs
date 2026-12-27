(ns hyperopen.views.trade-view.pane-dividers
  "The lines between the trade page's panes, the corner where they meet, and
  the menu of set sizes."
  (:require [hyperopen.trade.pane-layout :as pane-layout]
            [hyperopen.views.trade-view.pane-resize :as pane-resize]
            [hyperopen.views.ui.pane-line :as pane-line]))

(def ^:private lines
  {:book {:label "Order book width"
          :orientation "vertical"
          :classes ["pane-line-vertical" "trade-pane-line-book"]}
   :account {:label "Account panel height"
             :orientation "horizontal"
             :classes ["trade-pane-line-account"]}})

(def ^:private menu-classes
  {:book ["trade-pane-menu" "trade-pane-menu-at-book"]
   :account ["trade-pane-menu" "trade-pane-menu-at-account"]})

(defn line
  [{:keys [geometry panes menu]} line-id]
  (pane-line/line
   (assoc (get lines line-id)
          :id line-id
          :role-prefix "trade-pane"
          :handlers pane-resize/handlers
          :values (when (pane-layout/measured? geometry)
                    (pane-layout/separator-values geometry line-id (pane-layout/sizes geometry panes)))
          :menu-open? (= line-id menu))))

(defn corner
  []
  [:button {:type "button"
            :class ["trade-pane-corner"]
            :aria-label "Order book width and account panel height together"
            :aria-roledescription "resize handle"
            :title "Drag to resize both. Double-click for the defaults."
            :data-line "both"
            :data-role "trade-pane-corner"
            :on (:corner pane-resize/handlers)}
   [:span {:class ["trade-pane-corner-dot"]}]])

(defn marks-host
  []
  [:div {:class ["trade-pane-marks"]
         :aria-hidden "true"
         :data-role "trade-pane-marks"}])

(defn size-menu
  [{:keys [geometry panes menu]}]
  (when (and menu
             (pane-layout/measured? geometry)
             (or (= :account menu) (pane-layout/wide? geometry)))
    (pane-line/size-menu
     (merge (pane-layout/menu geometry menu (pane-layout/sizes geometry panes))
            {:id menu
             :role-prefix "trade-pane"
             :classes (get menu-classes menu)
             :handlers pane-resize/handlers
             :save (fn [patch] [[:actions/set-trade-panes patch]])
             :close [[:actions/close-trade-pane-menu]]
             :reset {:text "Reset all panes"
                     :actions [[:actions/reset-trade-panes]]}}))))
