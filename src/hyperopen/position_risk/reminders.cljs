(ns hyperopen.position-risk.reminders
  (:require [hyperopen.account.context :as context]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.storage :as storage]))

(defn storage-error! [session]
  (swap! session assoc :storage-error? true))

(defn- read! [session coin]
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

(defn- deliver! [session store coin trade value]
  (let [delivered (assoc value :delivered (:revision value))
        state @store
        now (platform/now-ms)
        snapshot (get-in state [:webdata2 :clearinghouseState])
        live (some #(when (= coin (get-in % [:position :coin])) (:position %))
                   (:assetPositions snapshot))]
    (when (and (:active? @session) (not (:risk-notice state))
               (= (:scope @session) [(str (or (:network state) :mainnet)) (context/effective-account-address state)])
               (= :connected (get-in state [:websocket :health :transport :state]))
               (history/fresh? now (:time snapshot))
               (history/fresh? now (get-in state [:market-observations :active-asset-ctx coin]))
               (= (:szi live) (get-in @session [:target 0 coin 0]))
               (= (:entryPx live) (get-in @session [:target 0 coin 1]))
               (= (:fill-revision @session) (get-in @session [:target 1]))
               (= (:key trade) (get-in @session [:trades coin :key]))
               (= value (read! session coin)))
      (swap! store assoc :risk-notice {:coin coin :key (:key trade) :revision (:revision value)})
      (if (get-in @session [:temporary coin])
        (swap! session assoc-in [:temporary coin] delivered)
        (try (storage/write-reminder! (:scope @session) coin delivered)
             (catch :default _ (storage-error! session)))))))

(defn check! [session store coin trade now verified?]
  (when-let [value (and trade (read! session coin))]
    (if (not= (:trade value) (pr-str (:key trade)))
      (when verified? (cancel! session coin))
      (do
        (when (and verified? (not (:risk-notice @store)) (controls/due? trade value now)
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
