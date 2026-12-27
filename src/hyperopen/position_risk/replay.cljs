(ns hyperopen.position-risk.replay
  (:require [hyperopen.platform :as platform]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.reminders :as reminders]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.spot :as spot]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]))

(defn- persist! [session task]
  (.catch task #(reminders/storage-error! session)))

(defn- restore! [session scope coin request]
  (-> (storage/restore! scope coin)
      (.catch (fn [_] (reminders/storage-error! session) nil))
      (.then (fn [{:keys [checkpoint marks]}]
               (when (= request (:request @session))
                 (let [summaries (mapv #(assoc % :source :mark) (:summaries checkpoint))
                       last-time (:at (peek summaries) 0)]
                   (swap! session
                          (fn [s]
                            (-> s
                                (assoc-in [:checkpoints coin] checkpoint)
                                (assoc-in [:marks coin] (into summaries (filter #(> (:at %) last-time) marks)))
                                (update :restored (fnil conj #{}) coin))))))))))

(defn- focused? [session coin]
  (boolean (and (:active? @session) (= coin (:focus @session))
                ((:inspecting? @session) coin))))

(defn- ledger! [session coin t now]
  (let [{:keys [scope funding-key funding-needed?]} @session
        key [(:key t) (quot now vol/hour) (:at t)]]
    (when (and (not (:spot? t)) (= "USDC" (:quote t)) (or (:flip? t) funding-needed?)
               (not= key funding-key) (focused? session coin))
      (swap! session assoc :ledger-at now :funding-key key :ledger nil)
      (-> (requests/funding! (second scope) (:opened-at t) now #(focused? session coin))
          (.then #(when (= key (:funding-key @session)) (swap! session assoc :ledger %)))
          (.catch (fn [_]
                    (when (and (= now (:ledger-at @session)) (not (focused? session coin)))
                      (swap! session dissoc :funding-key))))))))

(defn- fills! [session now]
  (let [{:keys [scope fill-revision book-signature fills]} @session
        stamp [fill-revision book-signature]]
    (if (and (= stamp (:stamp fills)) (< (- now (:at fills)) 60000))
      (:task fills)
      (let [active? #(boolean (and (:active? @session) (:target @session)
                                   (= stamp [(:fill-revision @session) (:book-signature @session)])))
            task (requests/individual-fills! (second scope) now active?)]
        (swap! session assoc :fills {:task task :stamp stamp :at now})
        (.catch task (fn [_]
                       (when (identical? task (get-in @session [:fills :task]))
                         (swap! session dissoc :fills))))
        task))))

(defn signature [positions]
  (into {} (map (fn [[coin p]] [coin [(:szi p) (:entryPx p) (:quote p) (:szDecimals p)]])) positions))

(defn refresh! [session positions revision now]
  (let [{:keys [scope restored]} @session
        address (second scope)
        request (random-uuid)
        coins (keys positions)
        pending (remove (or restored #{}) coins)
        spot? (some :spot? (vals positions))
        prior (:revision @session)
        keep-coins (when (= (rest prior) (rest revision))
                     (filter #(= (get (first prior) %) (get (first revision) %)) coins))]
    (swap! session
           (fn [state]
             (-> (assoc state :request request :attempt now :target revision)
                 (update :trades select-keys keep-coins)
                 (update :paths select-keys keep-coins)
                 (update :incomplete select-keys keep-coins))))
    (-> (js/Promise.all
         (into-array (concat [(fills! session now)
                              (when spot? (requests/transfers! address now
                                                             #(= request (:request @session))))]
                             (map #(restore! session scope % request) pending))))
        (.then
         (fn [results]
           (when (and (:active? @session) (= request (:request @session)))
             (let [rows (aget results 0)
                   reconciled (into {}
                                    (map (fn [[coin position]]
                                           [coin (if (:spot? position)
                                                   (spot/reconcile scope position rows (aget results 1))
                                                   (trade/reconcile scope position rows
                                                                    (get-in @session [:checkpoints coin])))]))
                                    positions)
                   trades (into {} (filter (comp :key val)) reconciled)
                   unchanged (filter #(= (get-in @session [:trades %]) (get trades %)) (keys trades))]
               (swap! session assoc :trades trades :revision revision :request nil
                      :paths (select-keys (:paths @session) unchanged)
                      :incomplete (into {} (filter (comp :reason val)) reconciled)
                      :saved {} :last-window {} :cursor now)))))
        (.catch (fn [_]
                  (when (= request (:request @session))
                    (swap! session assoc :request nil :revision nil)))))))

(defn- request-gaps! [session coin trade marks now]
  (let [bucket (quot now history/minute)]
    (when (not= bucket (get-in @session [:last-window coin]))
      (swap! session assoc-in [:last-window coin] bucket)
      (let [windows (history/windows trade marks now)
            cached (get-in @session [:candles coin])
            wanted (keep #(history/uncached-window cached %) windows)]
        (doseq [window (take 3 wanted)]
          (let [cursor (:cursor @session)]
            (-> (requests/candles! coin window #(focused? session coin))
              (.then (fn [data]
                       (when (and (focused? session coin) (= cursor (:cursor @session))
                                  (= (:key trade) (get-in @session [:trades coin :key])))
                         (swap! session #(-> % (update-in [:candles coin] merge data)
                                             (update :paths dissoc coin))))))
              (.catch (fn [_] nil)))))))))

(defn sample! [session coin boundary tick]
  (when (and (contains? (:restored @session) coin)
             (> boundary (get-in @session [:sampled coin] 0)))
    (swap! session assoc-in [:sampled coin] boundary)
    (when-let [sample (history/sample boundary tick)]
      (when (> boundary (:at (peek (get-in @session [:marks coin])) 0))
        (swap! session update-in [:marks coin] (fnil conj []) sample)
        (persist! session (storage/record! (:scope @session) coin sample))))))

(defn- checkpoint! [session coin trade path now]
  (let [cutoff (- (vol/boundary now vol/hour) (* 48 vol/hour))
        samples (get-in @session [:marks coin])
        summaries (into (vec (filter :summary? (:points path)))
                        (history/compact (:points path) cutoff))
        checkpoint (merge trade (select-keys path [:coverage :coverage-start :gaps :peak :trough])
                          {:cursor (:cursor @session) :summaries summaries})]
    (swap! session #(-> %
                        (assoc-in [:marks coin] (into summaries (drop-while (fn [p] (< (:at p) cutoff)) samples)))
                        (assoc-in [:saved coin] now)
                        (assoc-in [:checkpoints coin] checkpoint)))
    (persist! session (storage/save! (:scope @session) coin checkpoint))))

(defn prepare! [session coin now]
  (let [{:keys [trades marks candles paths]} @session
        t (get trades coin)
        samples (get marks coin)
        bucket (quot now history/grid)]
    (when (and t (focused? session coin) (not= bucket (get-in paths [coin :bucket])))
      (ledger! session coin t now)
      (request-gaps! session coin t samples now)
      (let [path (history/evaluate t samples (get candles coin) now nil)]
        (when (> (- now (get-in @session [:saved coin] 0)) history/minute)
          (checkpoint! session coin t path now))
        (swap! session assoc-in [:paths coin]
               (assoc path :bucket bucket :points (history/plot-points (:points path))))))))

(defn schedule! [session coins now]
  (when-not (:preparing? @session)
    (swap! session assoc :preparing? true)
    (letfn [(next! [remaining]
              (if (and (:active? @session) (seq remaining))
                (-> (platform/yield-to-main!)
                    (.then #(prepare! session (first remaining) now))
                    (.catch (fn [_] nil))
                    (.then #(next! (next remaining))))
                (swap! session dissoc :preparing?)))]
      (next! coins))))
