(ns hyperopen.views.header.inbox
  "The header mailbox: a trigger that lights up while a Strategies run has
  something for the user, and the popover listing those entries with the
  action each one still needs."
  (:require [hyperopen.views.header.dom :as dom]
            [hyperopen.views.header.icons :as icons]))

(defn- mailbox-icon
  [attrs]
  [:svg (merge {:viewBox "0 0 14 14" :fill "none" :aria-hidden "true"} attrs)
   [:path {:d "M1.5 4.5 L7 8.5 L12.5 4.5 M1.5 3.5 H12.5 V10.5 H1.5 Z"
           :stroke "currentColor" :stroke-width "1.2" :stroke-linejoin "round" :stroke-linecap "round"}]])

(defn render-trigger
  [{:keys [open? unread-count needs-action? lit?]}]
  [:button {:type "button"
            :class ["ts-trigger" "relative"]
            :on {:click [[:actions/strategies-set-inbox-open (not open?)]]}
            :aria-haspopup "dialog"
            :aria-expanded open?
            :title "Strategies mailbox"
            :aria-label (str "Strategies mailbox, " unread-count " unread")
            :data-role "header-inbox-button"
            :data-lit (str (boolean lit?))
            :data-needs-action (str (boolean needs-action?))}
   (mailbox-icon {:class (into ["h-3.5" "w-3.5"] (cond needs-action? ["text-ho-sell-hi"] lit? ["text-ho-warn"] :else []))})
   (if lit?
     [:span {:class (into ["absolute" "-right-1.5" "-top-1.5" "min-w-4" "rounded-full" "px-1" "text-center"
                           "text-xs" "leading-4" "text-ho-bg"]
                          (if needs-action? ["bg-ho-sell-hi"] ["bg-ho-warn"]))
             :data-role "header-inbox-count"}
      (str unread-count)]
     [:span {:class ["hidden"]}])])

(defn- entry-view
  [{:keys [id strategy-name sleeve-label when-label message read? needs-action? action-label action dismiss-action href]}]
  [:li {:class (into ["space-y-1" "rounded-lg" "border" "p-3"]
                     (cond needs-action? ["border-ho-border-sell" "bg-ho-sell-soft-deep"]
                           read? ["border-ho-surface" "opacity-70"]
                           :else ["border-ho-warn" "bg-ho-bg-deep"]))
        :replicant/key id
        :data-role "header-inbox-entry"
        :data-needs-action (str (boolean needs-action?))}
   [:div {:class ["flex" "items-baseline" "gap-2" "text-xs" "text-ho-text-secondary"]}
    [:span {:class ["text-ho-text"]} strategy-name]
    [:span sleeve-label]
    [:span {:class ["ml-auto" "num"]} when-label]]
   [:p {:class ["text-sm" "text-ho-text"]} message]
   [:div {:class ["flex" "flex-wrap" "gap-2"]}
    (if action
      [:button {:type "button"
                :class ["h-8" "rounded-lg" "border" "border-ho-border-sell" "bg-ho-sell-soft-deep" "px-3" "text-sm" "text-ho-sell-hi"]
                :on {:click action}
                :data-role "header-inbox-action"}
       action-label]
      [:span {:class ["hidden"]}])
    [:button {:type "button"
              :class ["h-8" "rounded-lg" "border" "border-ho-surface" "px-3" "text-sm" "text-ho-text"]
              :on {:click [[:actions/strategies-set-inbox-open false] [:actions/navigate href]]}
              :data-role "header-inbox-open-sleeve"}
     "Open sleeve"]
    (if (and dismiss-action (not read?))
      [:button {:type "button"
                :class ["h-8" "rounded-lg" "px-3" "text-sm" "text-ho-text-secondary"]
                :on {:click dismiss-action}
                :data-role "header-inbox-dismiss"}
       "Dismiss"]
      [:span {:class ["hidden"]}])]])

(defn- popover
  [{:keys [entries]}]
  [:section {:class ["ts-pop" "fixed" "right-4" "top-[56px]" "z-[285]" "w-[min(440px,calc(100vw-32px))]"]
             :role "dialog"
             :aria-label "Strategies mailbox"
             :tabindex "0"
             :data-role "header-inbox-panel"
             :replicant/on-render dom/focus-visible-node!}
   [:div {:class ["ts-pop-head"]}
    [:div {:class ["ts-pop-head-l"]}
     [:div {:class ["ts-pop-icon"]} (mailbox-icon {:class ["h-3.5" "w-3.5"]})]
     [:div [:div {:class ["ts-pop-title"]} "Strategies mailbox"]]]
    [:button {:type "button"
              :class ["ts-close"]
              :aria-label "Close the mailbox"
              :on {:click [[:actions/strategies-set-inbox-open false]]}
              :data-role "header-inbox-close"}
     (icons/close-icon {:class ["h-3" "w-3"]})]]
   (if (seq entries)
     (into [:ul {:class ["max-h-[70vh]" "space-y-2" "overflow-y-auto" "p-3"]}] (map entry-view) entries)
     [:p {:class ["p-4" "text-sm" "text-ho-text-secondary"] :data-role "header-inbox-empty"}
      "Nothing needs you. A run that acts while the browser is away, or cannot act, writes here."])])

(defn render-shell
  [{:keys [open?] :as inbox}]
  (when open?
    (list
     [:button {:type "button"
               :class ["ts-dim"]
               :aria-label "Dismiss the mailbox"
               :data-role "header-inbox-backdrop"
               :on {:click [[:actions/strategies-set-inbox-open false]]}}]
     (popover inbox))))
