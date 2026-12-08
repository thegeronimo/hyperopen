(ns hyperopen.views.strategies.current-run
  "The current-run screen (This weekend): header strip and signal table."
  (:require [hyperopen.views.strategies.shared :as shared]))

(def ^:private health-labels
  {:not-started "Runner not started"
   :healthy "Runner healthy"
   :degraded "Runner degraded"
   :stalled "Runner stalled"})

(defn- health-chip
  [health]
  (shared/chip {:label (get health-labels health (name (or health :not-started)))
                :tone (case health :healthy :good (:degraded :stalled) :bad :neutral)
                :data-role "strategies-runner-health"}))

(defn- next-step-card
  [{:keys [next-step countdown-label zone-clock local-clock]}]
  [:div {:class ["rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-3"]
         :data-role "strategies-stat-next-step"}
   [:div {:class ["text-xs" "uppercase" "tracking-[0.08em]" "text-ho-text-secondary"]} "Next step"]
   [:div {:class ["mt-1" "text-sm" "text-ho-text"]} (or (:label next-step) "No step scheduled")]
   [:div {:class ["text-xs" "text-ho-text-secondary"]} (or zone-clock "")]
   [:div {:class ["text-xs" "text-ho-text-secondary"]} (or local-clock "")]
   [:div {:class ["mt-1" "text-lg" "text-ho-text" "num"]
          :data-role "strategies-countdown"}
    (or countdown-label "")]])

(defn- header-strip
  [{:keys [account-label mode armed? long-usd short-usd gross-usd projected-margin-usd
           runner-health paper-only-warning?] :as header}]
  [:div {:class ["space-y-3"]}
   [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
    [:span {:class ["text-sm" "text-ho-text"] :data-role "strategies-account-label"} account-label]
    (shared/mode-badge mode)
    (shared/armed-badge armed?)
    (health-chip runner-health)
    [:div {:class ["ml-auto"]}
     (shared/button {:label "Settings"
                     :data-role "strategies-open-settings"
                     :action [[:actions/strategies-set-settings-open true]]})]]
   [:div {:class ["grid" "grid-cols-2" "gap-3" "lg:grid-cols-5"]}
    (shared/stat-card "Long" (shared/format-usd long-usd) "strategies-stat-long")
    (shared/stat-card "Short" (shared/format-usd short-usd) "strategies-stat-short")
    (shared/stat-card "Gross" (shared/format-usd gross-usd) "strategies-stat-gross")
    (shared/stat-card "Projected margin" (shared/format-usd projected-margin-usd) "strategies-stat-margin")
    (next-step-card header)]
   (if paper-only-warning?
     (shared/banner {:tone :warn
                     :data-role "strategies-operating-model-warning"
                     :text "The browser must stay open with the agent session unlocked at each scheduled step. A Sunday exit backstop is not configured."})
     [:div {:class ["hidden"]}])])

(def ^:private columns
  ["Market" "Fri mid" "Sat mid" "Own move (bps)" "Relative move (bps)" "Target $" "Size" "Executable" "Status"])

(defn- cell
  [content & [extra]]
  [:td {:class (into ["px-3" "py-2" "text-right" "num"] extra)} content])

(defn- table-row
  [{:keys [coin ticker reference-mid signal-mid own-move-bps relative-move-bps target-usd size
           executable-size eligible? exclusion-reason trade-href]}]
  [:tr {:class (into ["border-t" "border-ho-surface"] (when-not eligible? ["opacity-60"]))
        :replicant/key (str coin)
        :data-role "strategies-signal-row"}
   [:td {:class ["px-3" "py-2" "text-left"]}
    [:a {:href trade-href
         :class (into ["text-ho-accent-bright" "hover:underline"] shared/focus-classes)
         :data-role "strategies-trade-link"}
     ticker]]
   (cell (shared/format-mid reference-mid))
   (cell (shared/format-mid signal-mid))
   (cell (shared/format-bps own-move-bps))
   (cell (shared/format-bps relative-move-bps))
   (cell (shared/format-signed-usd target-usd))
   (cell (shared/format-size size))
   (cell (shared/format-size executable-size))
   [:td {:class (into ["px-3" "py-2" "text-left" "text-xs"]
                      (if eligible? ["text-ho-text"] ["text-ho-text-secondary"]))}
    (if eligible? "Eligible" (or exclusion-reason "Excluded"))]])

(defn- empty-row
  [reason]
  [:tr {:replicant/key "empty"}
   [:td {:class ["px-3" "py-8" "text-center" "text-sm" "text-ho-text-secondary"]
         :colspan (count columns)
         :data-role "strategies-empty-reason"}
    reason]])

(defn- signal-table
  [rows empty-reason]
  [:div {:class ["overflow-x-auto" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg"]}
   [:table {:class ["w-full" "min-w-[820px]" "text-sm"] :data-role "strategies-signal-table"}
    [:thead
     (into [:tr {:class ["text-xs" "uppercase" "tracking-[0.08em]" "text-ho-text-secondary"]}]
           (map-indexed (fn [i label]
                          [:th {:class ["px-3" "py-2" (if (or (zero? i) (= 8 i)) "text-left" "text-right")]
                                :scope "col"
                                :replicant/key label}
                           label]))
           columns)]
    (into [:tbody {:class ["text-ho-text"]}]
          (if (seq rows)
            (map table-row rows)
            [(empty-row empty-reason)]))]])

(defn current-run-view
  [{:keys [header table empty-reason strategy-name]} {:keys [run-note?]}]
  [:div {:class ["min-w-0" "flex-1" "space-y-4"] :data-role "strategies-current-run"}
   [:h1 {:class ["text-xl" "text-ho-text"]} (or strategy-name "This weekend")]
   (header-strip header)
   (if run-note?
     (shared/banner {:tone :info
                     :data-role "strategies-run-detail-note"
                     :text "Run detail arrives with execution."})
     [:div {:class ["hidden"]}])
   (signal-table table empty-reason)])

(defn no-sleeve-view
  [strategy-id]
  [:div {:class ["rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-6" "space-y-3"]
         :data-role "strategies-no-sleeve"}
   [:p {:class ["text-sm" "text-ho-text-secondary"]}
    "This strategy has no sleeve yet. Add a sleeve to see its schedule and signals."]
   (shared/button {:label "Add a sleeve"
                   :primary? true
                   :data-role "strategies-add-sleeve"
                   :action [[:actions/strategies-add-sleeve strategy-id]]})])
