(ns hyperopen.views.trade.vol-range.mode-control
  "Price range | Volatility range segmented control of the Scale order type.
  Eager (in :main) because the legacy Scale section renders it; it only emits
  commands. While the lazily loaded Vol Range module is still arriving
  (`pending?`), both choices are disabled so no Vol Range action is
  dispatched before its handler exists."
  (:require [hyperopen.views.trade.order-form-intent-adapter :as intent-adapter]
            [hyperopen.views.trade.vol-range.commands :as commands]))

(defn mode-control
  "Price range | Volatility range segmented control."
  [{:keys [scale-mode eligible? ineligible-reason on-select pending?]}]
  (let [select (or on-select #(intent-adapter/command->actions (commands/select-scale-mode %)))]
    [:div {:class ["flex" "flex-col" "gap-1"] :data-role "vol-range-mode-control"}
     [:div {:role "radiogroup" :aria-label "Scale mode" :data-role "vol-range-mode"
            :aria-busy (boolean pending?)
            :class ["grid" "grid-cols-2" "rounded-lg" "border" "border-ho-border" "overflow-hidden"]}
      (for [[id label] [[:price-range "Price range"] [:volatility-range "Volatility range"]]
            :let [disabled? (or (true? pending?)
                                (and (= id :volatility-range) (false? eligible?)))
                  active? (= scale-mode id)]]
        ^{:key id}
        [:button {:type "button"
                  :role "radio"
                  :aria-checked (boolean active?)
                  :disabled (boolean disabled?)
                  :data-role (str "vol-range-mode-" (name id))
                  :class (into ["h-8" "text-xs" "font-medium" "disabled:cursor-not-allowed" "disabled:opacity-50"]
                               (if active? ["bg-base-200" "text-ho-text"] ["text-ho-text-secondary"]))
                  :on {:click (select id)}}
         label])]
     (when (and (false? eligible?) ineligible-reason)
       [:p {:class ["text-xs" "text-ho-warn"] :data-role "vol-range-ineligible"} ineligible-reason])]))
