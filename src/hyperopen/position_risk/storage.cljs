(ns hyperopen.position-risk.storage
  (:require [hyperopen.platform :as platform]
            [hyperopen.platform.indexed-db :as db]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]))

(def options {:db-name "hyperopen-position-risk" :db-version 1
              :store-names ["marks" "trades" "claims"]})

(defn- transaction! [stores f]
  (-> (db/open-db! options)
      (.then (fn [database]
               (js/Promise.
                (fn [resolve reject]
                  (let [tx (.transaction database (clj->js stores) "readwrite")
                        result (volatile! nil)]
                    (set! (.-oncomplete tx) #(resolve @result))
                    (set! (.-onabort tx) #(reject (.-error tx)))
                    (f tx #(vreset! result %)))))))))

(defn- on-read! [request f]
  (set! (.-onsuccess request) (fn [_] (f (.-result request)))))

(defn- market-key [[network] coin] (str network "|" (name (trade/venue coin)) "|" coin))
(defn- trade-key [scope coin] (pr-str [scope (trade/venue coin) coin]))

(defn- restore-hour [hour data]
  (keep (fn [i]
          (let [price (aget data i)]
            (when (pos? price)
              (history/sample (+ hour (* history/grid (quot i 2)))
                              [(aget data (inc i)) price]))))
        (range 0 (.-length data) 2)))

(defn restore! [scope coin]
  (let [market (market-key scope coin)]
    (transaction!
     ["marks" "trades"]
     (fn [tx done]
       (let [marks (.objectStore tx "marks")
             rows (volatile! [])
             checkpoint (volatile! nil)
             cursor (.openCursor marks (.bound js/IDBKeyRange #js [market 0] #js [market js/Number.MAX_SAFE_INTEGER]))]
         (on-read! (.get (.objectStore tx "trades") (trade-key scope coin))
                   #(vreset! checkpoint (js->clj % :keywordize-keys true)))
         (on-read! cursor
                   (fn [c]
                     (if c
                       (do (vswap! rows into (restore-hour (aget (.-key c) 1) (.-value c)))
                           (.continue c))
                       (done {:checkpoint @checkpoint :marks @rows})))))))))

(defn record! [scope coin {:keys [at price received]}]
  (let [hour (vol/boundary at vol/hour)
        k #js [(market-key scope coin) hour]
        i (* 2 (quot (- at hour) history/grid))]
    (transaction!
     ["marks"]
     (fn [tx _]
       (let [store (.objectStore tx "marks")]
         (on-read! (.get store k)
                   (fn [old]
                     (let [grid (or old (js/Float64Array. 1440))]
                       (when (> received (aget grid (inc i)))
                         (aset grid i price)
                         (aset grid (inc i) received)
                         (.put store grid k))))))))))

(defn save! [scope coin checkpoint]
  (let [k (trade-key scope coin)]
    (transaction!
     ["trades"]
     (fn [tx _]
       (let [store (.objectStore tx "trades")]
         (on-read! (.get store k)
                   (fn [old]
                     (when (>= (:cursor checkpoint) (or (some-> old (aget "cursor")) 0))
                       (.put store (clj->js checkpoint) k)))))))))

(defn- prune-checkpoints! [store cutoff]
  (let [entries (volatile! [])]
    (on-read! (.openCursor store)
              (fn [c]
                (if c
                  (let [v (.-value c)
                        cursor (aget v "cursor")]
                    (if (< cursor cutoff)
                      (.delete c)
                      (vswap! entries conj [cursor (.-key c) (.-length (js/JSON.stringify v))]))
                    (.continue c))
                  (reduce (fn [remaining [_ k bytes]]
                            (if (<= bytes remaining)
                              (- remaining bytes)
                              (do (.delete store k) remaining)))
                          (* 16 1024 1024) (sort-by first > @entries)))))))

(defn prune! [now]
  (transaction!
   ["marks" "trades" "claims"]
   (fn [tx _]
     (let [marks (.objectStore tx "marks")
           cutoff (- (vol/boundary now vol/hour) (* 48 vol/hour))]
       (on-read! (.getAllKeys marks)
                 (fn [keys]
                   (let [newest (sort-by #(aget % 1) > (array-seq keys))]
                     (doseq [[i k] (map-indexed vector newest)]
                       (when (or (< (aget k 1) cutoff) (>= i 4096))
                         (.delete marks k))))))
       (prune-checkpoints! (.objectStore tx "trades") (- now (* 90 24 vol/hour)))
       (on-read! (.openCursor (.objectStore tx "claims"))
                 (fn [c]
                   (when c
                     (when (< (aget (.-value c) "cursor") (- now (* 24 vol/hour)))
                       (.delete c))
                     (.continue c))))))))

(defn clear! []
  (transaction! ["marks" "trades"]
                (fn [tx _]
                  (doseq [name ["marks" "trades"]] (.clear (.objectStore tx name))))))

(defn forget! [scope coin]
  (db/delete-key! "trades" (trade-key scope coin) options))

(defn reminder-key [scope coin]
  (str "hyperopen.review.v1." (trade-key scope coin)))

(defn read-reminder [scope coin]
  (when-let [value (platform/local-storage-get (reminder-key scope coin))]
    (js->clj (js/JSON.parse value) :keywordize-keys true)))

(defn write-reminder! [scope coin reminder]
  (let [k (reminder-key scope coin)]
    (if reminder
      (platform/local-storage-set! k (js/JSON.stringify (clj->js reminder)))
      (platform/local-storage-remove! k))))

(defn claim! [key revision now]
  (transaction!
   ["claims"]
   (fn [tx done]
     (let [store (.objectStore tx "claims")]
       (on-read! (.get store key)
                 (fn [old]
                   (when (or (not= revision (some-> old (aget "revision")))
                             (>= (- now (aget old "cursor")) 15000))
                     (.put store #js {:revision revision :cursor now} key)
                     (done true))))))))
