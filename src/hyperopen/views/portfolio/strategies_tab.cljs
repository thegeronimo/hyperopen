(ns hyperopen.views.portfolio.strategies-tab
  "The Portfolio Strategies tab (HO-SPEC-015 section 12): Sleeve report,
  Compare and Review rule over the runs this browser holds. Renders
  `evaluation-model/tab-model` only and dispatches only the evaluation
  actions; nothing here names a strategy."
  (:require [clojure.string :as str]
            [hyperopen.strategies.application.evaluation-model :as model]
            [hyperopen.strategies.evaluation-actions :as evaluation-actions]))

(def ^:private accent-stroke "rgb(var(--ho-accent))")
(def ^:private muted-stroke "rgb(var(--ho-text-muted))")

(def ^:private view-labels
  {:report "Sleeve report" :compare "Compare" :review "Review rule"})

(def ^:private cell-classes ["px-2" "py-1.5" "text-xs" "whitespace-nowrap"])
(def ^:private head-classes ["px-2" "py-1.5" "text-left" "text-xs" "font-normal" "text-ho-text-secondary" "whitespace-nowrap"])
(def ^:private input-classes
  ["h-8" "w-24" "rounded-md" "border" "border-ho-surface" "bg-ho-bg-deep" "px-2" "text-xs" "text-ho-text" "num"
   "focus:outline-none" "focus:ring-2" "focus:ring-ho-accent"])

(defn- view-button
  [current view]
  (let [active? (= current view)]
    [:button {:type "button"
              :class (into ["h-8" "rounded-lg" "border" "px-3" "text-xs" "transition-colors"]
                           (if active?
                             ["border-ho-accent" "bg-ho-accent" "text-ho-bg-deep"]
                             ["border-ho-surface" "bg-ho-bg" "text-ho-text-secondary" "hover:text-ho-text"]))
              :aria-pressed (if active? "true" "false")
              :data-role (str "portfolio-strategies-view-" (name view))
              :replicant/key (name view)
              :on {:click [[:actions/strategies-set-portfolio-view view]]}}
     (get view-labels view)]))

(defn- table
  [data-role columns rows row-key]
  [:div {:class ["overflow-x-auto" "rounded-lg" "border" "border-ho-surface"]}
   [:table {:class ["w-full" "border-collapse"] :data-role data-role}
    [:thead
     (into [:tr {:class ["border-b" "border-ho-surface" "bg-ho-bg-deep"]}]
           (map (fn [[_ label]] [:th {:class head-classes} label]) columns))]
    (into [:tbody]
          (map (fn [row]
                 (into [:tr {:class ["border-b" "border-ho-surface" "last:border-b-0"]
                             :replicant/key (row-key row)}]
                       (map (fn [[k _]]
                              [:td {:class (into cell-classes (when (not= k (first (first columns))) ["num" "text-right"]))}
                               (str (get row k))])
                            columns)))
               rows))]])

(defn- stat
  [label value data-role]
  [:div {:class ["rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "px-3" "py-2"] :data-role data-role}
   [:div {:class ["text-xs" "text-ho-text-secondary"]} label]
   [:div {:class ["num" "text-base" "text-ho-text"]} value]])

(defn- svg-points
  [points value-key max-n lo hi]
  (let [span (max 1e-9 (- hi lo))
        n-span (max 1 max-n)]
    (->> points
         (map (fn [{:keys [n] :as p}]
                (str (* 100 (/ n n-span)) ","
                     (- 100 (* 100 (/ (- (get p value-key) lo) span))))))
         (str/join " "))))

(defn- curve-chart
  [curve]
  (let [values (mapcat (juxt :cumulative-bps :expected-bps) curve)
        lo (min 0 (apply min values))
        hi (max 0 (apply max values))
        max-n (:n (last curve))]
    [:div {:class ["flex" "flex-col" "gap-1"] :data-role "portfolio-strategies-curve"}
     [:div {:class ["flex" "gap-4" "text-xs" "text-ho-text-secondary"]}
      [:span {:class ["inline-flex" "items-center" "gap-1.5"]}
       [:span {:class ["inline-block" "h-0.5" "w-4" "rounded-full"] :style {:background-color accent-stroke}}]
       "Cumulative net"]
      [:span {:class ["inline-flex" "items-center" "gap-1.5"]}
       [:span {:class ["inline-block" "h-0.5" "w-4" "rounded-full"] :style {:background-color muted-stroke}}]
       "Expectation"]]
     [:div {:class ["relative" "h-40" "w-full"]}
      [:svg {:viewBox "0 0 100 100"
             :preserveAspectRatio "none"
             :class ["absolute" "inset-0" "h-full" "w-full" "overflow-visible"]
             :role "img"
             :aria-label "Cumulative net return against the strategy's expectation"}
       [:line {:x1 "0" :x2 "100"
               :y1 (- 100 (* 100 (/ (- 0 lo) (max 1e-9 (- hi lo)))))
               :y2 (- 100 (* 100 (/ (- 0 lo) (max 1e-9 (- hi lo)))))
               :stroke muted-stroke :stroke-opacity "0.25" :stroke-width "1" :vector-effect "non-scaling-stroke"}]
       [:polyline {:points (svg-points curve :expected-bps max-n lo hi)
                   :fill "none" :stroke muted-stroke :stroke-width "1.5" :stroke-linejoin "round"
                   :vector-effect "non-scaling-stroke"}]
       [:polyline {:points (svg-points curve :cumulative-bps max-n lo hi)
                   :fill "none" :stroke accent-stroke :stroke-width "2" :stroke-linejoin "round"
                   :vector-effect "non-scaling-stroke"}]]]
     [:div {:class ["flex" "justify-between" "text-xs" "text-ho-text-secondary" "num"]}
      [:span (str (.toFixed lo 0) " bps")]
      [:span (str max-n " runs")]
      [:span (str (.toFixed hi 0) " bps")]]]))

(def ^:private report-columns
  [[:cycle-id "Cycle"] [:gross "Gross bps"] [:cost "Cost bps"] [:funding "Funding bps"] [:net "Net bps"]
   [:realised-cost "Realised cost bps"] [:intervention "Risk interventions bps"] [:cumulative "Cumulative bps"]])

(defn- group-select
  [groups selected-key]
  (into [:select {:class ["h-8" "max-w-full" "rounded-md" "border" "border-ho-surface" "bg-ho-bg-deep" "px-2" "text-xs" "text-ho-text"]
                  :data-role "portfolio-strategies-group-select"
                  :on {:change [[:actions/strategies-select-report-group [:event.target/value]]]}}]
        (map (fn [{:keys [key label]}]
               (let [value (evaluation-actions/group-key->value key)]
                 [:option {:value value :selected (= key selected-key) :replicant/key value} label])))
        groups))

(defn- report-view
  [{:keys [groups selected-key report]}]
  (if-not report
    [:p {:class ["text-sm" "text-ho-text-secondary"] :data-role "portfolio-strategies-empty"}
     "No completed runs yet. Runs appear here once a sleeve reconciles its first cycle, or after a replay."]
    (let [{:keys [rows curve summary idealised-fills?]} report]
      [:div {:class ["flex" "flex-col" "gap-3"] :data-role "portfolio-strategies-report"}
       [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
        (group-select groups selected-key)
        [:button {:type "button"
                  :class ["h-8" "rounded-lg" "border" "border-ho-border-accent" "bg-ho-accent-soft" "px-3" "text-xs" "text-ho-accent-bright"]
                  :data-role "portfolio-strategies-export-csv"
                  :disabled (empty? rows)
                  :on {:click [[:actions/strategies-export-report]]}}
         "Export CSV"]]
       (if idealised-fills?
         [:p {:class ["text-xs" "text-ho-text-secondary"] :data-role "portfolio-strategies-replay-note"}
          "Replay fills at candle opens, so these figures carry no spread, depth or slippage."]
         [:span {:class ["hidden"]}])
       [:div {:class ["grid" "grid-cols-2" "gap-2" "md:grid-cols-4"]}
        (stat "Runs" (str (:runs summary)) "portfolio-strategies-stat-runs")
        (stat "Mean net bps" (:mean-net summary) "portfolio-strategies-stat-mean")
        (stat "Hit rate" (:hit-rate summary) "portfolio-strategies-stat-hit-rate")
        (stat "Cumulative bps" (str (:cumulative summary) " vs " (:expected-cumulative summary) " expected") "portfolio-strategies-stat-cumulative")
        (stat "Realised cost bps" (str (:realised-cost summary) " vs " (:assumed-cost summary) " assumed") "portfolio-strategies-stat-cost")
        (stat "From risk interventions" (:intervention-share summary) "portfolio-strategies-stat-interventions")]
       (if (> (count curve) 1)
         (curve-chart curve)
         [:span {:class ["hidden"]}])
       (table "portfolio-strategies-report-table" report-columns rows :id)])))

(def ^:private compare-columns
  [[:label "Sleeve"] [:runs "Runs"] [:mean-net "Net bps / run"] [:volatility "Volatility bps"] [:worst "Worst run bps"]
   [:realised-cost "Realised cost bps"] [:paper-live-gap "Paper-live gap bps"] [:z-score "z"] [:inside-band "Band"]])

(defn- compare-view
  [{:keys [compare]}]
  (if (empty? compare)
    [:p {:class ["text-sm" "text-ho-text-secondary"] :data-role "portfolio-strategies-empty"}
     "No sleeves with runs to compare yet."]
    [:div {:class ["flex" "flex-col" "gap-2"] :data-role "portfolio-strategies-compare"}
     [:p {:class ["text-xs" "text-ho-text-secondary"]}
      "Every sleeve's paper, live and replay history on the same axes. The paper-live gap matches live runs with paper runs of the same cycle and strategy version."]
     (table "portfolio-strategies-compare-table" compare-columns compare (comp evaluation-actions/group-key->value :key))]))

(defn- rule-input
  [sleeve-id field value]
  [:input {:type "text" :inputmode "decimal" :class input-classes
           :value (str value)
           :data-role (str "portfolio-strategies-rule-" (name field))
           :on {:change [[:actions/strategies-set-review-rule sleeve-id field [:event.target/value]]]}}])

(defn- review-row
  [{:keys [key sleeve-id label provenance rule runs shortfall headroom remaining-runs triggered?]}]
  [:div {:class (into ["flex" "flex-wrap" "items-center" "gap-x-4" "gap-y-2" "rounded-lg" "border" "px-3" "py-2"]
                      (if triggered? ["border-ho-warn"] ["border-ho-surface"]))
         :replicant/key (evaluation-actions/group-key->value key)
         :data-role "portfolio-strategies-review-row"}
   [:div {:class ["flex" "flex-col"]}
    [:span {:class ["text-sm" "text-ho-text"]} label]
    [:span {:class ["text-xs" "text-ho-text-secondary"]} provenance]]
   [:label {:class ["flex" "items-center" "gap-2" "text-xs" "text-ho-text-secondary"]}
    "Pause after" (rule-input sleeve-id :min-runs (:min-runs rule)) "runs"]
   [:label {:class ["flex" "items-center" "gap-2" "text-xs" "text-ho-text-secondary"]}
    "when shortfall exceeds" (rule-input sleeve-id :max-shortfall-bps (:max-shortfall-bps rule)) "bps"]
   [:div {:class ["ml-auto" "flex" "flex-col" "items-end" "text-xs" "num"]}
    [:span {:class (if triggered? ["text-ho-warn"] ["text-ho-text"]) :data-role "portfolio-strategies-review-status"}
     (if triggered?
       "Review rule triggered"
       (str runs " of " (:min-runs rule) " runs · shortfall " shortfall " bps · headroom " headroom " bps"))]
    (if (and (not triggered?) (pos? remaining-runs))
      [:span {:class ["text-ho-text-secondary"]} (str remaining-runs " more run(s) before the rule can trigger")]
      [:span {:class ["hidden"]}])]])

(defn- review-view
  [{:keys [review]}]
  (if (empty? review)
    [:p {:class ["text-sm" "text-ho-text-secondary"] :data-role "portfolio-strategies-empty"}
     "No paper or live sleeves with runs yet."]
    (into [:div {:class ["flex" "flex-col" "gap-3"] :data-role "portfolio-strategies-review"}
           [:p {:class ["text-xs" "text-ho-text-secondary"]}
            "The pause rule: after this many counted runs, a shortfall against the strategy's expectation above this many basis points means stop opening new entries and review. It is shown here; pausing stays a manual step in the sleeve's settings."]]
          (map (fn [{:keys [strategy-id name rows]}]
                 (into [:section {:class ["flex" "flex-col" "gap-2"] :replicant/key (str strategy-id)}
                        [:h3 {:class ["text-sm" "text-ho-text"]} name]]
                       (map review-row rows)))
               review))))

(defn strategies-tab
  [{:keys [view loaded? load-error] :as tab}]
  [:div {:class ["flex" "h-full" "min-h-0" "flex-col" "gap-3" "overflow-y-auto" "p-3" "md:p-4"]
         :data-role "portfolio-strategies-tab"}
   (into [:div {:class ["flex" "flex-wrap" "gap-2"] :role "group" :aria-label "Evaluation view"}]
         (map #(view-button view %) model/views))
   (cond
     load-error [:p {:class ["text-sm" "text-ho-sell-hi"] :role "alert" :data-role "portfolio-strategies-load-error"} (str load-error)]
     (not loaded?) [:p {:class ["text-sm" "text-ho-text-secondary"] :data-role "portfolio-strategies-loading"} "Loading stored runs…"]
     :else (case view
             :compare (compare-view tab)
             :review (review-view tab)
             (report-view tab)))])
