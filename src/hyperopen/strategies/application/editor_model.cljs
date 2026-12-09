(ns hyperopen.strategies.application.editor-model
  "View model for the strategy document editor (HO-SPEC-015 section 13.3):
  the text, its errors, and a preview of the targets the document would have
  produced on the most recent stored snapshots of the same strategy. Pure."
  (:require [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.document-actions :as document-actions]
            [hyperopen.strategies.domain.signal :as signal]))

(def preview-row-limit 12)

(defn preview-source-run
  "The latest run of any sleeve of `strategy-id` that holds at least two
  snapshots, or nil."
  [state strategy-id]
  (->> (vals (or (get-in state contracts/runs-path) {}))
       (filter #(and (= strategy-id (:strategy-id %))
                     (>= (count (:snapshots %)) 2)))
       (sort-by (juxt :cycle-start-ms :id))
       last))

(defn- preview-run
  [document run]
  (assoc run :parameters (merge (sleeves/default-parameters document)
                                (select-keys (:parameters run) (keys (:parameters document))))))

(defn preview-targets
  "The signal table `document` produces on `run`'s snapshots:
  `{:rows [{:coin :target-usd :eligible? :exclusion-reason}] :gross-usd
  :eligible-count}`, or `{:error message}` when the document cannot be
  applied to them."
  [state document run]
  (try
    (let [sleeve (or (sleeves/sleeve state (:sleeve-id run))
                     {:id (:sleeve-id run) :allocated-usd (:allocated-usd run) :parameters {}})
          table (signal/build-signal-table document sleeve (preview-run document run))]
      {:rows (mapv #(select-keys % [:coin :target-usd :eligible? :exclusion-reason]) (:rows table))
       :gross-usd (:gross-usd table)
       :eligible-count (:eligible-count table)})
    (catch :default e
      {:error (str "The preview could not run: " (or (.-message e) e))})))

(defn editor-model
  "nil when the editor is closed, else `{:kind :title :text :errors :valid?
  :save-label :preview}` where `:preview` is nil, or `{:source-run-id
  :source-cycle-id :rows :gross-usd :eligible-count :shown :total}` or
  `{:error}`."
  [state]
  (when-let [{:keys [kind strategy-id text document errors]} (get-in state document-actions/editor-path)]
    (let [valid? (and (some? document) (empty? errors))
          source (when (and valid? strategy-id) (preview-source-run state strategy-id))
          preview (when (and valid? source)
                    (let [{:keys [rows] :as targets} (preview-targets state document source)]
                      (if (:error targets)
                        targets
                        (let [shown (->> rows
                                         (sort-by #(- (js/Math.abs (or (:target-usd %) 0))))
                                         (take preview-row-limit)
                                         vec)]
                          (assoc targets
                                 :source-run-id (:id source)
                                 :source-cycle-id (:cycle-id source)
                                 :rows shown
                                 :shown (count shown)
                                 :total (count rows))))))]
      {:kind kind
       :title (if (= :import kind)
                "Import strategy"
                (str "Edit " (or (:name document) (some-> strategy-id name) "strategy")))
       :text text
       :errors (mapv document-actions/error-text errors)
       :valid? valid?
       :save-label (if valid?
                     (str "Save as v" (:version document) " (imported)")
                     "Save")
       :no-preview-reason (cond
                            (not valid?) nil
                            (nil? source) "No stored snapshots for this strategy yet; run or replay a sleeve to preview targets."
                            :else nil)
       :preview preview})))
