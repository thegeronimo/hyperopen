(ns hyperopen.views.footer.build-badge
  "The footer's release badge: how old this release is, whether a newer one is
  out and, in its popover, what changed."
  (:require [hyperopen.release.build :as build]
            [hyperopen.release.check :as check]
            [hyperopen.views.ui.dialog-focus :as dialog-focus]))

(def ^:private popover-id "footer-build-popover")
(def ^:private title-id "footer-build-popover-title")

(def ^:private focus-on-render
  (dialog-focus/dialog-focus-on-render
   {:restore-selector "[data-role='footer-build-id']"}))

(def ^:private titles
  {:latest "You're on the latest release"
   :newer "A newer release is out"
   :checking "Checking for a newer release…"
   :failed "Couldn't check for a newer release"
   :development "Development build"})

(defn- icon-refresh
  []
  [:svg {:width "12" :height "12" :viewBox "0 0 12 12" :fill "none" :aria-hidden "true"}
   [:path {:d "M10 4 A4 4 0 1 0 10.5 7.5"
           :stroke "currentColor"
           :stroke-width "1.3"
           :stroke-linecap "round"}]
   [:path {:d "M7 3.5 L10 4 L10 1"
           :stroke "currentColor"
           :stroke-width "1.3"
           :stroke-linecap "round"
           :stroke-linejoin "round"}]])

(defn- icon-close
  []
  [:svg {:width "12" :height "12" :viewBox "0 0 12 12" :fill "none" :aria-hidden "true"}
   [:path {:d "M2.5 2.5 L9.5 9.5 M9.5 2.5 L2.5 9.5"
           :stroke "currentColor"
           :stroke-width "1.4"
           :stroke-linecap "round"}]])

(defn- badge-text
  [verdict {:keys [short deployed-at]} now-ms]
  (let [age (build/relative-time now-ms deployed-at)]
    (cond
      (= :newer verdict) "New release"
      (= :development verdict) "Development build"
      age (str "Released " age)
      :else (str "Build " short))))

(defn- age-text
  [verdict {:keys [deployed-at]} now-ms]
  (when-let [age (build/relative-time now-ms deployed-at)]
    (case verdict
      :newer (str "Yours was released " age)
      :development (str "Built " age)
      (str "Released " age ", " (build/release-date-text deployed-at)))))

(defn- staging-label
  [{:keys [env]}]
  (when (= "staging" env)
    [:span {:class ["release-env"]
            :data-role "footer-build-env"}
     "Staging"]))

(defn- message
  [verdict build* sending?]
  (cond
    (not= :newer verdict)
    (some->> (build/what-changed build*) (str "What changed: "))

    sending?
    "Something is still being sent. Refreshing now could cut it off."

    :else
    "Refresh when you're ready. An order you're still filling in will be cleared."))

(defn- refresh-row
  [sending?]
  [:div {:class ["hx-actions"]}
   [:button {:type "button"
             :class ["hx-btn" (if sending? "ghost" "primary")]
             :data-role "footer-build-refresh"
             :on {:click [[:actions/refresh-to-latest-release]]}}
    (icon-refresh)
    [:span (if sending? "Refresh anyway" "Refresh")]]])

(defn- copy-button
  [build* copy-status]
  [:button {:type "button"
            :class ["release-copy"]
            :data-role "footer-build-copy"
            :on {:click [[:actions/copy-build-info (build/copy-text build*)]]}}
   [:span {:aria-live "polite"}
    (case (:kind copy-status)
      :copied "Copied"
      :failed "Couldn't copy"
      "Copy build info")]])

(defn- popover
  [verdict {:keys [short sha] :as build*} {:keys [now-ms copy-status sending?]}]
  (let [age (age-text verdict build* now-ms)
        message* (message verdict build* sending?)]
    [:div {:class ["hx-pop-layer" "release-pop-layer"]
           :data-role "footer-build-layer"}
     [:button {:type "button"
               :class ["hx-pop-backdrop"]
               :tabindex "-1"
               :aria-label "Close release details"
               :data-role "footer-build-backdrop"
               :on {:click [[:actions/close-release-popover]]}}]
     [:div {:class ["hx-pop" "release-pop"]
            :id popover-id
            :role "dialog"
            :aria-labelledby title-id
            :tabindex "-1"
            :data-role "footer-build-popover"
            :data-verdict (name verdict)
            :replicant/on-render focus-on-render
            :on {:keydown [[:actions/handle-release-popover-keydown [:event/key]]]}}
      [:div {:class ["hx-pop-head"]}
       [:div {:class ["hx-head-text"]}
        [:div {:class ["hx-head-title"]
               :id title-id
               :role "status"
               :data-role "footer-build-title"}
         (titles verdict)]
        [:div {:class ["release-meta"]
               :data-role "footer-build-age"}
         age]]
       [:button {:type "button"
                 :class ["hx-close"]
                 :aria-label "Close"
                 :data-role "footer-build-close"
                 :on {:click [[:actions/close-release-popover]]}}
        (icon-close)]]
      (when message*
        [:div {:class ["hx-reason"]
               :data-role "footer-build-message"}
         message*])
      (when (= :newer verdict)
        (refresh-row sending?))
      [:div {:class ["release-foot"]}
       [:span {:title sha
               :data-role "footer-build-sha"}
        "Build "
        [:span {:class ["o-mono"]} short]]
       (copy-button build* copy-status)]]]))

(defn render
  "`release` is the `:release` slice of the app state. `sending?` is whether
  something is on its way that a refresh could cut off."
  [{:keys [build now-ms release sending?]}]
  (when build
    (let [verdict (check/verdict build (:check release))
          open? (true? (:popover-open? release))]
      [:span {:class ["release-badge"]
              :data-role "footer-build-id-shell"}
       [:button {:type "button"
                 :class (cond-> ["hx-trigger" "release-trigger"]
                          (= :newer verdict) (conj "is-newer"))
                 :aria-haspopup "dialog"
                 :aria-expanded (if open? "true" "false")
                 :data-role "footer-build-id"
                 :data-verdict (name verdict)
                 :on {:click [[:actions/toggle-release-popover]]}}
        (staging-label build)
        (when (= :newer verdict)
          (icon-refresh))
        [:span {:data-role "footer-build-label"}
         (badge-text verdict build now-ms)]]
       (when open?
         (popover verdict build {:now-ms now-ms
                                 :copy-status (:copy-status release)
                                 :sending? sending?}))])))
