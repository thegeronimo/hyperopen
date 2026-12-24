(ns hyperopen.strategies.infrastructure.persistence
  "Strategies sleeves and imported documents in IndexedDB through the shared
  boundary (HO-SPEC-015 13.3).

  Each row is `{:record-id :schema-version :saved-at-ms :edn}` where `:edn`
  is the sleeve or document printed as EDN, so keywords, keyword-keyed maps
  and vectors round-trip exactly. Writes are committed: they resolve only on
  transaction completion. A row that cannot be read back, or reads back as
  an invalid sleeve or document, is reported under `:unreadable` and never
  dropped silently."
  (:require [cljs.reader :as reader]
            [cljs.spec.alpha :as s]
            [hyperopen.platform.indexed-db :as idb]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.strategies.domain.validate :as validate]
            [hyperopen.strategies.infrastructure.journal :as journal]))

(defn- print-edn [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false]
    (pr-str value)))

(defn- encode
  [record-id schema-version now-ms value]
  {:record-id record-id
   :schema-version schema-version
   :saved-at-ms now-ms
   :edn (print-edn value)})

(defn document-record-id
  "Store key of one document version: the printed `[id version]`."
  [document]
  (print-edn (contracts/document-key document)))

(defn- read-row
  [valid? row]
  (try
    (let [value (reader/read-string (:edn row))]
      (when (valid? value) value))
    (catch :default _ nil)))

(defn- valid-sleeve? [value]
  (s/valid? ::contracts/sleeve value))

(defn- valid-document? [value]
  (and (map? value) (nil? (validate/validate-document value))))

(defn- decode-rows
  "`{:values {k v} :unreadable [record-id ...]}` keyed by `key-fn`."
  [rows valid? key-fn]
  (reduce (fn [acc row]
            (if-let [value (read-row valid? row)]
              (assoc-in acc [:values (key-fn value)] value)
              (update acc :unreadable conj (:record-id row))))
          {:values {} :unreadable []}
          rows))

(defn load-all!
  "Promise of `{:sleeves {id sleeve} :documents {[id version] document}
  :runs {run-id run} :unreadable [record-id ...]}`. Rejects when either store cannot be read,
  so an unreadable store is never mistaken for an empty one."
  ([] (load-all! {}))
  ([opts]
   (-> (js/Promise.all
        #js [(idb/get-all-json-strict! idb/strategies-sleeves-store opts)
             (idb/get-all-json-strict! idb/strategies-documents-store opts)
             (journal/load-runs! opts)])
       (.then (fn [results]
                (let [sleeves (decode-rows (aget results 0) valid-sleeve? :id)
                      documents (decode-rows (aget results 1) valid-document? contracts/document-key)
                      runs (aget results 2)]
                  {:sleeves (:values sleeves)
                   :documents (:values documents)
                   :runs (:runs runs)
                   :unreadable (-> (:unreadable sleeves)
                                   (into (:unreadable documents))
                                   (into (:unreadable runs)))}))))))

(defn- delete-stale!
  "Delete every row of `store` whose key is not in `keep-ids`."
  [store keep-ids opts]
  (-> (idb/get-all-json-strict! store opts)
      (.then (fn [rows]
               (let [stale (remove #(contains? keep-ids %) (map :record-id rows))]
                 (js/Promise.all
                  (into-array (map #(idb/delete-key! store % opts) stale))))))
      (.then (fn [_] true))))

(defn- replace-all!
  [store entries opts]
  (-> (if (seq entries)
        (idb/put-many-committed! store entries opts)
        (js/Promise.resolve true))
      (.then (fn [_] (delete-stale! store (set (map first entries)) opts)))))

(defn persist-sleeves!
  "Make the sleeves store hold exactly `sleeves` (`{id sleeve}`): commit every
  sleeve in one transaction, then delete rows of sleeves no longer present."
  ([sleeves now-ms] (persist-sleeves! sleeves now-ms {}))
  ([sleeves now-ms opts]
   (replace-all! idb/strategies-sleeves-store
                 (mapv (fn [[id sleeve]]
                         [id (encode id contracts/sleeve-schema-version now-ms sleeve)])
                       sleeves)
                 opts)))

(defn- read-sleeve! [sleeve-id opts]
  (-> (idb/get-json! idb/strategies-sleeves-store sleeve-id opts)
      (.then (fn [row] (when row (read-row valid-sleeve? row))))))

(defn load-sleeve!
  "Promise of the stored sleeve, or nil when there is none that can be read."
  ([sleeve-id] (load-sleeve! sleeve-id {}))
  ([sleeve-id opts] (.catch (read-sleeve! sleeve-id opts) (fn [_] nil))))

(defn- joined!
  "Promise of `sleeve` as it is to be stored: whole when it is new, else the
  stored one with what the tab changed. Rejects for one that is gone."
  [sleeve before opts]
  (if (nil? before)
    (js/Promise.resolve sleeve)
    (-> (read-sleeve! (:id sleeve) opts)
        (.then (fn [stored]
                 (if stored
                   (settings/with-changes stored before sleeve)
                   (throw (js/Error. "This strategy is no longer stored. Reload the page."))))))))

(defn- open-run-of? [ids run]
  (and (contains? (set ids) (:sleeve-id run))
       (not (contracts/terminal-run-state? (:state run)))))

(defn- remove-sleeves!
  "Delete the rows of `ids`. Rejects when the journal holds an open run of one
  of them: only its sleeve closes the positions of a run."
  [ids opts]
  (-> (journal/load-runs! opts)
      (.then (fn [{:keys [runs]}]
               (if (some #(open-run-of? ids %) (vals runs))
                 (throw (js/Error. "This strategy has an open run and was not removed. Remove it once the run has ended."))
                 (js/Promise.all (into-array (map #(idb/delete-key! idb/strategies-sleeves-store % opts) ids))))))))

(defn persist-changes!
  "Write what a tab changed, as `settings/changes` describes it, and leave
  everything else as it is stored, so that a tab with an old copy does not
  bring old settings back. Callers hold one lock for all sleeves."
  ([changes now-ms] (persist-changes! changes now-ms {}))
  ([{:keys [sleeves before removed]} now-ms opts]
   (-> (js/Promise.all (into-array (map (fn [[id sleeve]] (joined! sleeve (get before id) opts)) sleeves)))
       (.then (fn [joined]
                (when (seq joined)
                  (idb/put-many-committed! idb/strategies-sleeves-store
                                           (mapv (fn [{:keys [id] :as sleeve}]
                                                   [id (encode id contracts/sleeve-schema-version now-ms sleeve)])
                                                 joined)
                                           opts))))
       (.then (fn [_] (when (seq removed) (remove-sleeves! removed opts))))
       (.then (fn [_] true)))))

(defn persist-documents!
  "Make the documents store hold exactly `documents` (`{[id version]
  document}`), keyed by the printed `[id version]`."
  ([documents now-ms] (persist-documents! documents now-ms {}))
  ([documents now-ms opts]
   (replace-all! idb/strategies-documents-store
                 (mapv (fn [[_ document]]
                         (let [record-id (document-record-id document)]
                           [record-id (encode record-id contracts/document-schema-version now-ms document)]))
                       documents)
                 opts)))
