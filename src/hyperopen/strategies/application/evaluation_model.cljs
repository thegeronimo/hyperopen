(ns hyperopen.strategies.application.evaluation-model
  "View models for the Portfolio Strategies tab (HO-SPEC-015 section 12):
  the sleeve report, Compare and Review rule, all read from the runs and
  sleeves already in the app store and figured by
  `hyperopen.strategies.domain.evaluation`.

  Runs are grouped by `[sleeve-id provenance]`, so a sleeve's paper, live
  and replay histories are three groups on the same axes and a replay never
  feeds the curve or the review rule of the runs it imitates. Pure: the
  caller passes the instant and nothing here dispatches."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.evaluation :as evaluation]))

(def views [:report :compare :review])
(def default-view :report)
(def portfolio-view-path (conj contracts/ui-path :portfolio-view))
(def report-group-path (conj contracts/ui-path :report-group))

(def default-review-min-runs 8)

(def provenance-labels {:paper "Paper" :live "Live" :replay "Replay"})

(defn default-review-rule
  "Eight runs, and a shortfall of two standard errors of the expectation's
  volatility over those runs."
  [document]
  (let [vol (or (get-in document [:expectation :volatility-bps-per-run]) 0)]
    {:min-runs default-review-min-runs
     :max-shortfall-bps (js/Math.round (* evaluation/default-band-z vol (js/Math.sqrt default-review-min-runs)))}))

(defn review-rule
  "The sleeve's pause rule, with the document default for any unset field."
  [document sleeve]
  (merge (default-review-rule document) (:review-rule sleeve)))

(defn- finite? [x] (and (number? x) (js/isFinite x)))

(defn format-bps
  [x]
  (if (finite? x)
    (str (when (pos? x) "+") (.toFixed x 1))
    "--"))

(defn format-fraction
  [x]
  (if (finite? x) (str (.toFixed (* 100 x) 0) "%") "--"))

(defn format-z
  [x]
  (if (finite? x) (.toFixed x 2) "--"))

(defn- group-key [run] [(:sleeve-id run) (:provenance run)])

(defn run-groups
  "Every `[sleeve-id provenance]` present in `runs`, each with its sleeve,
  document, label and runs. Groups without a stored sleeve are dropped."
  [state]
  (let [runs (vals (or (get-in state contracts/runs-path) {}))
        by-group (group-by group-key runs)]
    (->> by-group
         (keep (fn [[[sleeve-id provenance :as key] group-runs]]
                 (when-let [sleeve (sleeves/sleeve state sleeve-id)]
                   (let [document (sleeves/document-for-sleeve state sleeve)]
                     {:key key
                      :sleeve-id sleeve-id
                      :provenance provenance
                      :sleeve sleeve
                      :document document
                      :strategy-id (:strategy-id sleeve)
                      :label (str (or (:name document) (name (:strategy-id sleeve)))
                                  " · " (get provenance-labels provenance (name provenance))
                                  " · " sleeve-id)
                      :runs (vec group-runs)}))))
         (sort-by (fn [{:keys [label provenance]}] [(str label) (str provenance)]))
         vec)))

(defn selected-group
  "The group named by the ui selection, else the first group."
  [state groups]
  (let [selected (get-in state report-group-path)]
    (or (first (filter #(= selected (:key %)) groups))
        (first groups))))

(defn- curve-points
  "Equity curve from the per-run rows: `[{:n :cumulative-bps :expected-bps}]`
  starting at the origin."
  [rows expectation]
  (let [per-run (or (:return-bps-per-run expectation) 0)]
    (into [{:n 0 :cumulative-bps 0 :expected-bps 0}]
          (map-indexed (fn [i row]
                         {:n (inc i)
                          :cumulative-bps (:cumulative-net-bps row)
                          :expected-bps (* (inc i) per-run)}))
          rows)))

(defn- report-row
  [row]
  {:id (:id row)
   :cycle-id (str (:cycle-id row))
   :gross (format-bps (:gross-return-bps row))
   :cost (format-bps (:cost-bps row))
   :funding (format-bps (:funding-bps row))
   :net (format-bps (:net-return-bps row))
   :realised-cost (format-bps (:realised-cost-bps row))
   :intervention (format-bps (:risk-intervention-bps row))
   :cumulative (format-bps (:cumulative-net-bps row))})

(defn report-model
  "One group's history: `{:group :rows :curve :summary :idealised-fills?}`.
  `:idealised-fills?` is true for a replay group, whose fills are candle
  opens."
  [group]
  (when group
    (let [expectation (get-in group [:document :expectation])
          rows (evaluation/per-run-rows (:runs group))
          summary (evaluation/sleeve-summary (:runs group) expectation)]
      {:group (dissoc group :runs :sleeve :document)
       :rows (mapv report-row rows)
       :curve (curve-points rows expectation)
       :summary {:runs (:runs summary)
                 :mean-net (format-bps (:mean-net-bps summary))
                 :hit-rate (format-fraction (:hit-rate summary))
                 :cumulative (format-bps (:cumulative-net-bps summary))
                 :expected-cumulative (format-bps (:expected-cumulative-bps summary))
                 :realised-cost (format-bps (:mean-realised-cost-bps summary))
                 :assumed-cost (format-bps (:assumed-cost-bps summary))
                 :intervention-share (format-fraction (:share-from-risk-interventions summary))}
       :idealised-fills? (= :replay (:provenance group))})))

(defn- paper-runs-for
  "Paper runs of the same strategy version as `group`, across its sleeves."
  [groups group]
  (into []
        (comp (filter #(and (= :paper (:provenance %))
                            (= (:strategy-id %) (:strategy-id group))
                            (= (get-in % [:sleeve :strategy-version])
                               (get-in group [:sleeve :strategy-version]))))
              (mapcat :runs))
        groups))

(defn- matched-on-cycle
  "`[paper live]` restricted to cycles both sides completed."
  [paper live]
  (let [cycles (fn [runs] (set (map :cycle-id (evaluation/counted-runs runs))))
        shared (set/intersection (cycles paper) (cycles live))
        keep (fn [runs] (filterv #(contains? shared (:cycle-id %)) runs))]
    [(keep paper) (keep live)]))

(defn- compare-row
  [groups group]
  (let [expectation (get-in group [:document :expectation])
        summary (evaluation/sleeve-summary (:runs group) expectation)
        gap (when (= :live (:provenance group))
              (let [[paper live] (matched-on-cycle (paper-runs-for groups group) (:runs group))]
                (evaluation/paper-live-gap paper live)))]
    {:key (:key group)
     :label (:label group)
     :provenance (get provenance-labels (:provenance group))
     :runs (:runs summary)
     :mean-net (format-bps (:mean-net-bps summary))
     :volatility (format-bps (:volatility-bps summary))
     :worst (format-bps (:worst-run-bps summary))
     :realised-cost (format-bps (:mean-realised-cost-bps summary))
     :paper-live-gap (if gap
                       (str (format-bps (:mean-net-gap-bps gap))
                            (when (pos? (:paper-runs gap)) (str " over " (:paper-runs gap) " matched")))
                       "--")
     :z-score (format-z (:z-score summary))
     :inside-band (case (:inside-band? summary)
                    true "Inside"
                    false "Outside"
                    "--")}))

(defn compare-model
  "Every group on the same axes."
  [groups]
  (mapv #(compare-row groups %) groups))

(defn- review-row
  [{:keys [sleeve document] :as group}]
  (let [rule (review-rule document sleeve)
        status (evaluation/review-rule-status (:runs group) (:expectation document) rule)
        remaining-runs (max 0 (- (:min-runs rule) (:runs status)))]
    {:key (:key group)
     :sleeve-id (:sleeve-id group)
     :label (:label group)
     :provenance (get provenance-labels (:provenance group))
     :rule rule
     :runs (:runs status)
     :shortfall (format-bps (:shortfall-bps status))
     :headroom (format-bps (- (:max-shortfall-bps rule) (:shortfall-bps status)))
     :remaining-runs remaining-runs
     :triggered? (:triggered? status)}))

(defn review-model
  "Per strategy, each non-replay group against its sleeve's pause rule."
  [groups]
  (->> groups
       (remove #(= :replay (:provenance %)))
       (group-by :strategy-id)
       (map (fn [[strategy-id strategy-groups]]
              {:strategy-id strategy-id
               :name (or (:name (:document (first strategy-groups))) (name strategy-id))
               :rows (mapv review-row strategy-groups)}))
       (sort-by :name)
       vec))

(defn tab-model
  "The whole tab: `{:view :groups :report :compare :review :loaded? :load-error}`."
  [state]
  (let [groups (run-groups state)
        view (let [v (get-in state portfolio-view-path)] (if (some #{v} views) v default-view))]
    {:view view
     :loaded? (true? (get-in state (conj contracts/ui-path :persisted?)))
     :load-error (get-in state (conj contracts/ui-path :load-error))
     :groups (mapv #(select-keys % [:key :label]) groups)
     :selected-key (:key (selected-group state groups))
     :report (report-model (selected-group state groups))
     :compare (compare-model groups)
     :review (review-model groups)}))

(def ^:private csv-columns
  [[:cycle-id "cycle"] [:gross "gross_bps"] [:cost "cost_bps"] [:funding "funding_bps"]
   [:net "net_bps"] [:realised-cost "realised_cost_bps"] [:intervention "risk_intervention_bps"]
   [:cumulative "cumulative_net_bps"]])

(defn- csv-cell [v]
  (let [s (str v)]
    (if (re-find #"[\",\n]" s)
      (str "\"" (str/replace s "\"" "\"\"") "\"")
      s)))

(defn report-csv
  "The sleeve report rows as CSV text, one row per counted run."
  [{:keys [rows]}]
  (str/join "\n"
            (into [(str/join "," (map second csv-columns))]
                  (map (fn [row] (str/join "," (map #(csv-cell (get row (first %))) csv-columns))))
                  rows)))

(defn report-filename
  [{:keys [group]}]
  (str "strategy-report-" (:sleeve-id group) "-" (name (:provenance group)) ".csv"))
