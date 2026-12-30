(ns hyperopen.position-risk.replay
  (:require [goog.object :as gobj]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.reminders :as reminders]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.spot :as spot]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]))

(defn wake! [session]
  (let [{:keys [active? on-arrival]} @session]
    (when (and active? on-arrival) (on-arrival))
    nil))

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
          (.then #(when (= key (:funding-key @session))
                    (swap! session assoc :ledger %)
                    (wake! session)))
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

(defn signature [positions fill-counts]
  (into {} (map (fn [[coin p]] [coin [(:szi p) (:entryPx p) (:quote p) (:szDecimals p) (get fill-counts coin 0)]]))
        positions))

(defn runs?
  "Whether a tick may act on `revision`. The interval always may, and other causes
   may when no new fills are needed. Opening a row may ask for them once per interval."
  [{:keys [target asked?]} revision cause]
  (or (= :beat cause) (= revision target)
      (and (= :open cause) (not asked?))))

(defn refresh! [session positions [book :as revision] now]
  (let [{:keys [scope restored reconciled]} @session
        address (second scope)
        request (random-uuid)
        coins (keys positions)
        pending (remove (or restored #{}) coins)
        spot? (some :spot? (vals positions))
        keep-coins (filter #(= (get reconciled %) (get book %)) coins)]
    (swap! session
           (fn [state]
             (-> (cond-> state (not= revision (:target state)) (dissoc :fills-failed?))
                 (assoc :request request :attempt now :target revision :revision nil :asked? true)
                 (update :reconciled select-keys keep-coins)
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
               (swap! session assoc :trades trades :reconciled book
                      :revision revision :request nil :fills-failed? false
                      :paths (into {} (filter (comp :settled? val)) (select-keys (:paths @session) unchanged))
                      :incomplete (into {} (filter (comp :reason val)) reconciled)
                      :saved {} :last-window {} :cursor now)
               (wake! session)))))
        (.catch (fn [error]
                  (when (= request (:request @session))
                    (let [failed? (not (some-> error (gobj/get "inactiveRequest")))]
                      (swap! session #(if failed?
                                        (assoc % :request nil :fills-failed? true)
                                        (dissoc % :request :target)))
                      (when failed? (wake! session)))))))))

(defn- fetching? [{:keys [cursor fetching]} coin]
  (and (contains? fetching coin) (= cursor (get fetching coin))))

(defn- settle! [session coin trade cursor]
  (when (= cursor (get-in @session [:fetching coin]))
    (swap! session update :fetching dissoc coin))
  (when (and (= cursor (:cursor @session))
             (= (:key trade) (get-in @session [:trades coin :key])))
    (swap! session update-in [:paths coin] dissoc :bucket)
    (if (focused? session coin)
      (swap! session assoc-in [:settled coin] (:key trade))
      (swap! session update :last-window dissoc coin))))

(defn- request-gaps! [session coin trade marks now]
  (let [bucket (quot now history/minute)]
    (when (not= bucket (get-in @session [:last-window coin]))
      (swap! session assoc-in [:last-window coin] bucket)
      (let [windows (history/windows trade marks now)
            cached (get-in @session [:candles coin])
            wanted (take 3 (keep #(history/uncached-window cached %) windows))
            cursor (:cursor @session)
            fetch! (fn [window]
                     (-> (requests/candles! coin window #(focused? session coin))
                         (.then (fn [data]
                                  (when (and (focused? session coin) (= cursor (:cursor @session))
                                             (= (:key trade) (get-in @session [:trades coin :key])))
                                    (swap! session update-in [:candles coin] merge data))))
                         (.catch (fn [_] nil))))]
        (if (seq wanted)
          (do (swap! session assoc-in [:fetching coin] cursor)
              (.then (js/Promise.all (into-array (map fetch! wanted)))
                     (fn [_]
                       (settle! session coin trade cursor)
                       (wake! session))))
          (settle! session coin trade cursor))))))

(defn sample! [session coin boundary tick]
  (when (and (contains? (:restored @session) coin)
             (> boundary (get-in @session [:sampled coin] 0)))
    (swap! session assoc-in [:sampled coin] boundary)
    (when-let [sample (history/sample boundary tick)]
      (when (> boundary (:at (peek (get-in @session [:marks coin])) 0))
        (swap! session update-in [:marks coin] (fnil conj []) sample)
        (persist! session (storage/record! (:scope @session) coin sample))))))

(defn follow! [session coin now]
  (let [{:keys [trades marks paths focus]} @session
        t (get trades coin)
        path (get paths coin)]
    (when (and t (:settled? path) (not= coin focus))
      (swap! session assoc-in [:paths coin] (history/follow path t (get marks coin) now)))))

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
        shown (get paths coin)
        bucket (quot now history/grid)]
    (when (and t (focused? session coin) (not= bucket (:bucket shown)))
      (ledger! session coin t now)
      (request-gaps! session coin t samples now)
      (if (and (:settled? shown) (fetching? @session coin))
        (when-not (or (:missed? shown) (< (- now (:evaluated-at shown)) (* 2 history/minute)))
          (swap! session assoc-in [:paths coin :missed?] true)
          (wake! session))
        (let [path (history/evaluate t samples (get candles coin) now nil)
              settled? (and (= (:key t) (get-in @session [:settled coin]))
                            (not (fetching? @session coin)))]
          (when (> (- now (get-in @session [:saved coin] 0)) history/minute)
            (checkpoint! session coin t path now))
          (swap! session assoc-in [:paths coin]
                 (assoc path :bucket bucket :evaluated-at now :settled? settled?
                        :points (history/plot-points (:points path))))
          (when (or settled? (:settled? shown)) (wake! session)))))))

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
