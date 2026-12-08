(ns hyperopen.strategies.infrastructure.persistence
  "Strategies sleeves and imported documents in IndexedDB through the shared
  boundary (HO-SPEC-015 13.3, `docs/BROWSER_STORAGE.md`).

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
