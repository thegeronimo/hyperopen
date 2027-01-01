(ns hyperopen.views.footer.diagnostics-drawer
  (:require [hyperopen.views.ui.dialog-focus :as dialog-focus]))

(def ^:private focus-on-render
  (dialog-focus/dialog-focus-on-render
   {:restore-selector "[data-role='footer-connection-meter-button']"
    :yield-focus? true}))

(def ^:private banner-tone-classes
  {:warning ["border-warning/40" "bg-warning/10" "text-warning"]
   :error ["border-error/40" "bg-error/10" "text-error"]
   :info ["border-info/40" "bg-info/10" "text-info"]})

(defn banner-classes
  [tone]
  (get banner-tone-classes tone ["border-base-300" "bg-base-200/50" "text-base-content"]))

(defn- icon-close
  []
  [:svg {:width "12" :height "12" :viewBox "0 0 12 12" :fill "none" :aria-hidden "true"}
   [:path {:d "M2.5 2.5 L9.5 9.5 M9.5 2.5 L2.5 9.5"
           :stroke "currentColor"
           :stroke-width "1.4"
           :stroke-linecap "round"}]])

(defn- icon-copy
  []
  [:svg {:width "12" :height "12" :viewBox "0 0 12 12" :fill "none" :aria-hidden "true"}
   [:rect {:x "3.5" :y "3.5" :width "6" :height "6.5" :rx "1"
           :stroke "currentColor" :stroke-width "1.1"}]
   [:path {:d "M2 7.5 V2.5 A1 1 0 0 1 3 1.5 H7.5"
           :stroke "currentColor" :stroke-width "1.1"}]])

(defn- icon-refresh
  []
  [:svg {:width "12" :height "12" :viewBox "0 0 12 12" :fill "none" :aria-hidden "true"}
   [:path {:d "M10 4 A4 4 0 1 0 10.5 7.5"
           :stroke "currentColor"
           :stroke-width "1.3"
           :stroke-linecap "round"
           :fill "none"}]
   [:path {:d "M7 3.5 L10 4 L10 1"
           :stroke "currentColor"
           :stroke-width "1.3"
           :stroke-linecap "round"
           :stroke-linejoin "round"
           :fill "none"}]])

(defn- icon-chevron
  []
  [:svg {:class ["hx-support-chev"]
         :width "12" :height "12" :viewBox "0 0 12 12" :fill "none" :aria-hidden "true"}
   [:path {:d "M3 4.5 L6 7.5 L9 4.5"
           :stroke "currentColor"
           :stroke-width "1.4"
           :stroke-linecap "round"
           :stroke-linejoin "round"}]])

(defn- tone-class
  [tone]
  (case tone
    :ok "tone-ok"
    :err "tone-err"
    :muted "tone-muted"
    "tone-warn"))

(defn- copy-button
  [copy-status]
  (let [copied? (= :success (:kind copy-status))
        attrs {:type "button"
               :class ["hx-btn" "ghost" (when copied? "done")]
               :on {:click [[:actions/ws-diagnostics-copy]]}}
        children (if copied?
                   ["✓" [:span "Copied"]]
                   [(icon-copy) [:span "Copy diagnostics"]])]
    (into [:button attrs] children)))

(defn- reconnect-button
  [{:keys [state reconnect-control]}]
  (when (not= :online state)
    (let [reconnecting? (:reconnecting? reconnect-control)]
      (into
       [:button {:type "button"
                 :class ["hx-btn" "primary"]
                 :disabled (:disabled? reconnect-control)
                 :on {:click [[:actions/ws-diagnostics-reconnect-now]]}
                 :data-role "connection-diagnostics-reconnect"}]
       (if reconnecting?
         [[:span {:class ["hx-spin"]
                  :data-role "connection-diagnostics-reconnect-spinner"}]
          [:span (:label reconnect-control)]]
         [(icon-refresh)
          [:span (:label reconnect-control)]])))))

(defn- fact-row
  [{:keys [data-role label tone value]}]
  [:div {:class ["hx-fact"]
         :data-role data-role}
   [:dt {:class ["hx-fact-label"]} label]
   [:dd {:class ["hx-fact-value" (tone-class tone)]} value]])

(defn- fact-list
  [rows]
  (into [:dl {:class ["hx-facts"]}]
        (map fact-row)
        rows))

(defn- status-rows
  [rows]
  (fact-list
   (for [{:keys [key] :as row} rows]
     (assoc row :data-role (str "connection-diagnostics-row-" key)))))

(defn- rate-limit-notice
  [{:keys [active? retry-in-seconds]}]
  (when active?
    [:div {:class ["hx-rate-limit"]
           :data-role "connection-diagnostics-rate-limit"}
     [:span {:class ["hx-rate-limit-title"]} "Rate limited"]
     [:span {:class ["hx-rate-limit-detail"]}
      (if retry-in-seconds
        (str "Market data requests are being throttled. Retrying in "
             retry-in-seconds
             "s.")
        "Market data requests are being throttled. Retrying automatically.")]]))

(defn- copy-status-view
  [copy-status]
  (when (= :error (:kind copy-status))
    [:div {:class ["hx-copy-error"]}
     [:div (:message copy-status)]
     (when-let [fallback-json (:fallback-json copy-status)]
       [:pre {:tabindex "0"} fallback-json])]))

(defn- muted-rows
  [data-role rows]
  (for [row rows]
    (assoc row :tone :muted :data-role data-role)))

(defn- support-details
  [{:keys [copy-status support]}]
  (let [{:keys [counters events feeds]} support
        {:keys [more problems summary]} feeds]
    [:details {:class ["hx-support"]
               :data-role "connection-diagnostics-support"}
     [:summary {:class ["hx-support-head"]
                :tabindex "0"
                :data-role "connection-diagnostics-support-toggle"}
      [:span "Support details"]
      (icon-chevron)]
     [:div {:class ["hx-support-body"]}
      [:div
       (copy-button copy-status)
       [:p {:class ["hx-support-hint"]}
        "Paste this into your support message. Your wallet address is removed."]
       (copy-status-view copy-status)]
      [:h3 {:class ["hx-support-title"]}
       (if (seq problems) "Needs attention" "Data feeds")]
      (fact-list
       (concat
        (for [problem problems]
          (assoc problem
                 :tone :warn
                 :data-role "connection-diagnostics-problem-feed"))
        (when more
          [{:label more :value "" :tone :muted}])
        (when summary
          (muted-rows "connection-diagnostics-feed-summary" [summary]))))
      [:h3 {:class ["hx-support-title"]} "This session"]
      (fact-list
       (if (or (seq events) (seq counters))
         (concat (muted-rows "connection-diagnostics-event" events)
                 (muted-rows "connection-diagnostics-counter" counters))
         [{:label "No connection events yet" :value "" :tone :muted}]))]]))

(defn- panel-head
  [{:keys [rate-limit reason title tone] :as diagnostics}]
  [:div {:class ["hx-pop-head"]}
   [:div {:class ["hx-pop-head-top"]}
    [:span {:class ["hx-dot" (tone-class tone)]}]
    [:h2 {:class ["hx-head-title"]
          :data-role "connection-diagnostics-title"}
     title]
    [:button {:type "button"
              :class ["hx-close"]
              :aria-label "Close"
              :data-role "connection-diagnostics-close"
              :on {:click [[:actions/close-ws-diagnostics]]}}
     (icon-close)]]
   (when reason
     [:p {:class ["hx-reason"]
          :data-role "connection-diagnostics-reason"}
      reason])
   (rate-limit-notice rate-limit)
   (reconnect-button diagnostics)])

(defn render
  [diagnostics]
  [:div {:class ["hx-pop-layer"]
         :data-role "connection-diagnostics-layer"}
   [:button {:type "button"
             :class ["hx-pop-backdrop"]
             :aria-label "Close diagnostics"
             :data-role "connection-diagnostics-backdrop"
             :on {:click [[:actions/close-ws-diagnostics]]}}]
   [:div {:class ["hx-pop"]
          :role "dialog"
          :aria-label "Connection status"
          :tabindex "-1"
          :data-role "connection-diagnostics-popover"
          :replicant/on-render focus-on-render
          :on {:keydown [[:actions/handle-ws-diagnostics-keydown [:event/key]]]}}
    (panel-head diagnostics)
    [:div {:class ["hx-pop-body"]
           :data-role "connection-diagnostics-body"}
     (status-rows (:rows diagnostics))
     (support-details diagnostics)]]])
