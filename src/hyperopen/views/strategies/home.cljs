(ns hyperopen.views.strategies.home
  "The Strategies home screen: every strategy with its sleeves."
  (:require [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.view-model :as vm]
            [hyperopen.views.strategies.editor :as editor]
            [hyperopen.views.strategies.shared :as shared]))

(defn- next-step-text
  [{:keys [label countdown-ms]}]
  (when label
    (str "Next: " label
         (when (number? countdown-ms)
           (str " in " (vm/countdown-label countdown-ms))))))

(defn- sleeve-row
  [strategy-id {:keys [id mode armed? allocated-usd account-label next-step run-state last-run-summary removable? needs-action?]}]
  [:div {:class ["flex" "flex-wrap" "items-center" "gap-3" "rounded-lg" "border" "border-ho-surface" "px-3" "py-2"]
         :replicant/key id
         :data-role "strategies-sleeve-row"}
   (shared/mode-badge mode)
   (shared/armed-badge armed?)
   (if run-state
     (shared/run-state-chip run-state "strategies-sleeve-run-state")
     [:span {:class ["hidden"]}])
   (if needs-action?
     (shared/chip {:label "Needs you" :tone :bad :data-role "strategies-sleeve-needs-action"})
     [:span {:class ["hidden"]}])
   [:span {:class ["text-sm" "text-ho-text" "num"]} (shared/format-usd allocated-usd)]
   [:span {:class ["text-xs" "text-ho-text-secondary"]} account-label]
   [:span {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-sleeve-next-step"}
    (or (next-step-text next-step) "")]
   [:div {:class ["ml-auto" "flex" "gap-2"]}
    (if removable?
      (shared/button {:label "Remove"
                      :data-role "strategies-remove-sleeve-row"
                      :action [[:actions/strategies-remove-sleeve id]]})
      [:span {:class ["hidden"]}])
    (if (:href last-run-summary)
      (shared/button {:label "Last run"
                      :data-role "strategies-open-last-run"
                      :action [[:actions/navigate (:href last-run-summary)]]})
      [:span {:class ["hidden"]}])
    (shared/button {:label "Open"
                    :data-role "strategies-open-sleeve"
                    :action [[:actions/strategies-select-sleeve id]
                             [:actions/navigate (actions/strategy-path strategy-id)]]})]])

(defn- strategy-card
  [{:keys [id name version origin description sleeves]}]
  (into
   [:section {:class ["rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-4" "space-y-3"]
              :replicant/key (str id)
              :data-role "strategies-strategy-card"}
    [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
     [:h2 {:class ["text-lg" "text-ho-text"]} name]
     (shared/chip {:label (str "v" version) :tone :neutral :data-role "strategies-version-chip"})
     (shared/chip {:label (if (= :imported origin) "Imported" "Shipped")
                   :tone (if (= :imported origin) :warn :neutral)
                   :data-role "strategies-origin-chip"})
     [:div {:class ["ml-auto" "flex" "flex-wrap" "gap-2"]}
      (shared/button {:label "Export"
                      :data-role "strategies-export-document"
                      :action [[:actions/strategies-export-document id]]})
      (shared/button {:label "Edit"
                      :data-role "strategies-open-editor"
                      :action [[:actions/strategies-open-editor id]]})
      (shared/button {:label "Add sleeve"
                      :primary? true
                      :data-role "strategies-add-sleeve"
                      :action [[:actions/strategies-add-sleeve id]]})]]
    [:p {:class ["text-sm" "text-ho-text-secondary"]} description]]
   (if (seq sleeves)
     (map #(sleeve-row id %) sleeves)
     [[:p {:class ["text-sm" "text-ho-text-secondary"] :replicant/key "none"}
       "No sleeves yet. Add one to see this strategy's next steps."]])))

(defn home-view
  [{:keys [strategies load-error editor]}]
  (into
   [:div {:class ["mx-auto" "w-full" "max-w-[1100px]" "space-y-4" "p-4"]
          :data-role "strategies-home"}
    [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
     [:h1 {:class ["text-xl" "text-ho-text"]} "Strategies"]
     [:div {:class ["ml-auto"]}
      (shared/button {:label "Import strategy"
                      :title "Read a strategy document (EDN) from a file on this computer"
                      :data-role "strategies-import"
                      :action [[:actions/strategies-import-document]]})]]
    (if editor
      (editor/editor-panel editor)
      [:div {:class ["hidden"]}])
    (shared/banner {:tone :info
                    :data-role "strategies-paper-note"
                    :text "Strategies run in paper mode. Nothing is sent to the exchange."})
    (if load-error
      (shared/banner {:tone :bad :data-role "strategies-load-error" :text (str load-error)})
      [:div {:class ["hidden"]}])]
   (map strategy-card strategies)))
