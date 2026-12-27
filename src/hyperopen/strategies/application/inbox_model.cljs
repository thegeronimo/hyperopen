(ns hyperopen.strategies.application.inbox-model
  "The mailbox: every entry a run recorded for the user, across all sleeves,
  with what still needs the user derived from the runs as they stand now
  rather than stored."
  (:require [clojure.string :as str]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.holdings :as holdings]))

(def ^:private entry-limit 20)

(defn- refused-closes?
  [run]
  (and (contains? #{:send-refused :send-error} (:runner-health run))
       (or (= :exit-submitted (:state run)) (true? (:flatten-requested? run)))))

(defn- flatten-exhausted?
  [run]
  (and (some? (:flatten-requested-at-ms run))
       (not (true? (:flatten-requested? run)))
       (not (contracts/terminal-run-state? (:state run)))
       (>= (or (:flatten-passes run) 0) 1)))

(defn pending-action
  "What the user must do for `run` right now, or nil: `{:kind :label :action}`."
  [run]
  (cond
    (contracts/terminal-run-state? (:state run)) nil

    (attention/held? run)
    {:kind :held-exit :label "Confirm and close now"
     :action [[:actions/strategies-confirm-resume (:sleeve-id run)]]}

    (= :fills-lost (:runner-health run))
    {:kind :fills-lost :label "Flatten"
     :action [[:actions/strategies-flatten (:sleeve-id run)]]}

    (refused-closes? run)
    {:kind :closes-refused :label "Retry now"
     :action [[:actions/strategies-tick]]}

    (flatten-exhausted? run)
    {:kind :flatten-exhausted :label "Flatten again"
     :action [[:actions/strategies-flatten (:sleeve-id run)]]}

    :else nil))

(defn run-needs-action?
  [run]
  (some? (pending-action run)))

(defn- clock-label
  [at-ms]
  (when (number? at-ms)
    (let [date (js/Date. at-ms)]
      (str (.toLocaleDateString date js/undefined #js {:weekday "short" :month "short" :day "numeric"})
           " " (.toLocaleTimeString date js/undefined #js {:hour "2-digit" :minute "2-digit"})))))

(defn- sleeve-label
  [state sleeve run]
  (str (sleeves/account-label state {:account (sleeves/run-account sleeve run)}) " · " (name (:mode sleeve))))

(defn- entry-row
  [state sleeve run pending read-ids {:keys [id kind at-ms message]}]
  (let [document (sleeves/document-for-sleeve state sleeve)
        needs-action? (and pending (= kind (:kind pending)))]
    {:id id
     :sleeve-id (:id sleeve)
     :kind kind
     :at-ms at-ms
     :when-label (clock-label at-ms)
     :strategy-name (:name document)
     :sleeve-label (sleeve-label state sleeve run)
     :message message
     :read? (and (not needs-action?) (contains? read-ids id))
     :needs-action? (boolean needs-action?)
     :action-label (when needs-action? (:label pending))
     :action (when needs-action? (:action pending))
     :dismiss-action (when-not needs-action? [[:actions/strategies-dismiss-attention (:id sleeve) id]])
     :href (actions/strategy-path (:strategy-id sleeve))}))

(defn- live? [run] (= :live (:provenance run)))

(def ^:private paused-text
  "The sleeve is paused with positions held; nothing will close them until it is armed again or flattened.")

(def ^:private flatten-text
  " Flatten closes every position in the strategy's markets and cancels every working order on the dex.")

(defn- derived-row
  "An item for a pending action the run never stored an entry for."
  [state sleeve run {:keys [kind label action]}]
  (let [document (sleeves/document-for-sleeve state sleeve)
        at-ms (or (:at-ms (last (:step-log run))) (:cycle-start-ms run))
        message (case kind
                  :closes-refused (str "Closes could not be sent: "
                                       (str/replace (or (:runner-note run) "see the run") #"[.]$" "") ".")
                  :flatten-exhausted "Flatten stopped with something still open."
                  :paused-open (str paused-text (when (live? run) flatten-text))
                  (or (:runner-note run) ""))]
    {:id (str (:id run) "/" (name kind))
     :sleeve-id (:id sleeve)
     :kind kind
     :at-ms at-ms
     :when-label (clock-label at-ms)
     :strategy-name (:name document)
     :sleeve-label (sleeve-label state sleeve run)
     :message message
     :read? false
     :needs-action? true
     :action-label label
     :action action
     :dismiss-action nil
     :href (actions/strategy-path (:strategy-id sleeve))}))

(defn- positions-open?
  "True while positions of the run may be open: a live run by its orders, a
  paper run by its state."
  [{:keys [state] :as run}]
  (if (live? run)
    (and (not= :flat state)
         (not (contracts/terminal-run-state? state))
         (holdings/may-hold? run))
    (contains? #{:holding :exit-submitted} state)))

(defn- paused-with-open-run?
  [sleeve run]
  (and (not (:armed? sleeve))
       (positions-open? run)
       (not (true? (:flatten-requested? run)))))

(defn- sleeve-pending-action
  "`pending-action`, plus the case only the sleeve knows: paused with
  positions held, which no tick will close."
  [sleeve run]
  (or (pending-action run)
      (when (paused-with-open-run? sleeve run)
        {:kind :paused-open :label "Flatten"
         :action [[:actions/strategies-flatten (:id sleeve)]]})))

(defn- asks-in-vain?
  "True for an entry that asks to press Flatten again when nothing is left to
  press it for."
  [pending {:keys [kind]}]
  (and (= :flatten-exhausted kind) (not= kind (:kind pending))))

(defn- sleeve-rows
  [state sleeve]
  (let [read-ids (set (:attention-read-ids sleeve))]
    (mapcat (fn [run]
              (let [pending (sleeve-pending-action sleeve run)
                    rows (->> (:attention run)
                              (remove #(asks-in-vain? pending %))
                              (map #(entry-row state sleeve run pending read-ids %)))]
                (if (and pending (not-any? #(= (:kind pending) (:kind %)) (:attention run)))
                  (cons (derived-row state sleeve run pending) rows)
                  rows)))
            (->> (vals (get-in state contracts/runs-path))
                 (filter #(and (= (:id sleeve) (:sleeve-id %)) (not= :replay (:provenance %))))))))

(defn inbox-model
  "`{:open? :entries :unread-count :needs-action? :lit?}` for the header
  mailbox; entries newest first, unread and needing-action ones counted."
  [state]
  (let [entries (->> (vals (sleeves/sleeves state))
                     (mapcat #(sleeve-rows state %))
                     (sort-by (juxt :at-ms :id))
                     reverse
                     (take entry-limit)
                     vec)
        unread (remove :read? entries)]
    {:open? (true? (get-in state [:header-ui :strategies-inbox-open?]))
     :entries entries
     :unread-count (count unread)
     :needs-action? (boolean (some :needs-action? unread))
     :lit? (boolean (seq unread))}))
