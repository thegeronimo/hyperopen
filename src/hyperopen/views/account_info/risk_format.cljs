(ns hyperopen.views.account-info.risk-format
  (:require [clojure.string :as str]
            [hyperopen.utils.formatting :as fmt]
            [hyperopen.views.account-info.shared :as shared]))

(defn duration [ms]
  (if (number? ms)
    (let [minutes (quot (abs ms) 60000)
          hours (quot minutes 60)]
      (cond
        (>= hours 24) (str (quot hours 24) "d " (mod hours 24) "h")
        (pos? hours) (str hours "h " (mod minutes 60) "m")
        (pos? minutes) (str minutes "m")
        :else (str (quot (abs ms) 1000) "s")))
    "—"))

(defn utc [t]
  (if t (str (str/replace (subs (.toISOString (js/Date. t)) 0 19) "T" " ") " UTC") "—"))

(defn clock [t]
  (if t (str (subs (utc t) 11 16) " UTC") "—"))

(defn money
  ([value] (money value true))
  ([value signed?]
   (if (number? value)
     (str (cond (neg? value) "−" (and signed? (pos? value)) "+" :else "")
          "$" (shared/format-currency (abs value)))
     "—")))

(defn price [quote value]
  (cond (nil? value) "—"
        (or (nil? quote) (= "USDC" quote)) (shared/format-trade-price value)
        :else (str (fmt/format-trade-price-plain value value) " " quote)))

(defn formatter [quote]
  (if (or (nil? quote) (= quote "USDC"))
    money
    (fn [value & [signed?]]
      (if (number? value)
        (str (cond (neg? value) "−" (and (not= false signed?) (pos? value)) "+" :else "")
             (if (< (abs value) 1)
               (fmt/format-trade-price-plain (abs value) (abs value))
               (shared/format-currency (abs value))) " " quote)
        "—"))))

(defn tone [value]
  (cond (and value (pos? value)) "text-success"
        (and value (neg? value)) "text-error"
        :else "text-trading-text"))

(defn placeholder [width]
  [:span {:class ["ui-loading-shimmer" "relative" "inline-block" "h-[0.75em]" "rounded" width]}
   [:span {:class ["sr-only"]} "Loading"]])

(defn quality [{:keys [unsupported? coverage stale? loading? failed? pricing? offline? steps key idle? cached? now watching? observed observed-ms]}]
  (cond unsupported? "History unavailable"
        idle? "Expand for risk details"
        cached? (str (when observed "Partial · ") "As of " (clock now))
        (and offline? (or loading? pricing?)) "Waiting for connection…"
        loading? "Checking fills…"
        failed? "Couldn’t load fills"
        (not key) "Position history incomplete"
        stale? (str (when observed "Partial · ") "Mark unavailable")
        watching? (str (when observed "Partial · ") "Reminder active")
        observed (str "Partial · " (duration observed-ms) " observed")
        (= :partial coverage) "Partial history"
        (= :estimated coverage) (str "Approx. · " (str/join "/" (map name steps)) " candles")
        (= :boundary coverage) "Boundary bars excluded"
        (= :sampled coverage) "Sampled every 5s"
        :else "Checking prices…"))

(defn percent [v] (if v (str (.toFixed v 1) "%") "—"))

(defn standard-preview [{:keys [age opened-at mae mfe] :as data}]
  (when (and opened-at (some? age) (not (:unsupported? data)))
    [:div {:class ["relative" "group/risk" "inline-flex" "shrink-0"]}
     [:button {:type "button" :class ["inline-flex" "gap-1" "items-center" "text-xs" "tabular-nums"
                                      "text-trading-text-secondary" "hover:text-ho-accent"]
               :aria-label (str "P&L details, age " (duration age))
               :data-role "position-pnl-details"}
      (when age (duration age))
      [:svg {:viewBox "0 0 16 16" :class ["h-3.5" "w-3.5"] :fill "none" :stroke "currentColor"
             :aria-hidden true}
       [:circle {:cx 8 :cy 8 :r 6.5}]
       [:path {:d "M8 4v4l3 1.5" :stroke-linecap "round"}]]]
     [:div {:role "tooltip"
            :class ["fixed" "bottom-20" "left-4" "lg:absolute" "lg:bottom-auto"
                    "lg:left-0" "lg:top-full" "z-[120]" "hidden" "group-hover/risk:block"
                    "group-focus-within/risk:block" "rounded-lg" "bg-base-200" "border" "border-base-300"
                    "shadow-lg" "w-56" "p-3" "text-left" "text-xs" "space-y-1" "font-normal" "text-trading-text"]}
      [:div {:class ["font-semibold"]} (str "Open " (duration age))]
      [:div (utc opened-at)]
      (for [[label v] [["Best · MFE" (or mfe (get-in data [:observed :mfe]))]
                        ["Worst · MAE" (or mae (get-in data [:observed :mae]))]]]
        [:div {:class ["flex" "justify-between" "gap-2"]}
         [:span label] [:span {:class ["num" (tone v)]} ((formatter (:quote data)) v)]])
      [:div {:class ["text-trading-text-secondary"]} (quality data)]]]))
