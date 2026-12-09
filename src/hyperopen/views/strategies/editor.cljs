(ns hyperopen.views.strategies.editor
  "The strategy document editor panel on Strategies home: the document as
  EDN text, every validation error in plain language, a target preview on
  the most recent stored snapshots, and Save or Cancel. Renders
  `editor-model/editor-model` only."
  (:require [hyperopen.views.strategies.shared :as shared]))

(defn- error-list
  [errors]
  (if (seq errors)
    (into [:ul {:class ["space-y-1" "text-sm" "text-ho-sell-hi"] :role "alert" :data-role "strategies-editor-errors"}]
          (map-indexed (fn [i text]
                         [:li {:replicant/key (str i)
                               :data-role "strategies-editor-error"}
                          text]))
          errors)
    [:p {:class ["text-sm" "text-ho-accent-bright"] :data-role "strategies-editor-valid"}
     "The document validates."]))

(defn- preview-row
  [{:keys [coin target-usd eligible? exclusion-reason]}]
  [:tr {:class ["border-b" "border-ho-surface" "last:border-b-0"]
        :replicant/key coin
        :data-role "strategies-editor-preview-row"}
   [:td {:class ["px-2" "py-1" "text-xs" "text-ho-text"]} coin]
   [:td {:class ["px-2" "py-1" "text-right" "text-xs" "num" "text-ho-text"]}
    (if eligible? (shared/format-signed-usd target-usd) "--")]
   [:td {:class ["px-2" "py-1" "text-xs" "text-ho-text-secondary"]}
    (if eligible? "Eligible" (shared/humanize-reason exclusion-reason))]])

(defn- preview-block
  [{:keys [preview no-preview-reason]}]
  (cond
    (:error preview)
    (shared/banner {:tone :warn :data-role "strategies-editor-preview-error" :text (:error preview)})

    preview
    [:div {:class ["space-y-2"] :data-role "strategies-editor-preview"}
     [:p {:class ["text-xs" "text-ho-text-secondary"]}
      (str "Targets on the snapshots of " (:source-cycle-id preview) " (" (:source-run-id preview) "): "
           (:eligible-count preview) " eligible, gross " (shared/format-usd (:gross-usd preview))
           ". Showing the " (:shown preview) " largest of " (:total preview) ".")]
     [:div {:class ["overflow-x-auto" "rounded-lg" "border" "border-ho-surface"]}
      [:table {:class ["w-full" "border-collapse"]}
       [:thead
        [:tr {:class ["border-b" "border-ho-surface" "bg-ho-bg-deep" "text-xs" "text-ho-text-secondary"]}
         [:th {:class ["px-2" "py-1" "text-left" "font-normal"]} "Market"]
         [:th {:class ["px-2" "py-1" "text-right" "font-normal"]} "Target $"]
         [:th {:class ["px-2" "py-1" "text-left" "font-normal"]} "Status"]]]
       (into [:tbody] (map preview-row (:rows preview)))]]]

    no-preview-reason
    [:p {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-editor-no-preview"} no-preview-reason]

    :else [:div {:class ["hidden"]}]))

(defn editor-panel
  [{:keys [title text errors valid? save-label] :as model}]
  [:section {:class ["space-y-3" "rounded-lg" "border" "border-ho-border-accent" "bg-ho-bg" "p-4"]
             :data-role "strategies-editor"}
   [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
    [:h2 {:class ["text-lg" "text-ho-text"] :data-role "strategies-editor-title"} title]
    [:div {:class ["ml-auto" "flex" "gap-2"]}
     (shared/button {:label "Cancel"
                     :data-role "strategies-editor-cancel"
                     :action [[:actions/strategies-close-editor]]})
     (shared/button {:label save-label
                     :primary? true
                     :disabled? (not valid?)
                     :title (when-not valid? "Fix the errors below to save")
                     :data-role "strategies-editor-save"
                     :action [[:actions/strategies-save-editor]]})]]
   [:p {:class ["text-xs" "text-ho-text-secondary"]}
    "The whole document, as EDN. Saving stores it as a new imported version; existing sleeves keep the version they run. A live sleeve on an imported version needs one completed paper run of that version first."]
   [:textarea {:class ["h-72" "w-full" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg-deep" "p-3" "font-mono" "text-xs" "text-ho-text"
                       "focus:outline-none" "focus:ring-2" "focus:ring-ho-accent"]
               :spellcheck "false"
               :value text
               :data-role "strategies-editor-text"
               :on {:input [[:actions/strategies-set-editor-text [:event.target/value]]]}}]
   (error-list errors)
   (preview-block model)])
