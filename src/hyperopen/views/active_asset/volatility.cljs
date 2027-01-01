(ns hyperopen.views.active-asset.volatility
  (:require [clojure.string :as str]
            [hyperopen.views.active-asset.funding-tooltip-runtime :as runtime]
            [hyperopen.views.chart.soft-area :as area]))

(defn- pct [x places]
  (if (number? x) (str (.toFixed x places) "%") "—"))

(defn- history-chart [history]
  (let [values (keep second history)]
    (when (seq values)
      (let [hi (apply max values)
            lo (apply min values)
            x #(+ 4 (* % 8.3))
            y #(- 61 (* 52 (/ (- % lo) (max 0.01 (- hi lo)))))
            paths (->> history
                       (map-indexed (fn [i [_ value]] (when value [(x i) (y value)])))
                       (partition-by some?)
                       (filter first)
                       (map #(area/paths % 61)))
            latest (last (keep-indexed #(when (second %2) %1) history))
            value (second (get history latest))]
        [:div {:class ["mt-4"]}
         [:div {:class ["flex" "items-center" "justify-between" "text-xs" "text-trading-text-secondary"]}
          [:span "Rolling 7D realized · annualized"] [:span "30 days"]]
         [:svg {:viewBox "0 0 304 74" :class ["w-full" "mt-1"] :role "img"
                :aria-label (str "Rolling seven-day volatility, latest " (pct value 1))}
          (for [v [10 35 61]]
            [:path {:d (str "M4 " v " H247") :stroke "currentColor" :class ["opacity-10"]}])
          [:defs (area/gradient "market-volatility-fill" "text-ho-accent" 9 61 0.24)]
          (area/fill "market-volatility-fill" paths)
          [:path {:d (str/join " " (map :line paths)) :fill "none" :stroke "currentColor" :stroke-width 1.8
                  :stroke-linejoin "round" :class ["text-ho-accent"]}]
          [:circle {:cx (x latest) :cy (y value) :r 3 :fill "currentColor" :class ["text-ho-accent"]}]
          [:text {:x 302 :y (+ 4 (y value)) :text-anchor "end" :fill "currentColor"
                  :class ["num" "text-xs" "text-ho-accent"]} (pct value 1)]]]))))

(defn- panel [coin {:keys [annual horizons origin history reason realized-7d realized-30d] :as model} dismiss]
  [:div {:role "dialog" :aria-label (str coin " volatility")
         :data-role "market-volatility-panel"
         :class ["bg-base-200" "rounded-t-2xl" "lg:rounded-xl" "border" "border-base-300"
                 "text-trading-text" "shadow-xl" "p-4" "text-left" "text-xs" "whitespace-normal"
                 "font-normal" "overflow-y-auto" "max-h-[78dvh]" "scrollbar-hide"]}
   [:div {:class ["flex" "items-center" "gap-2" "mb-3"]}
    [:h3 {:class ["text-base" "font-semibold" "min-w-0" "break-words"]} (str coin " volatility")]
    [:span {:class ["ml-auto" "shrink-0" "text-trading-text-secondary"]}
     (when origin (str "From " (subs (.toISOString (js/Date. origin)) 11 16) " UTC"))]
    [:button {:type "button" :class ["text-lg" "px-1" "hover:text-ho-accent"]
              :on {:click dismiss} :aria-label "Close volatility"} "×"]]
   [:p {:class ["mb-2" "text-trading-text-secondary"]} "Estimated move in either direction (1σ)"]
   [:div {:class ["grid" "grid-cols-3" "gap-2"]}
    (for [h [1 4 24]]
      [:div {:class ["bg-base-300/60" "rounded-lg" "text-center" "py-2"]}
       [:div {:class ["text-trading-text-secondary"]} (str h "h")]
       [:div {:class ["num" "font-semibold" "text-base" "text-ho-accent"]}
        (if-let [v (get horizons h)] (str "±" (pct (* 100 (js/Math.sqrt v)) 2)) "—")]])]
   [:p {:class ["mt-2" "mb-3" "leading-5" "text-trading-text-secondary"]}
    "Larger moves are possible. The forecast uses completed hourly prices."]
   (for [[label value] [["EWMA · 72h half-life" annual] ["Realized 7D" realized-7d] ["Realized 30D" realized-30d]]]
     [:div {:class ["flex" "justify-between" "border-t" "border-base-300" "py-1.5"]}
      [:span label] [:span {:class ["num" "font-semibold"]} (pct value 1)]])
   (when (or reason (nil? model))
     [:p {:class ["my-2" "text-trading-text-secondary"]} (or reason "Loading hourly prices…")])
   (history-chart history)
   [:p {:class ["text-trading-text-secondary" "leading-5" "mt-2"]}
    "EWMA gives recent moves more weight. A move’s influence halves every 72 hours. Realized volatility describes past moves."]])

(defn trigger [{:keys [coin volatility volatility-id volatility-label tooltip]} mobile?]
  (let [id volatility-id
        label (or volatility-label coin)
        pinned? (= id (:pinned-id tooltip))
        open? (or pinned? (= id (:visible-id tooltip)))
        {:keys [top right viewport-width]} (:anchor tooltip)
        show [[:actions/set-funding-tooltip-visible id true [:event.currentTarget/bounds]]]
        hide [[:actions/set-funding-tooltip-visible id false]]
        dismiss [[:actions/set-funding-tooltip-pinned id false] [:actions/set-funding-tooltip-visible id false]]
        pin [[:actions/set-funding-tooltip-pinned id true [:event.currentTarget/bounds]]]
        left (max 12 (min (- (or viewport-width 1024) 372) (- (or right 372) 300)))]
    [:div (cond-> {:class ["relative" "inline-flex"]}
            (not mobile?) (assoc :on {:mouseenter show :mouseleave hide}))
     (when (and open? (or pinned? mobile?))
       [:button {:type "button" :class ["fixed" "inset-0" "z-[135]" (when mobile? "bg-black/55")]
                 :aria-label "Dismiss volatility" :tabindex -1 :on {:click dismiss}}])
     [:button {:type "button" :data-role "market-volatility-trigger"
               :aria-label (str label " volatility, EWMA " (pct (:annual volatility) 1))
               :aria-expanded (boolean open?) :aria-haspopup "dialog"
               :class ["relative" "z-[141]" "num" "cursor-pointer" "whitespace-nowrap" "hover:text-ho-accent"
                       "underline" "decoration-dashed" "decoration-base-content/30" "underline-offset-4"]
               :on (cond-> {:click (if pinned? dismiss (into pin show))}
                     (not mobile?) (assoc :focus show :blur hide))}
      (pct (:annual volatility) 1) [:span {:class ["market-stats-method" "text-trading-text-secondary" "text-xs"]} " EWMA"]]
     (when open?
       [:div {:class (if mobile? ["fixed" "z-[250]" "inset-x-0" "bottom-[calc(3rem+env(safe-area-inset-bottom))]"]
                          ["fixed" "z-[142]" "w-[360px]" "pt-2"])
              :style (when-not mobile? {:left (str left "px") :top (str (+ 14 (or top 78)) "px")})
              :replicant/on-render (runtime/close-on-resize id mobile?)
              :replicant/mounting {:style {:opacity 0}}}
        (panel label volatility dismiss)])]))
