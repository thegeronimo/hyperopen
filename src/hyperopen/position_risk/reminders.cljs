(ns hyperopen.position-risk.reminders
  (:require [hyperopen.platform :as platform]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.hip3 :as hip3]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.spot :as spot]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.trade :as trades]))

(def hidden-delay-ms
  "How long a hidden tab holds a reminder it could deliver. Only one tab may show it,
   and a tab in view comes first."
  10000)

(defn storage-error! [session]
  (swap! session assoc :storage-error? true))

(defn read! [session coin]
  (or (get-in @session [:temporary coin])
      (try (storage/read-reminder (:scope @session) coin)
           (catch :default _ (storage-error! session) nil))))

(defn cancel! [session coin]
  (swap! session update :temporary dissoc coin)
  (try (storage/write-reminder! (:scope @session) coin nil)
       (catch :default _ (storage-error! session))))

(defn change! [session [coin key minutes]]
  (let [{:keys [scope storage-error?]} @session
        trade (get-in @session [:trades coin])
        value (controls/reminder trade minutes (str (random-uuid)))]
    (when (and key (= key (:key trade)))
      (if-not value
        (cancel! session coin)
        (if storage-error?
          (when (platform/confirm! "Storage is unavailable. Keep this reminder in this tab only? Your position stays open.")
            (swap! session assoc-in [:temporary coin] value))
          (try
            (storage/write-reminder! scope coin value)
            (catch :default _
              (storage-error! session)
              (change! session [coin key minutes]))))))))

(defn- shown? [store revision]
  (some #(= revision (:revision %)) (:risk-notices @store)))

(defn- deliver! [session store coin trade value]
  (let [delivered (assoc value :delivered (:revision value))
        state @store
        now (platform/now-ms)
        base (get-in state [:webdata2 :clearinghouseState])
        live (cond
               (:spot? trade) (spot/lookup state (:base trade))
               (trades/native? coin)
               (some #(when (= coin (get-in % [:position :coin])) (:position %)) (:assetPositions base))
               :else (get (hip3/position-map state) coin))]
    (when (and (:active? @session) (not (shown? store (:revision value)))
               (= (:scope @session) (controls/scope state))
               (= :connected (get-in state [:websocket :health :transport :state]))
               (= coin (:coin live))
               (or (:spot? trade) (history/fresh? now (if (trades/native? coin) (:time base) (:snapshot-at live))))
               (hip3/live-mark live [(get-in state [:market-observations :active-asset-ctx coin])
                                     (get-in state [:active-assets :contexts coin :mark])] now true)
               (= (:szi live) (get-in @session [:target 0 coin 0]))
               (= (:entryPx live) (get-in @session [:target 0 coin 1]))
               (= (:fill-revision @session) (get-in @session [:target 1]))
               (= (:revision @session) (:target @session))
               (= (:key trade) (get-in @session [:trades coin :key]))
               (= value (read! session coin)))
      (swap! store update :risk-notices (fnil conj [])
             {:coin coin :label (:base trade) :key (:key trade) :revision (:revision value)})
      (if (get-in @session [:temporary coin])
        (swap! session assoc-in [:temporary coin] delivered)
        (try (storage/write-reminder! (:scope @session) coin delivered)
             (catch :default _ (storage-error! session)))))))

(defn- ready? [session coin now deliverable?]
  (let [since (or (get-in @session [:deliverable coin]) now)]
    (swap! session assoc-in [:deliverable coin] (when deliverable? since))
    (and deliverable? (or (not (platform/hidden?)) (>= (- now since) hidden-delay-ms)))))

(defn check! [session store coin trade now verified?]
  (when-let [value (and trade (read! session coin))]
    (if (not= (:trade value) (pr-str (:key trade)))
      (when verified? (cancel! session coin))
      (do
        (when (and (ready? session coin now
                           (and verified? (not (shown? store (:revision value))) (controls/due? trade value now)))
                   (not (contains? (:pending @session) coin)))
          (if (get-in @session [:temporary coin])
            (deliver! session store coin trade value)
            (do
              (swap! session update :pending (fnil conj #{}) coin)
              (-> (storage/claim! (storage/reminder-key (:scope @session) coin) (:revision value) now)
                  (.then #(when % (deliver! session store coin trade value)))
                  (.catch #(storage-error! session))
                  (.finally #(swap! session update :pending disj coin))))))
        value))))
