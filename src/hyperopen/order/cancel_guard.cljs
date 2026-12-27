(ns hyperopen.order.cancel-guard
  (:require [clojure.string :as str]
            [hyperopen.account.moved-rows :as moved-rows]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading :as trading-api]))

(def ^:private rich-guard-path
  [:orders :recently-canceled-order-keys])

(defn normalize-oid
  [value]
  (cond
    (map? value)
    (trading-api/resolve-cancel-order-oid value)

    (some? value)
    (trading-api/resolve-cancel-order-oid {:oid value})

    :else
    nil))

(defn oid-set
  [oids]
  (->> (cond
         (nil? oids) []
         (set? oids) oids
         (sequential? oids) oids
         :else [oids])
       (keep normalize-oid)
       set))

(defn- normalize-asset-id
  [value]
  (trading-api/resolve-cancel-order-oid {:oid value}))

(defn- normalize-dex
  [value]
  (let [text (some-> value str str/trim)]
    (when (seq text)
      text)))

(defn- order-value
  [m k]
  (or (get m k)
      (get-in m [:order k])))

(defn- guard-entry
  [value]
  (when-let [oid (normalize-oid value)]
    (let [asset-id (when (map? value)
                     (some normalize-asset-id
                           [(order-value value :asset-id)
                            (order-value value :assetId)
                            (order-value value :asset-idx)
                            (order-value value :assetIdx)
                            (order-value value :asset)
                            (order-value value :a)]))
          dex (when (map? value)
                (some normalize-dex
                      [(order-value value :dex)]))]
      (cond-> {:oid oid}
        (some? asset-id) (assoc :asset-id asset-id)
        (some? dex) (assoc :dex dex)))))

(defn guard-entry-set
  [entries]
  (->> (cond
         (nil? entries) []
         (set? entries) entries
         (sequential? entries) entries
         :else [entries])
       (keep guard-entry)
       set))

(defn cancel-request-oids
  [request]
  (oid-set (get-in request [:action :cancels] [])))

(defn cancel-request-guard-entries
  [request]
  (guard-entry-set (get-in request [:action :cancels] [])))

(defn state-guard-entries
  [state]
  (let [rich-entries (guard-entry-set (get-in state rich-guard-path))
        rich-oids (set (keep :oid rich-entries))
        summary-entries (->> (guard-entry-set (get-in state [:orders :recently-canceled-oids]))
                             (remove #(contains? rich-oids (:oid %)))
                             set)]
    (into rich-entries summary-entries)))

(defn record-canceled-oids
  [state oids]
  (let [entries (guard-entry-set oids)
        oids* (set (keep :oid entries))]
    (if (seq oids*)
      (-> state
          (update-in [:orders :recently-canceled-oids]
                     (fn [existing]
                       (into (oid-set existing) oids*)))
          (update-in rich-guard-path
                     (fn [existing]
                       (into (guard-entry-set existing) entries))))
      state)))

(def ^:private last-press-path
  [:orders :last-cancel-press])

(def ^:private moved-twaps-path
  [:orders :moved-twap-rows])

(defn note-press
  "Remembers what was cancelled at `now-ms`."
  [state request now-ms]
  (assoc-in state last-press-path {:action (:action request) :at-ms now-ms}))

(defn forget-press
  "For a cancel that was refused: the row is still there, and pressing again tries again."
  [state request]
  (cond-> state
    (= (:action request) (get-in state (conj last-press-path :action)))
    (update :orders dissoc :last-cancel-press)))

(defn- listed-twaps
  "The numbers of the TWAPs that the table shows. It leaves out finished ones."
  [rows]
  (into #{}
        (keep (fn [row]
                (let [[twap-id state] (if (sequential? row)
                                        row
                                        [(:twapId row) (merge row (:state row))])]
                  (when-not (:finished state)
                    twap-id))))
        rows))

(defn with-running-twaps
  "Takes over the list of running TWAPs that arrived at `now-ms`. When it names others
  than the last one, the rows have moved."
  [state rows now-ms]
  (cond-> (assoc-in state [:orders :twap-states] rows)
    (moved-rows/moved? (listed-twaps (get-in state [:orders :twap-states]))
                       (listed-twaps rows))
    (update-in moved-twaps-path moved-rows/moved now-ms)))

(defn- twap-click-held-back
  [state action now-ms]
  (let [last-press (get-in state last-press-path)
        stray-click (moved-rows/stray-click (get-in state moved-twaps-path) action now-ms)]
    (cond
      (and (= action (:action last-press))
           (account-requests/moments-ago? (:at-ms last-press) now-ms))
      [[:effects/save (conj last-press-path :at-ms) now-ms]]

      stray-click
      [[:effects/save moved-twaps-path stray-click]])))

(defn held-back
  "The effects of a click at `now-ms` on the cancel button of a row when it belongs to the
  click before, or nil.

  The row of a cancelled order is gone at once and the next one moves up, so the second
  click of a double click lands there. Whoever clicks on sees one order after the other go,
  and half a second after a cancel a click counts again. A TWAP stays in the list until the
  exchange tells that it has ended. People click on until it goes, so clicks on the same
  one are one press, and one that comes just after the rows have moved may have been meant
  for another one."
  [state {:keys [action]} now-ms]
  (if (= "twapCancel" (:type action))
    (twap-click-held-back state action now-ms)
    (let [last-press (get-in state last-press-path)]
      (when (and (some-> (:at-ms last-press) (account-requests/moments-ago? now-ms))
                 (not= action (:action last-press)))
        []))))

(defn- matching-identity?
  [guard-entry order-entry k]
  (let [guard-value (get guard-entry k)
        order-value (get order-entry k)]
    (or (nil? guard-value)
        (nil? order-value)
        (= guard-value order-value))))

(defn- guard-entry-matches?
  [guard-entry order-entry]
  (and (= (:oid guard-entry) (:oid order-entry))
       (matching-identity? guard-entry order-entry :asset-id)
       (matching-identity? guard-entry order-entry :dex)))

(defn- guarded-open-order?
  [guarded-entries order]
  (when-let [order-entry (guard-entry order)]
    (some #(guard-entry-matches? % order-entry) guarded-entries)))

(defn- prune-open-order-rows
  [rows guarded-entries]
  (->> (or rows [])
       (remove #(guarded-open-order? guarded-entries %))
       vec))

(defn prune-open-order-payload
  [payload guarded-entries]
  (let [guarded-entries* (guard-entry-set guarded-entries)]
    (cond
      (not (seq guarded-entries*))
      payload

      (sequential? payload)
      (prune-open-order-rows payload guarded-entries*)

      (map? payload)
      (cond-> payload
        (sequential? (:orders payload))
        (update :orders prune-open-order-rows guarded-entries*)

        (sequential? (:openOrders payload))
        (update :openOrders prune-open-order-rows guarded-entries*)

        (sequential? (:data payload))
        (update :data prune-open-order-rows guarded-entries*))

      :else
      payload)))

(defn prune-open-order-sources
  [state guarded-entries]
  (let [guarded-entries* (guard-entry-set guarded-entries)]
    (if (seq guarded-entries*)
      (-> state
          (update-in [:orders :open-orders]
                     prune-open-order-payload
                     guarded-entries*)
          (update-in [:orders :open-orders-snapshot]
                     prune-open-order-payload
                     guarded-entries*)
          (update-in [:orders :open-orders-snapshot-by-dex]
                     (fn [orders-by-dex]
                       (let [orders-by-dex* (if (map? orders-by-dex)
                                              orders-by-dex
                                              {})]
                         (reduce-kv
                          (fn [acc dex dex-orders]
                            (assoc acc
                                   dex
                                   (prune-open-order-payload dex-orders guarded-entries*)))
                          (empty orders-by-dex*)
                          orders-by-dex*)))))
      state)))
