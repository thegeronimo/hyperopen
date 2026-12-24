(ns hyperopen.views.strategies.current-run
  "The current-run screen (This weekend): header strip and signal table."
  (:require [hyperopen.views.strategies.shared :as shared]))

(def ^:private health-labels
  {:not-started "Runner not started"
   :ok "Runner ok"
   :read-error "Runner read error"
   :journal-error "Runner journal error"
   :send-refused "Orders not sent"
   :send-error "Runner send error"
   :fills-lost "Runner stopped"})

(defn- health-line
  [health note]
  [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"] :data-role "strategies-runner-health"}
   (shared/chip {:label (get health-labels health (name (or health :not-started)))
                 :tone (case health :ok :good (:read-error :journal-error :send-refused :send-error :fills-lost) :bad :neutral)
                 :data-role "strategies-runner-health-chip"})
   (if note
     [:span {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-runner-note"} note]
     [:span {:class ["hidden"]}])])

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
           runner-health paper-only-warning? gate-status] :as header}
   {:keys [run-state cycle-id skip-reason runner-note]}]
  [:div {:class ["space-y-3"]}
   [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
    [:span {:class ["text-sm" "text-ho-text"] :data-role "strategies-account-label"} account-label]
    (shared/mode-badge mode)
    (shared/armed-badge armed?)
    (if (= :live mode)
      (shared/chip {:label (shared/gate-label gate-status)
                    :tone (if (= :on gate-status) :good :neutral)
                    :data-role "strategies-gate-chip"})
      [:span {:class ["hidden"]}])
    (shared/run-state-chip run-state "strategies-run-state")
    (if cycle-id
      [:span {:class ["text-xs" "text-ho-text-secondary" "num"] :data-role "strategies-cycle-id"} cycle-id]
      [:span {:class ["hidden"]}])
    (if (and (= :skipped run-state) skip-reason)
      [:span {:class ["text-xs" "text-ho-warn"] :data-role "strategies-skip-reason"} skip-reason]
      [:span {:class ["hidden"]}])
    (health-line runner-health runner-note)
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

(def ^:private move-columns
  ["Market" "Fri mid" "Sat mid" "Own move (bps)" "Relative move (bps)"])

(def ^:private target-columns
  ["Target $" "Size" "Executable"])

(def ^:private order-columns
  ["Filled" "Avg px" "Slippage (bps)"])

(defn- columns-for
  [{:keys [show-orders? prior-volume? cap-columns?]}]
  (vec (concat move-columns
               (when prior-volume? ["Prev weekend vol"])
               (when cap-columns? ["Share before cap" "Share"])
               target-columns
               (when show-orders? order-columns)
               ["Status"])))

(defn- cell
  [content & [extra]]
  [:td {:class (into ["px-3" "py-2" "text-right" "num"] extra)} content])

(defn- row-status-text
  [show-orders? eligible? exclusion-reason order-status]
  (cond
    (and show-orders? order-status) (shared/humanize-reason order-status)
    eligible? "Eligible"
    :else (shared/humanize-reason exclusion-reason)))

(defn- table-row
  [{:keys [show-orders? prior-volume? cap-columns?]}
   {:keys [coin ticker reference-mid signal-mid own-move-bps relative-move-bps target-usd size
           executable-size eligible? exclusion-reason trade-href prior-volume-usd share-uncapped share
           order-filled order-avg-px order-cost-bps order-status]}]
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
   (when prior-volume? (cell (shared/format-usd-compact prior-volume-usd)))
   (when cap-columns? (cell (shared/format-share share-uncapped)))
   (when cap-columns? (cell (shared/format-share share)))
   (cell (shared/format-signed-usd target-usd))
   (cell (shared/format-size size))
   (cell (shared/format-size executable-size))
   (when show-orders? (cell (shared/format-size order-filled)))
   (when show-orders? (cell (shared/format-mid order-avg-px)))
   (when show-orders? (cell (shared/format-bps order-cost-bps)))
   [:td {:class (into ["px-3" "py-2" "text-left" "text-xs"]
                      (if eligible? ["text-ho-text"] ["text-ho-text-secondary"]))}
    (row-status-text show-orders? eligible? exclusion-reason order-status)]])

(defn- empty-row
  [reason column-count]
  [:tr {:replicant/key "empty"}
   [:td {:class ["px-3" "py-8" "text-center" "text-sm" "text-ho-text-secondary"]
         :colspan column-count
         :data-role "strategies-empty-reason"}
    reason]])

(defn- summary-text
  [{:keys [eligible-count universe-count read-failed-count cap expected-cost-bps cost-ceiling-bps]}]
  (->> [(when (number? universe-count)
          (str eligible-count " of " universe-count " markets eligible"))
        (when (pos? (or read-failed-count 0))
          (str read-failed-count " read failed"))
        (when cap
          (str "cap " (shared/format-share (:share cap))
               (cond
                 (not (:met? cap)) (str " not met (largest " (shared/format-share (:largest-share cap)) ")")
                 (:binding? cap) (str " binding (" (:passes cap) (if (= 1 (:passes cap)) " pass" " passes") ")")
                 :else " not binding")))
        (when (number? expected-cost-bps)
          (str "expected cost " (.toFixed expected-cost-bps 1) " bps"
               (when (number? cost-ceiling-bps) (str " (ceiling " (.toFixed cost-ceiling-bps 1) ")"))))]
       (remove nil?)
       (interpose " · ")
       (apply str)))

(defn- signal-summary-line
  [summary]
  (if summary
    [:p {:class ["text-xs" "text-ho-text-secondary" "num"] :data-role "strategies-signal-summary"}
     (summary-text summary)]
    [:div {:class ["hidden"]}]))

(defn- signal-table
  [rows empty-reason flags]
  (let [columns (columns-for flags)
        status-index (dec (count columns))]
  [:div {:class ["overflow-x-auto" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg"]}
   [:table {:class ["w-full" "min-w-[1040px]" "text-sm"] :data-role "strategies-signal-table"}
    [:thead
     (into [:tr {:class ["text-xs" "uppercase" "tracking-[0.08em]" "text-ho-text-secondary"]}]
           (map-indexed (fn [i label]
                          [:th {:class ["px-3" "py-2" (if (or (zero? i) (= status-index i)) "text-left" "text-right")]
                                :scope "col"
                                :replicant/key label}
                           label]))
           columns)]
    (into [:tbody {:class ["text-ho-text"]}]
          (if (seq rows)
            (map #(table-row flags %) rows)
            [(empty-row empty-reason (count columns))]))]]))

(defn- step-log-row
  [i {:keys [step-label outcome note zone-clock local-clock]}]
  [:li {:class ["flex" "flex-wrap" "gap-x-3" "text-xs" "text-ho-text-secondary"]
        :replicant/key (str i)
        :data-role "strategies-step-log-row"}
   [:span {:class ["text-ho-text"]} step-label]
   [:span outcome]
   [:span note]
   [:span {:class ["num"]} zone-clock]
   [:span {:class ["num"]} local-clock]])

(defn- step-log-list
  [rows]
  (into [:ul {:class ["space-y-1" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-3"]
              :data-role "strategies-step-log"}]
        (if (seq rows)
          (map-indexed step-log-row rows)
          [[:li {:class ["text-xs" "text-ho-text-secondary"] :replicant/key "none"} "No steps run yet"]])))

(defn- result-line
  [{:keys [net-bps gross-bps cost-bps result-usd]}]
  [:div {:class ["flex" "flex-wrap" "gap-4" "text-sm" "text-ho-text" "num"]
         :data-role "strategies-run-result"}
   [:span (str "Net " (shared/format-bps net-bps) " bps")]
   [:span (str "Gross " (shared/format-bps gross-bps) " bps")]
   [:span (str "Cost " (shared/format-bps cost-bps) " bps")]
   [:span (str "Result " (shared/format-signed-usd result-usd))]])

(defn- replay-row
  [{:keys [id cycle-id eligible-count net-bps result-usd]}]
  [:tr {:class ["border-t" "border-ho-surface"] :replicant/key (str id) :data-role "strategies-replay-row"}
   [:td {:class ["px-3" "py-1" "text-left"]} cycle-id]
   [:td {:class ["px-3" "py-1" "text-right" "num"]} (if (number? eligible-count) (str eligible-count) "-")]
   [:td {:class ["px-3" "py-1" "text-right" "num"]} (shared/format-bps net-bps)]
   [:td {:class ["px-3" "py-1" "text-right" "num"]} (shared/format-signed-usd result-usd)]])

(defn- replay-section
  [sleeve-id {:keys [label busy? rows sizing-note]}]
  [:div {:class ["space-y-2"] :data-role "strategies-replay"}
   [:div {:class ["flex" "flex-wrap" "items-center" "gap-3"]}
    (shared/button {:label "Replay last 8 weekends"
                    :data-role "strategies-replay-start"
                    :disabled? busy?
                    :action [[:actions/strategies-start-replay sleeve-id 8]]})
    [:span {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-replay-status"} (or label "")]
    [:span {:class ["text-xs" "text-ho-text-secondary"] :data-role "strategies-replay-sizing"} (or sizing-note "")]]
   (if (seq rows)
     [:table {:class ["w-full" "text-xs" "text-ho-text"] :data-role "strategies-replay-table"}
      [:thead
       [:tr {:class ["uppercase" "text-ho-text-secondary"]}
        [:th {:class ["px-3" "py-1" "text-left"] :scope "col"} "Cycle"]
        [:th {:class ["px-3" "py-1" "text-right"] :scope "col"} "Eligible"]
        [:th {:class ["px-3" "py-1" "text-right"] :scope "col"} "Net bps"]
        [:th {:class ["px-3" "py-1" "text-right"] :scope "col"} "Result"]]]
      (into [:tbody] (map replay-row) rows)]
     [:span {:class ["hidden"]}])])

(defn- dev-clock-panel
  [{:keys [enabled? label next-at-ms]}]
  (if enabled?
    [:div {:class ["flex" "flex-wrap" "items-center" "gap-3" "rounded-lg" "border" "border-ho-surface" "p-3"]
           :data-role "strategies-dev-clock"}
     [:span {:class ["text-xs" "text-ho-text-secondary"]} (str "Development clock: " label)]
     (shared/button {:label "Jump to next step"
                     :data-role "strategies-dev-jump"
                     :disabled? (nil? next-at-ms)
                     :action [[:actions/strategies-set-dev-clock next-at-ms] [:actions/strategies-tick]]})
     (shared/button {:label "Tick now"
                     :data-role "strategies-dev-tick"
                     :action [[:actions/strategies-tick]]})
     (shared/button {:label "Use system clock"
                     :data-role "strategies-dev-system"
                     :action [[:actions/strategies-set-dev-clock nil] [:actions/strategies-tick]]})]
    [:div {:class ["hidden"]}]))

(defn- pending-action-banner
  [{:keys [kind label action message]}]
  [:div {:class ["flex" "flex-wrap" "items-center" "gap-3" "rounded-lg" "border" "border-ho-border-sell" "bg-ho-sell-soft-deep" "p-3"]
         :data-role "strategies-pending-action"
         :data-kind (name kind)}
   [:span {:class ["text-sm" "text-ho-text"]} (or message "This run needs you.")]
   [:div {:class ["ml-auto"]}
    (shared/button {:label label :primary? true :data-role "strategies-pending-action-button" :action action})]])

(defn- approve-control
  [sleeve-id refusal]
  [:div {:class ["space-y-2"]}
   (shared/button {:label "Approve entry"
                   :primary? true
                   :disabled? (some? refusal)
                   :data-role "strategies-approve-entry"
                   :action [[:actions/strategies-approve-entry sleeve-id]]})
   (if refusal
     [:p {:class ["text-xs" "text-ho-warn"] :data-role "strategies-approval-refusal"} refusal]
     [:div {:class ["hidden"]}])])

(defn- approval-panel
  [sleeve-id {:keys [state refusal orders-count long-usd short-usd projected-margin-usd window-end-clock answered total]}]
  [:div {:class ["space-y-2" "rounded-lg" "border" "border-ho-warn" "bg-ho-bg" "p-3"]
         :data-role "strategies-entry-approval"}
   [:div {:class ["flex" "flex-wrap" "items-center" "gap-x-4" "gap-y-1" "text-sm" "text-ho-text" "num"]}
    [:span {:data-role "strategies-approval-orders"} (str orders-count " orders")]
    [:span (str "Long " (shared/format-usd long-usd))]
    [:span (str "Short " (shared/format-usd short-usd))]
    [:span (str "Projected margin " (shared/format-usd projected-margin-usd))]
    [:span {:data-role "strategies-approval-window"} (str "Window ends " (or window-end-clock "-"))]]
   (if (= :pending state)
     (approve-control sleeve-id refusal)
     [:div {:class ["space-y-1" "text-sm" "text-ho-text"]}
      [:div {:data-role "strategies-approval-state"} "Approved"]
      [:div {:class ["text-xs" "text-ho-text-secondary" "num"] :data-role "strategies-approval-progress"}
       (str answered " of " total " orders answered")]])])

(defn- residual-alert
  [residual-count]
  (if residual-count
    (shared/banner {:tone :bad
                    :data-role "strategies-residual-alert"
                    :text (str residual-count (if (= 1 residual-count) " position" " positions")
                               " still open after the exit window")})
    [:div {:class ["hidden"]}]))

(defn- run-detail-link
  [run-detail-path]
  (if run-detail-path
    (shared/button {:label "Open run detail"
                    :data-role "strategies-open-run-detail"
                    :action [[:actions/navigate run-detail-path]]})
    [:div {:class ["hidden"]}]))

(defn current-run-view
  [{:keys [header table empty-reason strategy-name sleeve-id result replay dev-clock step-log
           approval show-orders? residual-count run-detail-path pending-action signal-summary] :as model}
   _opts]
  [:div {:class ["min-w-0" "flex-1" "space-y-4"] :data-role "strategies-current-run"}
   [:h1 {:class ["text-xl" "text-ho-text"]} (or strategy-name "This weekend")]
   (header-strip header model)
   (if pending-action (pending-action-banner pending-action) [:div {:class ["hidden"]}])
   (residual-alert residual-count)
   (if approval (approval-panel sleeve-id approval) [:div {:class ["hidden"]}])
   (signal-summary-line signal-summary)
   (signal-table table empty-reason {:show-orders? show-orders?
                                     :prior-volume? (:prior-volume? signal-summary)
                                     :cap-columns? (:cap-columns? signal-summary)})
   (step-log-list step-log)
   (if result (result-line result) [:div {:class ["hidden"]}])
   (run-detail-link run-detail-path)
   (replay-section sleeve-id replay)
   (dev-clock-panel dev-clock)])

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
