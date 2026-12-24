(ns hyperopen.views.strategies.sleeve-settings
  "The sleeve settings panel, rendered from `settings-model`."
  (:require [clojure.string :as str]
            [hyperopen.views.strategies.shared :as shared]))

(def ^:private input-classes
  (into ["h-9" "w-full" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "px-3"
         "text-sm" "text-ho-text" "num"]
        shared/focus-classes))

(defn- field
  [label & children]
  (into [:div {:class ["space-y-1"]}
         [:label {:class ["block" "text-xs" "uppercase" "tracking-[0.08em]" "text-ho-text-secondary"]} label]]
        children))

(defn- error-line
  [error]
  (if error
    [:div {:class ["text-xs" "text-ho-sell-hi"] :role "alert"} (str error)]
    [:div {:class ["hidden"]}]))

(defn- account-field
  [sleeve-id selected-address options note]
  (field "Account"
         (into [:select {:class input-classes
                         :data-role "strategies-account-select"
                         :on {:change [[:actions/strategies-set-sleeve-account sleeve-id [:event.target/value]]]}}]
               (map (fn [{:keys [address label]}]
                      [:option {:value address
                                :selected (= address selected-address)
                                :replicant/key address}
                       label]))
               options)
         (if note
           [:p {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-account-note"} note]
           [:div {:class ["hidden"]}])))

(defn- mode-field
  [sleeve-id mode mode-error]
  (field "Mode"
         [:div {:class ["flex" "gap-2"]}
          (shared/button {:label "Paper" :active? (= :paper mode) :data-role "strategies-mode-paper"
                          :action [[:actions/strategies-set-sleeve-mode sleeve-id :paper]]})
          (shared/button {:label "Live" :active? (= :live mode) :data-role "strategies-mode-live"
                          :action [[:actions/strategies-set-sleeve-mode sleeve-id :live]]})]
         [:p {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-live-note"}
          "Give a live strategy an account of its own. Its orders add to or reduce positions you already hold in the same markets."]
         (if mode-error
           [:p {:class ["text-xs" "text-ho-sell-hi"] :role "alert" :data-role "strategies-mode-error"} mode-error]
           [:div {:class ["hidden"]}])))

(defn- allocated-field
  [sleeve-id allocated-usd allocated-error]
  (field "Allocated capital (USD)"
         [:input {:type "text"
                  :inputmode "decimal"
                  :class input-classes
                  :value (str (or allocated-usd 0))
                  :data-role "strategies-allocated-input"
                  :on {:change [[:actions/strategies-set-sleeve-allocated sleeve-id [:event.target/value]]]}}]
         (error-line allocated-error)))

(defn- arm-field
  [sleeve-id armed? can-arm?]
  [:div {:class ["flex" "flex-wrap" "gap-2"]}
   (shared/button {:label (if armed? "Pause" "Arm")
                   :primary? (not armed?)
                   :disabled? (and (not armed?) (not can-arm?))
                   :title (when (and (not armed?) (not can-arm?)) "Set an account and allocated capital to arm")
                   :data-role "strategies-arm-toggle"
                   :action [[:actions/strategies-set-sleeve-armed sleeve-id (not armed?)]]})])

(defn- flatten-field
  [sleeve-id can-flatten?]
  [:div {:class ["space-y-1"]}
   (shared/button {:label "Flatten"
                   :disabled? (not can-flatten?)
                   :title (when-not can-flatten? "No open run to flatten")
                   :data-role "strategies-flatten"
                   :action [[:actions/strategies-flatten sleeve-id]]})
   [:p {:class ["text-xs" "text-ho-text-secondary"]}
    "Cancels every working order on the dex and closes every position in the strategy's markets, your own included. A run that holds nothing only ends. Never waits for the execution gate."]])

(defn- gate-field
  [gate-status]
  [:p {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-gate-status"}
   (shared/gate-label gate-status)])

(defn- basis-chip
  [basis]
  (shared/chip {:label (if (= :backtest basis) "backtest" "suggested")
                :tone (if (= :backtest basis) :good :neutral)
                :data-role "strategies-parameter-basis"}))

(defn- bounds-text
  [min max]
  (when (or (some? min) (some? max))
    (str "Allowed " (if (some? min) min "any") " to " (if (some? max) max "any"))))

(defn- text-control
  [sleeve-id key role value]
  [:input {:type "text"
           :class input-classes
           :value value
           :data-role role
           :on {:input [[:actions/strategies-set-sleeve-parameter-draft sleeve-id key [:event.target/value]]]
                :blur [[:actions/strategies-commit-sleeve-parameter sleeve-id key]]}}])

(defn- coin-list-control
  [sleeve-id key role value]
  [:textarea {:rows 3
              :class (into ["w-full" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "px-3" "py-2"
                            "text-sm" "text-ho-text"]
                           shared/focus-classes)
              :data-role role
              :on {:input [[:actions/strategies-set-sleeve-parameter-draft sleeve-id key [:event.target/value]]]
                   :blur [[:actions/strategies-commit-sleeve-parameter sleeve-id key]]}}
   value])

(defn- boolean-control
  [sleeve-id key role value]
  (shared/button {:label (if value "On" "Off")
                  :active? (boolean value)
                  :data-role role
                  :action [[:actions/strategies-toggle-sleeve-parameter sleeve-id key]]}))

(defn- parameter-text
  [{:keys [text draft value]}]
  (cond
    (some? draft) (str draft)
    (some? text) text
    (sequential? value) (str/join " " (map str value))
    :else (str value)))

(defn- parameter-row
  [sleeve-id {:keys [key label kind basis value error min max] :as parameter}]
  (let [role (str "strategies-parameter-" (name key))]
    [:div {:class ["space-y-1" "border-t" "border-ho-surface" "pt-3"]
           :replicant/key (str key)
           :data-role "strategies-parameter-row"}
     [:div {:class ["flex" "items-center" "gap-2"]}
      [:span {:class ["text-sm" "text-ho-text"]} label]
      (basis-chip basis)]
     (case kind
       :boolean (boolean-control sleeve-id key role value)
       :coin-list (coin-list-control sleeve-id key role (parameter-text parameter))
       (text-control sleeve-id key role (parameter-text parameter)))
     [:div {:class ["text-xs" "text-ho-text-secondary"]} (or (bounds-text min max) "")]
     (error-line error)]))

(defn- remove-field
  [sleeve-id remove-error]
  [:div {:class ["space-y-1"]}
   (shared/button {:label "Remove sleeve"
                   :data-role "strategies-remove-sleeve"
                   :action [[:actions/strategies-remove-sleeve sleeve-id]]})
   (if remove-error
     [:p {:class ["text-xs" "text-ho-sell-hi"] :role "alert" :data-role "strategies-remove-error"} remove-error]
     [:div {:class ["hidden"]}])])

(defn settings-panel
  [{:keys [sleeve account-options account-note parameters allocated-usd allocated-error mode mode-error armed? can-arm?
           gate-status can-flatten? remove-error]}]
  (let [sleeve-id (:id sleeve)]
    [:aside {:class ["w-full" "shrink-0" "space-y-4" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-4" "lg:w-[360px]"]
             :data-role "strategies-sleeve-settings"}
     [:div {:class ["flex" "items-center"]}
      (shared/section-header "Sleeve settings")
      [:div {:class ["ml-auto"]}
       (shared/button {:label "Close"
                       :data-role "strategies-close-settings"
                       :action [[:actions/strategies-set-settings-open false]]})]]
     (account-field sleeve-id (get-in sleeve [:account :address]) account-options account-note)
     (mode-field sleeve-id mode mode-error)
     (allocated-field sleeve-id allocated-usd allocated-error)
     (gate-field gate-status)
     (arm-field sleeve-id armed? can-arm?)
     (flatten-field sleeve-id can-flatten?)
     (into [:div {:class ["space-y-3"]}
            (shared/section-header "Parameters")]
           (map #(parameter-row sleeve-id %))
           parameters)
     (remove-field sleeve-id remove-error)]))
