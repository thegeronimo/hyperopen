(ns hyperopen.telemetry
  (:require [clojure.string :as str]
            [hyperopen.platform :as platform]))

(def ^:private max-events
  2000)

(def market-projection-flush-event-limit
  60)

(def ^:private market-projection-flush-diagnostics-keys
  [:seq
   :event
   :at-ms
   :store-id
   :pending-count
   :overwrite-count
   :flush-duration-ms
   :queue-wait-ms
   :flush-count
   :max-pending-depth
   :p95-flush-duration-ms
   :queued-total
   :overwrite-total])

(def ^:private market-projection-flush-event
  :websocket/market-projection-flush)

(defonce ^:private event-seq
  (atom 0))

(defn- empty-history []
  {:items []
   :start 0})

(defonce ^:private event-log
  (atom (empty-history)))

(defonce ^:private market-projection-flush-event-log
  (atom (empty-history)))

(defonce ^:private market-projection-flush-diagnostics-event-log
  (atom (empty-history)))

(defn- history-items
  [history]
  (let [{:keys [items start]} (if (map? history)
                                history
                                {:items (or history []) :start 0})
        items* (or items [])
        start* (or start 0)]
    (if (or (zero? start*) (empty? items*))
      items*
      (into [] (concat (subvec items* start*)
                       (subvec items* 0 start*))))))

(defn- normalize-history
  [history]
  (if (map? history)
    history
    {:items (into [] (or history []))
     :start 0}))

(defn- append-bounded-entry
  [history entry limit]
  (let [{:keys [items start]} (normalize-history history)
        items* (or items [])
        start* (or start 0)]
    (if (< (count items*) limit)
      {:items (conj items* entry)
       :start start*}
      {:items (assoc items* start* entry)
       :start (mod (inc start*) limit)})))

(defn dev-enabled?
  "Dev-only guard for local diagnostics logging."
  []
  ^boolean goog.DEBUG)

(defn clear-events!
  []
  (reset! event-log (empty-history))
  (reset! market-projection-flush-event-log (empty-history))
  (reset! market-projection-flush-diagnostics-event-log (empty-history)))

(defn events
  []
  (history-items @event-log))

(defn market-projection-flush-events
  []
  (history-items @market-projection-flush-event-log))

(defn market-projection-flush-diagnostics-events
  []
  (history-items @market-projection-flush-diagnostics-event-log))

(defn events-json
  []
  (js/JSON.stringify (clj->js (events)) nil 2))

(defn- safe-log-value
  [value]
  (if (or (nil? value)
          (string? value)
          (number? value)
          (keyword? value)
          (boolean? value))
    value
    (try
      (pr-str value)
      (catch :default _
        "<unprintable>"))))

(defn- append-event!
  [entry]
  (swap! event-log
         (fn [entries]
           (append-bounded-entry entries entry max-events))))

(defn- append-market-projection-flush-event!
  [entry]
  (when (= market-projection-flush-event (:event entry))
    (swap! market-projection-flush-event-log
           (fn [entries]
             (append-bounded-entry entries entry market-projection-flush-event-limit)))
    (swap! market-projection-flush-diagnostics-event-log
           (fn [entries]
             (append-bounded-entry entries
                                   (select-keys entry market-projection-flush-diagnostics-keys)
                                   market-projection-flush-event-limit)))))

(defn emit!
  ([event]
   (emit! event {}))
  ([event attrs]
   (when (dev-enabled?)
     (let [entry (merge {:seq (swap! event-seq inc)
                         :event event
                         :at-ms (platform/now-ms)}
                        (or attrs {}))]
       (append-event! entry)
       (append-market-projection-flush-event! entry)
       entry))))

(defn log!
  [& args]
  (when (dev-enabled?)
    (let [values (mapv safe-log-value args)]
      (emit! :log/message
             {:message (str/join " " (map str values))
              :args values}))))
