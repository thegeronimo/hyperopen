(ns hyperopen.strategies.infrastructure.journal
  "Strategies run journal in IndexedDB (HO-SPEC-015 section 10).

  Each row is `{:record-id :schema-version :saved-at-ms :edn :kind :run-id}`
  where `:edn` is the run or step record printed as EDN. A run row is keyed
  by the run id and replaced on every commit; a step row is keyed by
  `run-id/step/at-ms` and kept as history. Writes are committed: they resolve
  only on transaction completion. A row that cannot be read back, or reads
  back as an invalid run, is reported under `:unreadable`."
  (:require [cljs.reader :as reader]
            [cljs.spec.alpha :as s]
            [clojure.string :as str]
            [hyperopen.platform.indexed-db :as idb]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.attempts :as attempts]))

(defn- print-edn [value]
  (binding [*print-length* nil *print-level* nil *print-meta* false]
    (pr-str value)))

(defn run-row
  "`[record-id row]` of the run, keyed by its id."
  [run now-ms]
  (let [record-id (:id run)]
    [record-id {:record-id record-id
                :schema-version contracts/journal-schema-version
                :saved-at-ms now-ms
                :kind :run
                :run-id (:id run)
                :edn (print-edn run)}]))

(defn step-row
  "`[record-id row]` of one committed step of `run`."
  [run step-id now-ms]
  (let [record-id (str (:id run) "/" (name step-id) "/" now-ms)]
    [record-id {:record-id record-id
                :schema-version contracts/journal-schema-version
                :saved-at-ms now-ms
                :kind :step
                :run-id (:id run)
                :edn (print-edn {:run-id (:id run)
                                 :step-id step-id
                                 :state (:state run)
                                 :at-ms now-ms
                                 :log (last (:step-log run))})}]))

(defn attempt-row
  "`[record-id row]` of a send attempt committed before the HTTP call
  (HO-SPEC-015 section 6: every send has a committed intent record)."
  [{:keys [run-id nonce at-ms] :as attempt}]
  (let [record-id (str run-id "/attempt/" nonce)]
    [record-id {:record-id record-id
                :schema-version contracts/journal-schema-version
                :saved-at-ms at-ms
                :kind :attempt
                :run-id run-id
                :edn (print-edn attempt)}]))

(defn commit-attempt!
  "Write one attempt row in its own committed transaction. Resolves to the
  attempt; rejects when the journal refuses, so nothing is sent."
  ([attempt] (commit-attempt! attempt {}))
  ([attempt opts]
   (-> (idb/put-many-committed! idb/strategies-journal-store [(attempt-row attempt)] opts)
       (.then (fn [_] attempt)))))

(defn- run-kind? [row]
  (= "run" (some-> (:kind row) name)))

(defn- read-run [row]
  (try
    (let [value (reader/read-string (:edn row))]
      (when (s/valid? ::contracts/run value) value))
    (catch :default _ nil)))

(defn decode-run-rows
  "`{:runs {run-id run} :unreadable [record-id ...]}` from raw journal rows;
  step rows are ignored."
  [rows]
  (reduce (fn [acc row]
            (if-let [run (read-run row)]
              (assoc-in acc [:runs (:id run)] run)
              (update acc :unreadable conj (:record-id row))))
          {:runs {} :unreadable []}
          (filter run-kind? rows)))

(defn commit-run!
  "Write the run row and one step row in a single transaction. Resolves to
  `run`."
  ([run step-id now-ms] (commit-run! run step-id now-ms {}))
  ([run step-id now-ms opts]
   (-> (idb/put-many-committed! idb/strategies-journal-store
                                [(run-row run now-ms) (step-row run step-id now-ms)]
                                opts)
       (.then (fn [_] run)))))

(defn commit-runs!
  "Write one run row per run in a single transaction. Resolves to the vector
  of runs."
  ([runs now-ms] (commit-runs! runs now-ms {}))
  ([runs now-ms opts]
   (let [runs (vec runs)]
     (-> (if (seq runs)
           (idb/put-many-committed! idb/strategies-journal-store
                                    (mapv #(run-row % now-ms) runs)
                                    opts)
           (js/Promise.resolve true))
         (.then (fn [_] runs))))))

(defn- row-kind? [kind row]
  (= kind (some-> (:kind row) name)))

(defn- read-edn [row]
  (try (reader/read-string (:edn row)) (catch :default _ nil)))

(defn- attempt-rows [rows run-id]
  (let [prefix (str run-id "/attempt/")]
    (filter #(or (and (row-kind? "attempt" %) (= run-id (:run-id %)))
                 (str/starts-with? (str (:record-id %)) prefix))
            rows)))

(defn- attempts-of [rows run-id]
  (into [] (comp (map read-edn) (filter map?)) (attempt-rows rows run-id)))

(defn attempted-cloids
  "Every cloid named by a committed send attempt of `run-id` in `rows`."
  [rows run-id]
  (into #{} (mapcat :cloids) (attempts-of rows run-id)))

(defn attempt-counts
  "`{kind count}` of the committed send attempts of `run-id` in `rows`; the
  next cloid index of a kind is its count, which only ever grows."
  [rows run-id]
  (frequencies (keep #(some-> (:kind %) keyword) (attempts-of rows run-id))))

(defn flatten-request-row
  "`[record-id row]` of the kill-switch request for `run-id`, keyed by the run
  so there is one, written without the sleeve lock so a send in flight can
  see it before HTTP."
  [run-id now-ms]
  (let [record-id (str run-id "/flatten-request")]
    [record-id {:record-id record-id
                :schema-version contracts/journal-schema-version
                :saved-at-ms now-ms
                :kind :flatten-request
                :run-id run-id
                :edn (print-edn {:run-id run-id :requested-at-ms now-ms})}]))

(defn commit-flatten-request!
  ([run-id now-ms] (commit-flatten-request! run-id now-ms {}))
  ([run-id now-ms opts]
   (-> (idb/put-many-committed! idb/strategies-journal-store [(flatten-request-row run-id now-ms)] opts)
       (.then (fn [_] run-id)))))

(defn flatten-requested-at
  "The instant of the committed kill-switch request for `run-id`, or nil."
  [rows run-id]
  (some->> rows
           (filter #(and (row-kind? "flatten-request" %) (= run-id (:run-id %))))
           first
           read-edn
           :requested-at-ms))

(defn journaled-run
  "The run as every guard should see it: the run row with the committed
  kill-switch request latched onto it. A request the run row does not know
  yet is a pending one, so the passes start from it."
  [rows run-id]
  (let [run (get-in (decode-run-rows rows) [:runs run-id])
        requested-at (flatten-requested-at rows run-id)]
    (cond-> run
      (and run requested-at (nil? (:flatten-requested-at-ms run)))
      (assoc :flatten-requested-at-ms requested-at
             :flatten-requested? (not (or (contracts/terminal-run-state? (:state run)) (= :flat (:state run))))
             :flatten-passes 0))))

(defn read-journal
  "Everything `rows` hold about `run-id`: `{:run run-or-nil :attempted-cloids
  #{cloid} :attempt-counts {kind n} :unanswered {cloid record} :unsettled
  [order] :unreadable-attempts n}`."
  [rows run-id]
  (let [run (journaled-run rows run-id)
        attempts (attempts-of rows run-id)]
    {:run run
     :attempted-cloids (attempted-cloids rows run-id)
     :attempt-counts (attempt-counts rows run-id)
     :unanswered (attempts/unanswered run attempts)
     :unsettled (attempts/unsettled run attempts)
     :unreadable-attempts (+ (- (count (attempt-rows rows run-id)) (count attempts))
                             (attempts/not-understood run attempts))}))

(defn load-run!
  "Promise of `read-journal` for `run-id`, read fresh from the journal.
  Rejects when the journal cannot be read."
  ([run-id] (load-run! run-id {}))
  ([run-id opts]
   (-> (idb/get-all-json-strict! idb/strategies-journal-store opts)
       (.then (fn [rows] (read-journal rows run-id))))))

(defn decode-run-rows-with-requests
  "`decode-run-rows`, with every run carrying its committed kill-switch
  request and the orders that were tried without an answer, so a reload never
  forgets a Flatten whose run commit did not land or an order that may exist."
  [rows]
  (let [decoded (decode-run-rows rows)]
    (assoc decoded :runs (into {}
                               (map (fn [[id _]]
                                      (let [{:keys [run] :as journaled} (read-journal rows id)]
                                        [id (attempts/with-attempts run journaled)])))
                               (:runs decoded)))))

(defn load-runs!
  "Promise of `{:runs {run-id run} :unreadable [record-id ...]}`. Rejects when
  the journal cannot be read, so an unreadable journal blocks new work rather
  than looking empty."
  ([] (load-runs! {}))
  ([opts]
   (-> (idb/get-all-json-strict! idb/strategies-journal-store opts)
       (.then decode-run-rows-with-requests))))
