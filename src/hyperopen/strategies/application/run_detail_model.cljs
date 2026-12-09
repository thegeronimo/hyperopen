(ns hyperopen.strategies.application.run-detail-model
  "Pure view model for a single run's page: result decomposition, one row per
  order, and the provenance of both snapshots."
  (:require [clojure.string :as str]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.application.view-model :as vm]
            [hyperopen.strategies.contracts :as contracts]))

(def ^:private bps 10000)

(def ^:private session-labels
  {:before-handover "before hand-over"
   :after-handover "after hand-over"})

(defn- words
  [k]
  (if k (str/replace (name k) "-" " ") "-"))

(defn- ticker
  [coin]
  (let [coin* (str coin)
        colon (str/index-of coin* ":")]
    (if (some? colon) (subs coin* (inc colon)) coin*)))

(defn- sum-by
  [f rows]
  (reduce + 0 (keep f rows)))

(defn- risk-usd
  [result allocated-usd]
  (when (and (number? (:risk-intervention-bps result)) (number? allocated-usd))
    (/ (* (:risk-intervention-bps result) allocated-usd) bps)))

(defn decomposition-rows
  "Result lines of a run: paper basket P&L, actual P&L, missed notional,
  fees, funding (not yet read), risk interventions in USD and the net."
  [run allocated-usd]
  (let [result (:result run)
        live? (= :live (:provenance run))
        paper-pnl (if live? (get-in result [:paper :pnl-usd]) (:pnl-usd result))]
    [{:key :paper-pnl :label "Paper basket P&L" :usd paper-pnl}
     {:key :actual-pnl :label "Actual P&L" :usd (when live? (:pnl-usd result))}
     {:key :missed-notional :label "Missed notional" :usd (get-in result [:paper :missed-notional-usd])}
     {:key :fees :label "Fees" :usd (:fees-usd result)}
     {:key :funding :label "Funding (not yet read)" :usd 0}
     {:key :risk :label "Risk interventions" :usd (risk-usd result allocated-usd)}
     {:key :net :label "Net" :usd (:result-usd result)}]))

(defn- fills-for
  [venue-fills cloid]
  (filter #(= cloid (:cloid %)) venue-fills))

(defn- live-order-row
  [venue-fills order]
  (let [fills (fills-for venue-fills (:cloid order))
        filled (or (:filled-size order) 0)
        last-fill (last (sort-by :time-ms fills))
        session (some :oracle-session fills)]
    {:cloid (:cloid order)
     :coin (:coin order)
     :ticker (ticker (:coin order))
     :kind (words (:kind order))
     :side (:side order)
     :size (:size order)
     :limit-px (:limit-px order)
     :filled filled
     :avg-px (:avg-px order)
     :cost-bps (vm/cost-bps-vs-mid (:side order) (:avg-px order) (:mid-at-send order))
     :fee (when (seq fills) (sum-by :fee fills))
     :fill-clock (when (:time-ms last-fill) (vm/format-local-clock (:time-ms last-fill)))
     :oracle-session (get session-labels session "-")
     :unfilled (max 0 (- (or (:size order) 0) filled))
     :status (words (:status order))
     :error (:error order)
     :sent-at-ms (:sent-at-ms order)}))

(defn- paper-order-row
  [index {:keys [coin side size px kind at-ms]}]
  {:cloid (str "paper-" index)
   :coin coin
   :ticker (ticker coin)
   :kind (words kind)
   :side side
   :size size
   :limit-px nil
   :filled size
   :avg-px px
   :cost-bps nil
   :fee nil
   :fill-clock (when at-ms (vm/format-local-clock at-ms))
   :oracle-session "-"
   :unfilled 0
   :status "paper"
   :error nil
   :sent-at-ms at-ms})

(defn- order-rows
  [run]
  (if (seq (:orders run))
    (->> (vals (:orders run))
         (sort-by (juxt #(or (:sent-at-ms %) 0) :cloid))
         (mapv #(live-order-row (get-in run [:result :venue-fills]) %)))
    (->> (concat (get-in run [:fills :entry]) (get-in run [:fills :exit]))
         (sort-by #(or (:at-ms %) 0))
         (map-indexed paper-order-row)
         vec)))

(def ^:private snapshot-steps [:reference :signal])

(defn- snapshot-rows
  [document run]
  (into []
        (keep (fn [step-id]
                (when-let [entry (first (filter #(= step-id (:step-id %)) (:step-log run)))]
                  {:step-id step-id
                   :label (vm/step-label {:id step-id :kind :snapshot})
                   :provenance (words (:outcome entry))
                   :zone-clock (when (:schedule document) (vm/format-zone-clock (:schedule document) (:at-ms entry)))
                   :local-clock (vm/format-local-clock (:at-ms entry))})))
        snapshot-steps))

(defn run-detail-model
  "The page of `run-id`, or nil when no such run is held."
  [state run-id]
  (when-let [run (get-in state (conj contracts/runs-path run-id))]
    (let [sleeve (sleeves/sleeve state (:sleeve-id run))
          document (or (when sleeve (sleeves/document-for-sleeve state sleeve))
                       (sleeves/latest-document state (:strategy-id run)))]
      {:run-id (:id run)
       :strategy-id (:strategy-id run)
       :sleeve-id (:sleeve-id run)
       :strategy-name (or (:name document) (some-> (:strategy-id run) name))
       :cycle-id (:cycle-id run)
       :provenance (:provenance run)
       :provenance-label (words (:provenance run))
       :state (:state run)
       :result (vm/result-model run)
       :decomposition (decomposition-rows run (:allocated-usd sleeve))
       :orders (order-rows run)
       :snapshots (snapshot-rows document run)
       :back-href (when (:strategy-id run) (actions/strategy-path (:strategy-id run)))})))
