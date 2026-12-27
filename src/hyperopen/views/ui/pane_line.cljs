(ns hyperopen.views.ui.pane-line
  "A line between two panes that can be moved, the menu of set sizes it opens,
  and the label beside it while it moves. `role-prefix` starts the `data-role`
  of each part, and `handlers` come from `pane-line-drag/handlers`.")

(defn line
  "`values` are the separator's numbers, once the page is measured."
  [{:keys [id role-prefix label orientation classes handlers values menu-open?]}]
  [:div (cond-> {:class (into ["pane-line"] classes)
                 :role "separator"
                 :tabindex 0
                 :aria-orientation orientation
                 :aria-label label
                 :title "Drag to resize. Click for set sizes. Double-click for the default."
                 :data-line (name id)
                 :data-role (str role-prefix "-line-" (name id))
                 :on (:line handlers)}
          values (assoc :aria-valuemin (:least values)
                        :aria-valuemax (:most values)
                        :aria-valuenow (:now values)
                        :aria-valuetext (:text values))
          menu-open? (assoc :data-menu-open true))
   [:span {:class ["pane-grip"]}]])

(defn label
  [{:keys [role-prefix title detail style]}]
  [:div {:class ["pane-label" "absolute" "z-[2]" "whitespace-nowrap" "rounded-md" "border"
                 "border-ho-accent" "px-[11px]" "py-[7px]" "tabular-nums"]
         :style style
         :data-role (str role-prefix "-label")}
   [:div {:class ["text-m" "font-semibold" "text-trading-text"]} title]
   [:div {:class ["text-xs" "text-trading-text-secondary"]} detail]])

(defn guide-classes
  "Of the dashed line where a moving line would stop."
  [active?]
  ["absolute" "border-dashed" (if active? "border-ho-accent" "border-ho-accent/60")])

(defn guide-text
  [{:keys [text active? style]}]
  [:span {:class (into ["absolute" "whitespace-nowrap" "rounded" "px-2" "py-0.5" "text-xs" "font-semibold"]
                       (if active?
                         ["bg-ho-accent" "text-ho-bg"]
                         ["bg-ho-accent-soft" "text-ho-accent-bright"]))
          :style style}
   text])

(def ^:private menu-row-classes
  ["flex" "h-[30px]" "w-full" "items-center" "justify-between" "rounded-md" "px-3" "text-left" "text-xs"
   "font-semibold" "hover:bg-ho-surface-raised" "focus:outline-none" "focus-visible:bg-ho-surface-raised"
   "focus-visible:ring-1" "focus-visible:ring-ho-accent-bright"])

(defn- menu-item
  [{:keys [role-prefix save]} {:keys [id text detail selected? patch]}]
  [:button {:type "button"
            :role "menuitemradio"
            :tabindex -1
            :aria-checked (if selected? "true" "false")
            :class (into menu-row-classes
                         (if selected?
                           ["bg-ho-surface-raised" "text-ho-accent"]
                           ["text-trading-text"]))
            :data-role (str role-prefix "-menu-" (name id))
            :on {:click (save patch)}}
   [:span text]
   [:span {:class ["font-normal" "tabular-nums" "text-trading-text-secondary"]} detail]])

(defn size-menu
  "`save` makes the actions that save an item's patch, `close` are the ones
  that close the menu, and `reset`, if given, adds a row that resets all."
  [{:keys [role-prefix id title items classes handlers close reset] :as menu}]
  [:div {:class ["contents"]
         :data-line (name id)
         :replicant/on-unmount (:on-menu-unmount handlers)
         :on {:click {:replicant.event/handler (:menu-click handlers)
                      :replicant.event/capture true}}}
   [:div {:class ["fixed" "inset-0" "z-[163]"]
          :data-role (str role-prefix "-menu-backdrop")
          :on {:click close}}]
   (cond-> (into [:div {:class (into ["pane-menu" "z-[164]" "w-[216px]" "rounded-lg" "border"
                                      "border-ho-surface-raised" "bg-ho-surface" "p-1" "focus:outline-none"]
                                     classes)
                        :role "menu"
                        :tabindex -1
                        :aria-label title
                        :data-role (str role-prefix "-menu")
                        :replicant/on-mount (:on-menu-mount handlers)
                        :on {:keydown (:menu-key-down handlers)}}
                  [:div {:class ["px-3" "pb-1" "pt-1.5" "text-xs" "text-trading-text-secondary"]} title]]
                 (map #(menu-item menu %))
                 items)
     reset
     (conj [:div {:class ["my-1" "h-px" "bg-ho-surface-raised"] :role "separator"}]
           [:button {:type "button"
                     :role "menuitem"
                     :tabindex -1
                     :class (conj menu-row-classes "text-trading-text")
                     :data-role (str role-prefix "-menu-reset")
                     :on {:click (:actions reset)}}
            (:text reset)]))])
