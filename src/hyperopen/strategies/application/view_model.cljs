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
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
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
   :account-label (sleeves/account-label state sleeve)
   :last-run-summary (last-run-summary state (:id sleeve))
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
  [:coin :reference-mid :signal-mid :own-move-bps :relative-move-bps :target-usd :size
   :executable-size :eligible? :exclusion-reason :filled-size :entry-px :unrealised-usd :margin-usd])

(defn- table-row
  [row]
  (-> (into {} (map (fn [k] [k (get row k)])) row-keys)
      (assoc :ticker (ticker (:coin row))
             :eligible? (boolean (:eligible? row))
             :trade-href (router/trade-route-path (:coin row)))))

(defn- sum-by [f rows]
  (reduce + 0 (keep f rows)))

(defn- clocks
  [document step]
  (when step
    {:countdown-label (countdown-label (:countdown-ms step))
     :zone-clock (format-zone-clock (:schedule document) (:at-ms step))
     :local-clock (format-local-clock (:at-ms step))}))

(defn current-run-model
  "The This weekend screen for `sleeve-id`: header and signal table. Until
  snapshots exist the table is empty with `:empty-reason`."
  [state sleeve-id now-ms]
  (when-let [sleeve (sleeves/sleeve state sleeve-id)]
    (let [document (sleeves/document-for-sleeve state sleeve)
          run (sleeves/current-run state sleeve-id)
          rows (mapv table-row (or (:signal-table run) []))
          targets (keep :target-usd rows)
          margins (keep :margin-usd rows)
          step (next-step document now-ms)]
      {:sleeve-id sleeve-id
       :strategy-id (:strategy-id sleeve)
       :strategy-name (:name document)
       :run-id (:id run)
       :run-state (:state run)
       :header (merge {:account-label (sleeves/account-label state sleeve)
                       :mode (:mode sleeve)
                       :armed? (:armed? sleeve)
                       :allocated-usd (:allocated-usd sleeve)
                       :long-usd (sum-by #(when (pos? %) %) targets)
                       :short-usd (sum-by #(when (neg? %) (- %)) targets)
                       :projected-margin-usd (or (:projected-margin-usd run)
                                                 (when (seq margins) (reduce + 0 margins)))
                       :gross-usd (sleeves/gross-usd sleeve)
                       :runner-health (or (:runner-health run) :not-started)
                       :paper-only-warning? true
                       :next-step step}
                      (clocks document step))
       :table rows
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
  "Sleeve settings rendered from the sleeve's document."
  [state sleeve-id]
  (when-let [sleeve (sleeves/sleeve state sleeve-id)]
    (let [document (sleeves/document-for-sleeve state sleeve)
          drafts (get-in state (conj contracts/ui-path :parameter-drafts sleeve-id))
          errors (get-in state (conj contracts/ui-path :parameter-errors sleeve-id))]
      {:sleeve sleeve
       :document document
       :account-label (sleeves/account-label state sleeve)
       :account-options (sleeves/sleeve-account-options state)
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
       :armed? (:armed? sleeve)
       :can-arm? (sleeves/can-arm? sleeve)
       :gate {:placement-built? false :placement-armed? false}})))
