(ns hyperopen.strategies.application.view-model
  "Pure view models for the Strategies screens (HO-SPEC-015 section 8): the
  home list, the current run (This weekend) and sleeve settings. Every
  function takes the app state and, where time matters, the instant; nothing
  here reads a clock.

  Settings render from the document's `:parameters`, so no screen code names
  a strategy's parameter. Parameter order is fixed here because a document's
  parameter map carries no order: coin lists first, then switches, then
  numbers with backtest-basis before suggested, each group by label."
  (:require [clojure.string :as str]
            [hyperopen.router :as router]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.inbox-model :as inbox-model]
            [hyperopen.strategies.application.replay :as replay]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.holdings :as holdings]
            [hyperopen.strategies.run-actions :as run-actions]
            [hyperopen.strategies.domain.schedule :as schedule]))

(def ^:private day-ms 86400000)
(def ^:private half-day-ms 43200000)

(def empty-table-reason
  "No snapshot yet; the first reference snapshot is Friday 16:00 ET")

(defn- pad2 [n] (if (< n 10) (str "0" n) (str n)))

(defn countdown-label
  "\"3d 04:05:06\", or \"04:05:06\" under a day; \"now\" once due."
  [ms]
  (if (or (nil? ms) (neg? ms))
    "now"
    (let [total-seconds (js/Math.floor (/ ms 1000))
          days (js/Math.floor (/ total-seconds 86400))
          hours (js/Math.floor (/ (mod total-seconds 86400) 3600))
          minutes (js/Math.floor (/ (mod total-seconds 3600) 60))
          seconds (mod total-seconds 60)
          clock (str (pad2 hours) ":" (pad2 minutes) ":" (pad2 seconds))]
      (if (pos? days) (str days "d " clock) clock))))

(defn format-zone-clock
  "Wall clock of `at-ms` in the schedule's zone: \"Sat 12:00 ET\" for New
  York, otherwise the label followed by the zone id."
  [schedule at-ms]
  (let [zone (:zone schedule)
        label (:label (schedule/zone-wall-clock zone at-ms))]
    (str label " " (if (= "America/New_York" zone) "ET" zone))))

(defn- local-zone []
  (.. (js/Intl.DateTimeFormat.) resolvedOptions -timeZone))

(defn format-local-clock
  "Wall clock of `at-ms` in `zone` (the browser's zone when nil)."
  ([at-ms] (format-local-clock at-ms nil))
  ([at-ms zone]
   (str (:label (schedule/zone-wall-clock (or zone (local-zone)) at-ms)) " local")))

(defn step-label
  "\"Signal snapshot\" for a snapshot step, else the capitalised step id."
  [{:keys [id kind]}]
  (let [base (str/capitalize (str/replace (name id) "-" " "))]
    (if (= :snapshot kind) (str base " snapshot") base)))

(defn- first-step-next-week
  "First step of the zone week after `now-ms`. The anchor is taken half a day
  into the next week so a daylight-saving change cannot move it into the
  wrong week."
  [schedule now-ms]
  (let [zone (:zone schedule)
        anchor (schedule/week-anchor-ms zone (+ (schedule/week-anchor-ms zone now-ms) (* 7 day-ms) half-day-ms))
        step (first (schedule/steps-in-order schedule))]
    (when step
      {:id (:id step) :kind (:kind step) :at-ms (schedule/step-instant-ms schedule anchor step)})))

(defn next-step
  "The schedule's next step after `now-ms`: `{:id :kind :label :at-ms
  :countdown-ms}`. After the last step of a week it is the first step of the
  following week."
  [document now-ms]
  (when-let [sched (:schedule document)]
    (when-let [step (or (:next (schedule/step-at sched now-ms))
                        (first-step-next-week sched now-ms))]
      (assoc step :label (step-label step) :countdown-ms (- (:at-ms step) now-ms)))))

(defn- last-run-summary
  [state sleeve-id]
  (when-let [run (sleeves/last-finished-run state sleeve-id)]
    {:run-id (:id run)
     :state (:state run)
     :cycle-start-ms (:cycle-start-ms run)
     :result-usd (:result-usd run)
     :href (actions/run-path (:strategy-id run) (:id run))}))

(defn- home-sleeve
  [state document now-ms sleeve]
  {:id (:id sleeve)
   :mode (:mode sleeve)
   :armed? (:armed? sleeve)
   :allocated-usd (:allocated-usd sleeve)
   :account-label (sleeves/open-account-label state sleeve)
   :last-run-summary (last-run-summary state (:id sleeve))
   :run-state (:state (sleeves/current-run state (:id sleeve)))
   :removable? (sleeves/removable? state sleeve)
   :needs-action? (inbox-model/run-needs-action? (sleeves/current-run state (:id sleeve)))
   :next-step (next-step (or (sleeves/document-for-sleeve state sleeve) document) now-ms)})

(defn- latest-documents
  [state]
  (->> (sleeves/documents state)
       (group-by :id)
       vals
       (map #(apply max-key :version %))
       (sort-by (juxt #(if (= :shipped (:origin %)) 0 1) :name))))

(defn home-model
  "Every strategy in the registry (latest version) with its sleeves."
  [state now-ms]
  {:strategies (mapv (fn [document]
                       {:id (:id document)
                        :name (:name document)
                        :version (:version document)
                        :origin (:origin document)
                        :description (:description document)
                        :sleeves (mapv #(home-sleeve state document now-ms %)
                                       (sleeves/sleeves-for-strategy state (:id document)))})
                     (latest-documents state))
   :load-error (get-in state (conj contracts/ui-path :load-error))})

(defn- ticker [coin]
  (let [coin* (str coin)
        colon (str/index-of coin* ":")]
    (if (some? colon) (subs coin* (inc colon)) coin*)))

(def ^:private row-keys
  [:coin :reference-mid :signal-mid :own-move-bps :relative-move-bps :prior-volume-usd
   :share-uncapped :share :target-usd :size
   :executable-size :eligible? :exclusion-reason :filled-size :entry-px :unrealised-usd :margin-usd])

(defn signal-summary
  "What the signal decided beyond the table, or nil before a signal:
  `{:eligible-count :universe-count :read-failed-count :cap
  :expected-cost-bps :cost-ceiling-bps :prior-volume? :cap-columns?}`.
  `:prior-volume?` and `:cap-columns?` say whether the document measures
  previous-weekend volume and caps shares, so a version 1 run shows neither
  column."
  [run]
  (when-let [signal (:signal run)]
    (let [rows (:signal-table run)]
      (merge (select-keys signal [:eligible-count :universe-count :read-failed-count :cap
                                  :expected-cost-bps :cost-ceiling-bps])
             {:prior-volume? (boolean (some #(contains? % :prior-volume-usd) rows))
              :cap-columns? (some? (:cap signal))}))))

(defn cost-bps-vs-mid
  "Execution cost against the mid at send, in bps: positive when the fill was
  worse than the mid (a buy above it, a sell below it), negative when better.
  Nil unless both prices are positive numbers."
  [side avg-px mid]
  (when (and (number? avg-px) (number? mid) (pos? avg-px) (pos? mid))
    (let [signed (* 10000 (/ (- avg-px mid) mid))]
      (if (= :sell side) (- signed) signed))))

(defn- signed-filled-size
  [{:keys [side filled-size]}]
  (let [size (or filled-size 0)]
    (if (= :sell side) (- size) size)))

(defn- weighted-average
  [orders k]
  (let [weighted (filter #(and (number? (get % k)) (pos? (or (:filled-size %) 0))) orders)
        total (reduce + 0 (map :filled-size weighted))]
    (when (pos? total)
      (/ (reduce + 0 (map #(* (:filled-size %) (get % k)) weighted)) total))))

(defn- worst-status
  [orders]
  (let [statuses (set (map :status orders))]
    (cond
      (empty? orders) nil
      (contains? statuses :rejected) :rejected
      (contains? statuses :unknown) :unknown
      (contains? statuses :not-sent) :not-sent
      (contains? statuses :resting) :resting
      :else :filled)))

(defn- entry-orders-by-coin
  [run]
  (->> (vals (:orders run))
       (filter #(= :entry (:kind %)))
       (group-by :coin)))

(defn- order-columns
  [orders]
  (let [avg-px (weighted-average orders :avg-px)
        mid (weighted-average orders :mid-at-send)
        side (:side (first orders))]
    {:order-filled (when (seq orders) (reduce + 0 (map signed-filled-size orders)))
     :order-avg-px avg-px
     :order-cost-bps (cost-bps-vs-mid side avg-px mid)
     :order-status (worst-status orders)}))

(defn- table-row
  [orders-by-coin row]
  (-> (into {} (map (fn [k] [k (get row k)])) row-keys)
      (assoc :ticker (ticker (:coin row))
             :eligible? (boolean (:eligible? row))
             :trade-href (router/trade-route-path (:coin row)))
      (merge (order-columns (get orders-by-coin (:coin row))))))

(def ^:private approval-states #{:entry-pending :entry-approved :entering})

(def ^:private answered-statuses #{:filled :resting :rejected})

(defn- approval-model
  [document run gate-status header]
  (when (and (= :live (:provenance run)) (contains? approval-states (:state run)))
    {:state (if (= :entry-pending (:state run)) :pending :approved)
     :refusal (when (not= :on gate-status) "Placing orders is switched off. This entry cannot be approved.")
     :orders-count (count (get-in run [:intents :entry]))
     :long-usd (:long-usd header)
     :short-usd (:short-usd header)
     :projected-margin-usd (:projected-margin-usd header)
     :window-end-clock (when (and (:schedule document) (:entry-window-end-ms run))
                         (format-zone-clock (:schedule document) (:entry-window-end-ms run)))
     :answered (count (filter #(contains? answered-statuses (:status %)) (vals (:orders run))))
     :total (count (get-in run [:intents :entry]))}))

(defn- residual-count
  "How many positions of the run its closing passes have left open."
  [run]
  (when (= :exit-submitted (:state run))
    (let [held (count (holdings/to-close run (:venue-positions run) nil))
          total (max held (count (:unpriced run)))]
      (when (pos? total) total))))

(defn- sum-by [f rows]
  (reduce + 0 (keep f rows)))

(defn- clocks
  [document step]
  (when step
    {:countdown-label (countdown-label (:countdown-ms step))
     :zone-clock (format-zone-clock (:schedule document) (:at-ms step))
     :local-clock (format-local-clock (:at-ms step))}))

(defn- shown-run
  "The sleeve's open run, else its latest finished non-replay run."
  [state sleeve-id]
  (or (sleeves/current-run state sleeve-id)
      (->> (vals (get-in state contracts/runs-path))
           (filter #(and (= sleeve-id (:sleeve-id %))
                         (contracts/terminal-run-state? (:state %))
                         (not= :replay (:provenance %))))
           (sort-by (juxt :cycle-start-ms :id))
           last)))

(defn- step-log-rows
  [document run]
  (mapv (fn [{:keys [step-id at-ms outcome note]}]
          {:step-label (step-label {:id (or step-id :step)})
           :outcome (when outcome (str/replace (name outcome) "-" " "))
           :note note
           :zone-clock (format-zone-clock (:schedule document) at-ms)
           :local-clock (format-local-clock at-ms)})
        (:step-log run)))

(defn- replay-label
  [{:keys [status message count]}]
  (case status
    :running "Replaying…"
    :committing "Saving replay runs…"
    :done (str (or count 0) " replay runs")
    :error (str "Replay failed: " message)
    nil))

(defn- replay-rows
  [state sleeve-id]
  (->> (vals (get-in state contracts/runs-path))
       (filter #(and (= sleeve-id (:sleeve-id %))
                     (= :reconciled (:state %))
                     (= :replay (:provenance %))))
       (sort-by (juxt :cycle-start-ms :id))
       reverse
       (mapv (fn [run]
               {:id (:id run)
                :cycle-id (or (:cycle-id run) (:id run))
                :eligible-count (:eligible-count (:signal run))
                :net-bps (:net-return-bps (:result run))
                :result-usd (or (:result-usd run) (:result-usd (:result run)))}))))

(defn- replay-sizing-note
  [state sleeve-id rows]
  (when (and (seq rows) (not (pos? (or (:allocated-usd (sleeves/sleeve state sleeve-id)) 0))))
    (str "Sized at $" replay/reference-allocated-usd " because the sleeve has no allocation yet.")))

(defn- replay-model
  [state sleeve-id]
  (let [m (get-in state (conj run-actions/replay-path sleeve-id))
        rows (replay-rows state sleeve-id)]
    {:status (:status m)
     :message (:message m)
     :count (:count m)
     :label (replay-label m)
     :sizing-note (replay-sizing-note state sleeve-id rows)
     :busy? (contains? #{:running :committing} (:status m))
     :rows rows}))

(defn result-model
  "The reconciled result of `run` as bps and USD, or nil."
  [run]
  (when (and (= :reconciled (:state run)) (:result run))
    (let [result (:result run)]
      {:net-bps (:net-return-bps result)
       :gross-bps (:gross-return-bps result)
       :cost-bps (:cost-bps result)
       :result-usd (:result-usd result)})))

(declare current-run-model*)

(defn current-run-model
  "The This weekend screen for `sleeve-id`: header, signal table, step log,
  result and replay. Until snapshots exist the table is empty with
  `:empty-reason`. `debug?` (default `goog.DEBUG`) enables the development
  clock panel."
  ([state sleeve-id now-ms] (current-run-model state sleeve-id now-ms ^boolean goog.DEBUG))
  ([state sleeve-id now-ms debug?] (current-run-model state sleeve-id now-ms debug? :off-in-build))
  ([state sleeve-id now-ms debug? gate-status]
   (current-run-model* state sleeve-id (actions/now-ms state now-ms) debug? gate-status)))

(defn- current-run-model*
  [state sleeve-id now-ms debug? gate-status]
  (when-let [sleeve (sleeves/sleeve state sleeve-id)]
    (let [document (sleeves/document-for-sleeve state sleeve)
          run (shown-run state sleeve-id)
          clock-ms (get-in state contracts/dev-clock-path)
          rows (mapv #(table-row (entry-orders-by-coin run) %) (or (:signal-table run) []))
          targets (keep :target-usd rows)
          margins (keep :margin-usd rows)
          step (next-step document now-ms)]
      {:sleeve-id sleeve-id
       :strategy-id (:strategy-id sleeve)
       :strategy-name (:name document)
       :run-id (:id run)
       :run-state (:state run)
       :cycle-id (:cycle-id run)
       :skip-reason (:skip-reason run)
       :runner-note (:runner-note run)
       :step-log (step-log-rows document run)
       :result (result-model run)
       :show-orders? (boolean (seq (:orders run)))
       :approval (approval-model document run gate-status
                                 {:long-usd (sum-by #(when (pos? %) %) targets)
                                  :short-usd (sum-by #(when (neg? %) (- %)) targets)
                                  :projected-margin-usd (or (:projected-margin-usd run)
                                                            (when (seq margins) (reduce + 0 margins)))})
       :residual-count (residual-count run)
       :pending-action (when-let [pending (and run (not (contracts/terminal-run-state? (:state run))) (inbox-model/pending-action run))]
                         (assoc pending :message (or (:message (last (filter #(= (:kind pending) (:kind %)) (:attention run))))
                                                     (:runner-note run))))
       :run-detail-path (when (and run (contracts/terminal-run-state? (:state run)))
                          (actions/run-path (:strategy-id sleeve) (:id run)))
       :replay (replay-model state sleeve-id)
       :dev-clock {:enabled? (boolean debug?)
                   :clock-ms clock-ms
                   :label (if clock-ms (format-zone-clock (:schedule document) clock-ms) "system")
                   :next-at-ms (:at-ms step)}
       :header (merge {:account-label (sleeves/open-account-label state sleeve)
                       :mode (:mode sleeve)
                       :armed? (:armed? sleeve)
                       :allocated-usd (:allocated-usd sleeve)
                       :long-usd (sum-by #(when (pos? %) %) targets)
                       :short-usd (sum-by #(when (neg? %) (- %)) targets)
                       :projected-margin-usd (or (:projected-margin-usd run)
                                                 (when (seq margins) (reduce + 0 margins)))
                       :gross-usd (if (seq targets)
                                    (sum-by #(js/Math.abs %) targets)
                                    (sleeves/gross-usd sleeve))
                       :runner-health (or (:runner-health run) :not-started)
                       :paper-only-warning? true
                       :gate-status (when (= :live (:mode sleeve)) gate-status)
                       :next-step step}
                      (clocks document step))
       :table rows
       :signal-summary (signal-summary run)
       :empty-reason (when (empty? rows) empty-table-reason)})))

(def ^:private kind-rank {:coin-list 0 :boolean 1 :number 2})
(def ^:private basis-rank {:backtest 0 :suggested 1})

(defn ordered-parameter-keys
  "Parameter keys of `document` in display order: coin lists, switches, then
  numbers (backtest basis before suggested), each group by label."
  [document]
  (->> (:parameters document)
       (sort-by (fn [[_ p]] [(get kind-rank (:kind p) 3) (get basis-rank (:basis p) 2) (:label p)]))
       (mapv first)))

(defn settings-model
  "Sleeve settings rendered from the sleeve's document. `gate-status` is
  `:off-in-build`, `:not-armed` or `:on`."
  ([state sleeve-id] (settings-model state sleeve-id :off-in-build))
  ([state sleeve-id gate-status]
  (when-let [sleeve (sleeves/sleeve state sleeve-id)]
    (let [document (sleeves/document-for-sleeve state sleeve)
          drafts (get-in state (conj contracts/ui-path :parameter-drafts sleeve-id))
          errors (get-in state (conj contracts/ui-path :parameter-errors sleeve-id))]
      {:sleeve sleeve
       :document document
       :account-label (sleeves/account-label state sleeve)
       :account-options (sleeves/sleeve-account-options state)
       :account-note (when-let [account (:account (sleeves/current-run state sleeve-id))]
                       (str "The open run stays on " (sleeves/account-label state {:account account})
                            ". A change here applies to the next run."))
       :parameters (mapv (fn [k]
                           (let [p (get-in document [:parameters k])
                                 value (sleeves/sleeve-parameter-value document sleeve k)
                                 draft (get drafts k)]
                             {:key k
                              :label (:label p)
                              :kind (:kind p)
                              :basis (:basis p)
                              :value value
                              :draft draft
                              :text (if (some? draft) (str draft) (sleeves/format-parameter-value p value))
                              :error (get errors k)
                              :min (:min p)
                              :max (:max p)}))
                         (ordered-parameter-keys document))
       :allocated-usd (:allocated-usd sleeve)
       :allocated-error (get errors :allocated-usd)
       :mode (:mode sleeve)
       :mode-error (get-in state (conj contracts/ui-path :parameter-errors sleeve-id :mode))
       :armed? (:armed? sleeve)
       :can-arm? (sleeves/can-arm? sleeve)
       :gate {:placement-built? (not= :off-in-build gate-status)
              :placement-armed? (= :on gate-status)}
       :gate-status gate-status
       :can-flatten? (boolean (sleeves/current-run state sleeve-id))
       :remove-error (when (get errors :remove) (sleeves/remove-refusal state sleeve))}))))
