(ns hyperopen.views.account-info.panel-toggle
  "Shrinks the account panel to its row of tabs and brings it back. `toggle` is
  nil where the panel cannot be hidden, else `{:hidden? bool}`.")

(def ^:private chevron-down "M2.5 4.5 6 8l3.5-3.5")
(def ^:private chevron-up "M2.5 7.5 6 4l3.5 3.5")

(defn tab-click-actions
  "A tab clicked while the panel is hidden also brings the panel back."
  [toggle actions]
  (cond-> (vec actions)
    (:hidden? toggle) (conj [:actions/set-trade-panes {:account-hidden? false}])))

(defn button
  [{:keys [hidden?] :as toggle}]
  (when toggle
    (let [label (if hidden? "Show account tables" "Hide account tables")]
      [:button {:type "button"
                :class ["mr-3" "grid" "h-7" "w-7" "shrink-0" "place-items-center" "self-center" "rounded-md"
                        "bg-ho-surface" "text-trading-text-secondary" "hover:text-trading-text"
                        "focus:outline-none" "focus-visible:ring-1" "focus-visible:ring-ho-accent-bright"]
                :aria-expanded (if hidden? "false" "true")
                :aria-label label
                :title label
                :data-role "account-panel-toggle"
                :on {:click [[:actions/toggle-trade-account-panel]]}}
       [:svg {:class ["h-3" "w-3"] :viewBox "0 0 12 12" :aria-hidden "true"}
        [:path {:d (if hidden? chevron-up chevron-down)
                :fill "none"
                :stroke "currentColor"
                :stroke-width "1.5"
                :stroke-linecap "round"
                :stroke-linejoin "round"}]]])))
