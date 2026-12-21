(ns hyperopen.position-risk.replay
  (:require [hyperopen.platform :as platform]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.reminders :as reminders]
            [hyperopen.position-risk.requests :as requests]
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

(defn- ledger! [session trades now]
  (let [from (when (seq trades) (apply min (map :opened-at (vals trades))))
        address (second (:scope @session))]
    (when from
      (swap! session assoc :ledger-at now :ledger nil)
      (-> (requests/funding! address from now)
          (.then #(when (= now (:ledger-at @session)) (swap! session assoc :ledger %)))
          (.catch (fn [_] nil))))))

(defn signature [positions]
  (into {} (map (fn [[coin p]] [coin [(:szi p) (:entryPx p)]])) positions))

(defn refresh! [session positions revision now]
  (let [{:keys [scope restored]} @session
        address (second scope)
        request (random-uuid)
        coins (keys positions)
        pending (remove (or restored #{}) coins)]
    (swap! session
           (fn [state]
             (cond-> (assoc state :request request :attempt now :target revision)
               (not= revision (:revision state)) (assoc :trades {} :paths {} :candles {}))))
    (-> (js/Promise.all
         (into-array (cons (requests/individual-fills! address now)
                           (map #(restore! session scope % request) pending))))
        (.then
         (fn [results]
           (when (and (:active? @session) (= request (:request @session)))
             (let [rows (aget results 0)
                   trades (into {}
                                (keep (fn [[coin position]]
                                        (when-let [t (trade/reconcile scope position rows
                                                                     (get-in @session [:checkpoints coin]))]
                                          [coin t])))
                                positions)]
               (swap! session assoc :trades trades :revision revision :request nil
                      :saved {} :last-window {} :cursor now)
               (ledger! session trades now)))))
        (.catch (fn [_]
                  (when (= request (:request @session))
                    (swap! session assoc :request nil :revision nil)))))))

(defn- request-gaps! [session coin trade marks now]
  (let [bucket (quot now history/minute)]
    (when (not= bucket (get-in @session [:last-window coin]))
      (swap! session assoc-in [:last-window coin] bucket)
      (let [windows (history/windows trade marks now)
            cached (get-in @session [:candles coin])
            wanted (filter (fn [[step end bars]]
                             (let [width (* history/minute (case step :1m 1 :3m 3 :5m 5 15))]
                               (some #(not (contains? cached [step %])) (range (- end (* bars width)) end width))))
                           windows)]
        (doseq [window (take 3 wanted)]
          (let [cursor (:cursor @session)]
            (-> (requests/candles! coin window)
              (.then (fn [data]
                       (when (and (= cursor (:cursor @session))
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
  (let [{:keys [trades marks candles paths ledger-at]} @session
        t (get trades coin)
        samples (get marks coin)
        bucket (quot now history/grid)]
    (when (and t (not= bucket (get-in paths [coin :bucket])))
      (when (> (quot now vol/hour) (quot (or ledger-at 0) vol/hour))
        (ledger! session trades now))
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
