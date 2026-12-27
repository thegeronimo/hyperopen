(ns hyperopen.strategies.evaluation-actions
  "Pure actions behind the Portfolio Strategies tab (HO-SPEC-015 section
  12): which evaluation view is open, which run group the sleeve report
  shows, a sleeve's review rule, and the CSV export. Every action returns
  effect vectors; the tab is the only caller."
  (:require [clojure.string :as str]
            [hyperopen.strategies.application.evaluation-model :as model]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.utils.parse :as parse]))

(def ^:private persisted-path (conj contracts/ui-path :persisted?))

(def group-value-separator "|")

(defn group-key->value
  "`[sleeve-id provenance]` as the option value of the report's select."
  [[sleeve-id provenance]]
  (str sleeve-id group-value-separator (name provenance)))

(defn value->group-key
  [value]
  (let [text (str value)
        idx (str/last-index-of text group-value-separator)]
    (when (and idx (pos? idx))
      [(subs text 0 idx) (keyword (subs text (inc idx)))])))

(defn ensure-loaded
  "Load stored sleeves, documents and runs once, for a screen reached
  without the Strategies route."
  [state]
  (if (true? (get-in state persisted-path))
    []
    [[:effects/strategies-io :load-persisted {}]]))

(defn set-portfolio-view
  [_state view]
  (let [view* (if (string? view) (keyword view) view)]
    (if (some #{view*} model/views)
      [[:effects/save model/portfolio-view-path view*]]
      [])))

(defn select-report-group
  [_state value]
  (if-let [key (value->group-key value)]
    [[:effects/save model/report-group-path key]]
    []))

(def review-rule-fields #{:min-runs :max-shortfall-bps})

(defn set-review-rule
  "Set one field of the sleeve's pause rule from typed text. Blank text
  returns the field to the document default; unparseable text is ignored."
  [state sleeve-id field text]
  (let [field* (if (string? field) (keyword field) field)
        sleeve (sleeves/sleeve state sleeve-id)
        text* (str/trim (str text))
        value (when (seq text*) (parse/parse-localized-decimal text*))]
    (if (and sleeve (contains? review-rule-fields field*)
             (or (empty? text*) (and (number? value) (js/isFinite value) (pos? value))))
      (let [sleeve* (if (seq text*)
                      (assoc-in sleeve [:review-rule field*] (if (= :min-runs field*) (js/Math.round value) value))
                      (update sleeve :review-rule dissoc field*))
            sleeves* (assoc (sleeves/sleeves state) sleeve-id sleeve*)]
        (cond-> [[:effects/save contracts/sleeves-path sleeves*]]
          (true? (get-in state persisted-path))
          (conj [:effects/strategies-io :persist-sleeves (settings/changes (sleeves/sleeves state) sleeves*)])))
      [])))

(defn export-report
  "Download the shown sleeve report as CSV. Nothing is read from the venue."
  [state]
  (let [groups (model/run-groups state)
        report (model/report-model (model/selected-group state groups))]
    (if (seq (:rows report))
      [[:effects/strategies-io :download-text {:filename (model/report-filename report)
                                               :text (model/report-csv report)
                                               :mime "text/csv;charset=utf-8"}]]
      [])))
