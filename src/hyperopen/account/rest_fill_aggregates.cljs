(ns hyperopen.account.rest-fill-aggregates
  "REST `userFills` pages are requested with `aggregateByTime`, so one REST row
  stands for every trade an order crossed at one instant, while websocket
  `userFills` rows are per trade. REST rows are marked in metadata when they
  enter `[:orders :fills]`, and a later websocket row of an order instant a
  REST row already summarises is not admitted again.")

(defn- aggregate-key
  [row]
  (when (map? row)
    (when-let [oid (:oid row)]
      [(:coin row) oid (:time row)])))

(defn- rest-aggregate?
  [row]
  (true? (::rest-aggregate? (meta row))))

(defn mark-rest-rows
  "REST rows tagged as aggregates; anything that is not a sequence of rows is
  returned unchanged."
  [rows]
  (if (sequential? rows)
    (mapv (fn [row]
            (if (map? row)
              (vary-meta row assoc ::rest-aggregate? true)
              row))
          rows)
    rows))

(defn outside-rest-aggregates
  "The `incoming` websocket rows whose order instant no marked REST row in
  `existing` already covers."
  [existing incoming]
  (let [covered (into #{}
                      (comp (filter rest-aggregate?)
                            (keep aggregate-key))
                      existing)]
    (if (empty? covered)
      (vec incoming)
      (filterv #(not (contains? covered (aggregate-key %))) incoming))))
