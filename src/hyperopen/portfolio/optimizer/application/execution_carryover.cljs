(ns hyperopen.portfolio.optimizer.application.execution-carryover
  "Resting carryover: stale open orders left on the book by PREVIOUS optimizer
  execution runs.

  A \"carryover\" entry records one resting order a previous run left on the book, so a
  later run can cancel it before submitting — otherwise the stale order fills on top of
  the new orders and over-allocates the account (the new plan's deltas are computed from
  settled positions only, never from open orders). Entries live at
  contracts/execution-resting-carryover-path — OUTSIDE execution-path, which is replaced
  wholesale on staging / discard / restage / ledger-apply, exactly the moments the
  carryover must survive."
  (:require [clojure.string :as str]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as execution-recovery]))

(defn norm-oid
  "Exchange order id normalized to a non-empty string, for set membership across the
   number/string shapes the feeds and responses use. nil when absent/blank."
  [v]
  (when (some? v)
    (let [s (str v)]
      (when (seq s) s))))

(defn order-oid
  "oid of a live open-order row, mirroring the trading screen's resolver (oid may be
   top-level or nested under :order, as a number or string)."
  [o]
  (norm-oid (or (:oid o) (:o o)
                (get-in o [:order :oid]) (get-in o [:order :o]))))

(defn- rows-from-open-orders-value
  "Order rows from one open-orders state value. The websocket `openOrders` channel
   stores the WHOLE payload map {:dex \"\" :user 0x… :orders [...]} at
   [:orders :open-orders] (verified live 2026-07-04) — treating that map as a row seq
   yields MapEntries and zero oids, which silently emptied the oid set and broke the
   pre-run cancellation filter. Mirrors the account tab's open-orders-seq."
  [v]
  (cond
    (nil? v) []
    (sequential? v) v
    (map? v) (let [nested (or (:orders v) (:openOrders v) (:data v))]
               (cond
                 (sequential? nested) nested
                 (map? (:order v)) [v]
                 :else []))
    :else []))

(defn- row-coin
  [o]
  (let [coin (or (:coin o) (get-in o [:order :coin]))]
    (when (some? coin)
      (let [s (str coin)]
        (when (seq s) s)))))

(defn- attach-dex-coin
  "Namespaces a bare per-dex snapshot coin with its dex (\"ORCL\" on dex \"xyz\" →
   \"xyz:ORCL\") so it matches plan instrument coins, which carry the dex prefix."
  [o dex]
  (let [coin (row-coin o)
        dex* (when (some? dex) (let [s (str dex)] (when (seq s) s)))]
    (if (and (map? o) coin dex*
             (not (str/includes? coin ":")))
      (assoc o :coin (str dex* ":" coin))
      o)))

(defn- cloid
  [o]
  (or (:cloid o) (get-in o [:order :cloid])))

(defn- with-cloid-of
  [o other]
  (cond-> o
    (and (nil? (cloid o)) (some? (cloid other))) (assoc :cloid (cloid other))))

(defn open-order-rows
  "Every open order the app currently knows about, merged across ALL live sources —
   no single source is complete:
   - [:orders :open-orders]            websocket feed (default dex only, payload-map shape)
   - [:orders :open-orders-snapshot]   frontendOpenOrders REST snapshot (carries cloid)
   - [:orders :open-orders-snapshot-by-dex]  per-dex snapshots (carry cloid; bare coins
                                              namespaced with their dex)
   - [:webdata2 :openOrders]           webData2 stream
   Deduped by oid: the first source wins, and takes the client id from a later one when
   it has none itself."
  [state]
  (let [flat (rows-from-open-orders-value (get-in state [:orders :open-orders]))
        snapshot (rows-from-open-orders-value (get-in state [:orders :open-orders-snapshot]))
        by-dex (mapcat (fn [[dex rows]]
                         (map #(attach-dex-coin % dex)
                              (rows-from-open-orders-value rows)))
                       (get-in state [:orders :open-orders-snapshot-by-dex]))
        wd2 (rows-from-open-orders-value (get-in state [:webdata2 :openOrders]))]
    (:out (reduce (fn [{:keys [index-by-oid out] :as acc} row]
                    (let [oid (order-oid row)
                          index (get index-by-oid oid)]
                      (cond
                        (nil? oid) acc
                        (some? index) (update-in acc [:out index] with-cloid-of row)
                        :else {:index-by-oid (assoc index-by-oid oid (count out))
                               :out (conj out row)})))
                  {:index-by-oid {} :out []}
                  (concat flat snapshot by-dex wd2)))))

(defn known-open-oids
  "Every oid any open-order source currently shows. Presence is evidence an order is
   live; absence from this set proves nothing."
  [state]
  (into #{} (keep order-oid) (open-order-rows state)))

(defn coin-dex
  "Perp dex an order's coin trades on: the prefix of a namespaced coin (\"xyz:ORCL\" ->
   \"xyz\"), else \"\" for the default dex."
  [coin]
  (let [s (some-> coin str)]
    (if (and s (str/includes? s ":"))
      (first (str/split s #":" 2))
      "")))

(defn- default-dex-hydrated?
  [state]
  (boolean (or (true? (get-in state [:orders :open-orders-hydrated?]))
               (seq (open-order-rows state)))))

(defn- snapshots-by-dex
  [state]
  (or (get-in state [:orders :open-orders-snapshot-by-dex]) {}))

(defn dex-open-oids
  "Known open oids when the source covering `dex` has hydrated, else nil. The default
   dex is covered by the websocket feed and the default snapshot; a named dex only by
   its own frontendOpenOrders snapshot."
  [state dex]
  (when (if (seq dex)
          (contains? (snapshots-by-dex state) dex)
          (default-dex-hydrated? state))
    (known-open-oids state)))

(defn open-oids
  "Complete set of oids live on the own-account book, or nil when completeness cannot be
   vouched for: the default dex must be hydrated, the named perp dex list must be known
   ([:perp-dexs]), and every named dex on it must have its own snapshot. nil means
   'unknown', never 'gone'."
  [state]
  (let [named (filter seq (map str (get state :perp-dexs)))]
    (when (and (default-dex-hydrated? state)
               (sequential? (get state :perp-dexs))
               (every? #(contains? (snapshots-by-dex state) %) named))
      (known-open-oids state))))

(defn- parse-int-value
  [value]
  (let [num (cond
              (number? value) value
              (string? value) (js/parseInt value 10)
              :else js/NaN)]
    (when (and (number? num)
               (not (js/isNaN num)))
      (js/Math.floor num))))

(defn- request-asset-idx
  [row]
  (or (get-in row [:request :action :orders 0 :a])
      (get-in row [:request :action :twap :a])))

(defn carryover-entry
  "Carryover record for a ledger row still working after its run, capturing everything a
   later run needs to CANCEL it: the exchange oid of a resting order, or the twapId of a
   running TWAP (both from the settled response), and the wire asset index (from the
   row's own frozen request, so no market-metadata resolution is needed at cancel time).
   nil for rows that are not working."
  [attempt-id row]
  (let [oid (execution/resting-oid row)
        twap-id (when (nil? oid) (execution-recovery/running-twap-id row))]
    (when (or (some? oid) (some? twap-id))
      (cond-> {:coin (execution/coin-for-row row)
               :instrument-id (:instrument-id row)
               :side (:side row)
               :quantity (:quantity row)
               :attempt-id attempt-id}
        (some? oid) (assoc :oid oid)
        (some? twap-id) (assoc :twap-id twap-id)
        (some? (request-asset-idx row)) (assoc :asset-id (request-asset-idx row))))))

(defn entry-key
  "Identity of a carryover or cancel entry: the normalized oid of an order, or
   \"twap:<id>\" for a running TWAP. nil when the entry has neither."
  [entry]
  (or (norm-oid (:oid entry))
      (some->> (norm-oid (:twap-id entry)) (str "twap:"))))

(defn merge-resting-carryover
  "Adds `entries` into the carryover vector, keyed by entry-key (a newer entry for a key
   already present replaces the old one). Entries without a usable key are dropped."
  [carryover entries]
  (let [entries* (filterv #(some? (entry-key %)) (or entries []))
        new-keys (into #{} (map entry-key) entries*)]
    (-> (vec (remove #(contains? new-keys (entry-key %)) (or carryover [])))
        (into entries*))))

(defn prune-resting-carryover
  "Removes the entries whose oid is in `oids`, or whose twapId is in `twap-ids` (any
   number/string shape) — used after a pre-run cancellation the exchange accepted."
  ([carryover oids]
   (prune-resting-carryover carryover oids nil))
  ([carryover oids twap-ids]
   (let [gone (into (into #{} (keep norm-oid) (or oids []))
                    (keep #(some->> (norm-oid %) (str "twap:")))
                    (or twap-ids []))]
     (if (seq gone)
       (vec (remove #(contains? gone (entry-key %)) (or carryover [])))
       (vec (or carryover []))))))

(defn record-resting-carryover
  "Folds a settled ledger into the carryover: prunes the oids and twapIds a successful
   pre-run cancellation removed, then adds the ledger's own working rows. Each entry
   remembers the account it was charged to, and when its ledger completed
   (:recorded-at-ms), so only a named-dex snapshot REQUESTED after that can prove it
   gone."
  [carryover ledger]
  (let [recorded-at-ms (:completed-at-ms ledger)
        noted (cond-> (select-keys ledger [:account-address])
                (number? recorded-at-ms) (assoc :recorded-at-ms recorded-at-ms))
        entries (keep #(carryover-entry (:attempt-id ledger) %) (:rows ledger))]
    (-> carryover
        (cond->
         (= :ok (get-in ledger [:cancellations :status]))
          (prune-resting-carryover (get-in ledger [:cancellations :oids])
                                   (get-in ledger [:cancellations :twap-ids])))
        (merge-resting-carryover (map #(merge % noted) entries)))))

(defn- dex-snapshot-requested-after?
  [state dex recorded-at-ms]
  (let [requested-at-ms (get-in state [:orders :open-orders-snapshot-requested-at-ms-by-dex dex])]
    (and (number? recorded-at-ms)
         (number? requested-at-ms)
         (> requested-at-ms recorded-at-ms))))

(defn- confirmed-gone?
  [state entry]
  (let [oid (norm-oid (:oid entry))
        dex (coin-dex (:coin entry))
        book (when oid (dex-open-oids state dex))]
    (and (set? book)
         (not (contains? book oid))
         (or (empty? dex)
             (dex-snapshot-requested-after? state dex (:recorded-at-ms entry))))))

(defn live-resting-carryover
  "Carryover entries of the account traded now that are still (as far as we can tell)
   working. Those of another account stay in `carryover` for when it is traded again.
   An entry is dropped only when it is confirmed gone: its oid is absent from a
   hydrated source covering its dex, and for a named dex that source is a snapshot
   requested after the entry was recorded. Running TWAPs are never confirmed gone
   here. Every other entry is kept — attempting to cancel an already-gone order is a
   tolerated per-status error, whereas skipping a live one recreates the
   double-allocation bug the carryover exists to prevent."
  [state carryover]
  (filterv #(and (some? (entry-key %))
                 (not (execution-account/not-traded? state %))
                 (not (confirmed-gone? state %)))
           (or carryover [])))

(defn carryover-cancels
  "Wire cancels for the given carryover entries, split into {:cancels [{:a :o}]
   :twap-cancels [{:a :t}] :unresolved [...]}: orders cancel by oid, running TWAPs by
   twapId. An entry missing its asset index or a parseable id cannot be cancelled and
   must halt the run — submitting new orders while a stale one may still fill is the
   over-allocation bug this cancellation prevents."
  [entries]
  (reduce (fn [acc {:keys [asset-id oid twap-id] :as entry}]
            (let [a (parse-int-value asset-id)
                  o (parse-int-value oid)
                  t (parse-int-value twap-id)]
              (cond
                (and (some? a) (some? o)) (update acc :cancels conj {:a a :o o})
                (and (some? a) (nil? oid) (some? t)) (update acc :twap-cancels conj {:a a :t t})
                :else (update acc :unresolved conj entry))))
          {:cancels [] :twap-cancels [] :unresolved []}
          (or entries [])))
