(ns hyperopen.views.trade-view.pane-dividers
  "The lines between the trade page's panes, the corner where they meet, and
  the menu of set sizes."
  (:require [hyperopen.trade.pane-layout :as pane-layout]
            [hyperopen.views.trade-view.pane-resize :as pane-resize]))

(def ^:private pointer-handlers
  {:pointerdown pane-resize/on-pointer-down
   :dblclick pane-resize/on-double-click
   :keydown pane-resize/on-key-down})

(def ^:private line-handlers
  (assoc pointer-handlers :click pane-resize/on-line-click))

(def ^:private line-text
  {:book {:label "Order book width"
          :orientation "vertical"
          :class "trade-pane-line-book"
          :menu-class "trade-pane-menu-at-book"}
   :account {:label "Account panel height"
             :orientation "horizontal"
             :class "trade-pane-line-account"
             :menu-class "trade-pane-menu-at-account"}})

(defn line
  [{:keys [geometry panes menu]} line-id]
  (let [{:keys [label orientation class]} (get line-text line-id)
        values (when (pane-layout/measured? geometry)
                 (pane-layout/separator-values geometry line-id (pane-layout/sizes geometry panes)))]
    [:div (cond-> {:class ["trade-pane-line" class]
                   :role "separator"
                   :tabindex 0
                   :aria-orientation orientation
                   :aria-label label
                   :title "Drag to resize. Click for set sizes. Double-click for the default."
                   :data-line (name line-id)
                   :data-role (str "trade-pane-line-" (name line-id))
                   :on line-handlers}
            values (assoc :aria-valuemin (:least values)
                          :aria-valuemax (:most values)
                          :aria-valuenow (:now values)
                          :aria-valuetext (:text values))
            (= line-id menu) (assoc :data-menu-open true))
     [:span {:class ["trade-pane-grip"]}]]))

(defn corner
  []
  [:button {:type "button"
            :class ["trade-pane-corner"]
            :aria-label "Order book width and account panel height together"
            :aria-roledescription "resize handle"
            :title "Drag to resize both. Double-click for the defaults."
            :data-line "both"
            :data-role "trade-pane-corner"
            :on pointer-handlers}
   [:span {:class ["trade-pane-corner-dot"]}]])

(defn marks-host
  []
  [:div {:class ["trade-pane-marks"]
         :aria-hidden "true"
         :data-role "trade-pane-marks"}])

(def ^:private menu-row-classes
  ["flex" "h-[30px]" "w-full" "items-center" "justify-between" "rounded-md" "px-3" "text-left" "text-xs"
   "font-semibold" "hover:bg-ho-surface-raised" "focus:outline-none" "focus-visible:bg-ho-surface-raised"
   "focus-visible:ring-1" "focus-visible:ring-ho-accent-bright"])

(defn- menu-item
  [{:keys [id text detail selected? patch]}]
  [:button {:type "button"
            :role "menuitemradio"
            :tabindex -1
            :aria-checked (if selected? "true" "false")
            :class (into menu-row-classes
                         (if selected?
                           ["bg-ho-surface-raised" "text-ho-accent"]
                           ["text-trading-text"]))
            :data-role (str "trade-pane-menu-" (name id))
            :on {:click [[:actions/set-trade-panes patch]]}}
   [:span text]
   [:span {:class ["font-normal" "tabular-nums" "text-trading-text-secondary"]} detail]])

(defn size-menu
  [{:keys [geometry panes menu]}]
  (when (and menu
             (pane-layout/measured? geometry)
             (or (= :account menu) (pane-layout/wide? geometry)))
    (let [{:keys [title items]} (pane-layout/menu geometry menu (pane-layout/sizes geometry panes))]
      [:div {:class ["contents"]
             :data-line (name menu)
             :replicant/on-unmount pane-resize/on-menu-unmount
             :on {:click {:replicant.event/handler pane-resize/on-menu-click
                          :replicant.event/capture true}}}
       [:div {:class ["fixed" "inset-0" "z-[163]"]
              :data-role "trade-pane-menu-backdrop"
              :on {:click [[:actions/close-trade-pane-menu]]}}]
       (-> [:div {:class ["trade-pane-menu" (get-in line-text [menu :menu-class])
                          "z-[164]" "w-[216px]" "rounded-lg" "border" "border-ho-surface-raised"
                          "bg-ho-surface" "p-1" "focus:outline-none"]
                  :role "menu"
                  :tabindex -1
                  :aria-label title
                  :data-role "trade-pane-menu"
                  :replicant/on-mount pane-resize/on-menu-mount
                  :on {:keydown pane-resize/on-menu-key-down}}
            [:div {:class ["px-3" "pb-1" "pt-1.5" "text-xs" "text-trading-text-secondary"]} title]]
           (into (map menu-item) items)
           (conj [:div {:class ["my-1" "h-px" "bg-ho-surface-raised"] :role "separator"}]
                 [:button {:type "button"
                           :role "menuitem"
                           :tabindex -1
                           :class (conj menu-row-classes "text-trading-text")
                           :data-role "trade-pane-menu-reset"
                           :on {:click [[:actions/reset-trade-panes]]}}
                  "Reset all panes"]))])))
