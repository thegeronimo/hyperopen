(ns hyperopen.websocket.application.runtime.subscriptions
  (:require [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.health :as health]
            [hyperopen.websocket.orderbook-l2 :as l2]))

(defn refresh-expected-traffic
  [state]
  (assoc-in state
            [:transport :expected-traffic?]
            (health/transport-expected-traffic? (:streams state))))

(defn- baseline-stream-entry
  [state subscription]
  (let [topic (:type subscription)]
    {:descriptor subscription
     :topic topic
     :group (model/topic->group topic)
     :stale-threshold-ms (health/stream-stale-threshold-ms (:config state) topic)
     :status :idle
     :status-pending-status nil
     :status-pending-count 0
     :last-seq nil
     :seq-gap-detected? false
     :seq-gap-count 0
     :last-gap nil}))

(defn- mark-subscribe
  [state subscription subscribed-at-ms]
  (let [sub-key (model/subscription-key subscription)
        existing (get-in state [:streams sub-key] {})
        next-stream (merge existing
                           (baseline-stream-entry state subscription)
                           {:subscribed? true
                            :subscribed-at-ms subscribed-at-ms
                            :rejected-at-ms nil
                            :first-payload-at-ms nil
                            :last-payload-at-ms nil
                            :first-effective-payload-at-ms nil
                            :last-effective-payload-at-ms nil
                            :message-count 0
                            :status :idle
                            :status-pending-status nil
                            :status-pending-count 0
                            :last-seq nil
                            :seq-gap-detected? false
                            :seq-gap-count 0
                            :last-gap nil})]
    (assoc-in state [:streams sub-key] next-stream)))

(defn- mark-unsubscribe
  [state subscription]
  (let [sub-key (model/subscription-key subscription)
        existing (get-in state [:streams sub-key] {})
        next-stream (merge existing
                           (baseline-stream-entry state subscription)
                           {:subscribed? false
                            :subscribed-at-ms nil
                            :rejected-at-ms nil
                            :first-payload-at-ms nil
                            :last-effective-payload-at-ms nil
                            :first-effective-payload-at-ms nil
                            :status :idle
                            :status-pending-status nil
                            :status-pending-count 0
                            :last-seq nil
                            :seq-gap-detected? false
                            :seq-gap-count 0
                            :last-gap nil})]
    (assoc-in state [:streams sub-key] next-stream)))

(defn apply-stream-intent
  [state data at-ms]
  (let [method (model/normalize-method (:method data))
        subscription (:subscription data)]
    (if (map? subscription)
      (case method
        "subscribe" (mark-subscribe state subscription at-ms)
        "unsubscribe" (mark-unsubscribe state subscription)
        state)
      state)))

(defn replay-subscriptions-as-active
  [state at-ms]
  (reduce (fn [acc subscription]
            (mark-subscribe acc subscription at-ms))
          state
          (vals (:desired-subscriptions state))))

(defn- received-after-subscription?
  [stream recv-at-ms]
  (or (nil? (:subscribed-at-ms stream))
      (>= recv-at-ms (:subscribed-at-ms stream))))

(defn- accept-stream-payload?
  [stream recv-at-ms]
  (or (not (contains? #{"l2" "l2Book"} (:topic stream)))
      (received-after-subscription? stream recv-at-ms)))

(def ^:private exchange-receipt-skew-ms 1000)

(defn- bounded-exchange-at-ms
  [recv-at-ms exchange-at-ms]
  (cond
    (not (number? exchange-at-ms)) recv-at-ms
    (> exchange-at-ms recv-at-ms) recv-at-ms
    (<= (- recv-at-ms exchange-at-ms) exchange-receipt-skew-ms) recv-at-ms
    :else exchange-at-ms))

(defn- update-effective-payload
  [stream recv-at-ms exchange-at-ms]
  (let [effective-at-ms (bounded-exchange-at-ms recv-at-ms exchange-at-ms)]
    (assoc stream
           :first-effective-payload-at-ms
           (or (:first-effective-payload-at-ms stream) recv-at-ms)
           :last-effective-payload-at-ms
           (max (or (:last-effective-payload-at-ms stream) effective-at-ms)
                effective-at-ms))))

(defn- compatible-book-payload?
  "Whether a message counts toward its stream's freshness. A book that is not
   parsed yet does: its levels are checked before it is applied."
  [stream envelope]
  (or (not= "l2Book" (:topic stream))
      (not (contains? (:payload envelope) :data))
      (l2/grouped-levels-compatible?
       (get-in stream [:descriptor :nSigFigs])
       (get-in envelope [:payload :data :levels]))))

(defn- update-stream-payload
  [stream recv-at-ms exchange-at-ms compatible?]
  (if (and (map? stream) (:subscribed? stream))
    (let [stream* (cond-> (update stream :message-count (fnil inc 0))
                    compatible?
                    (assoc :first-payload-at-ms (or (:first-payload-at-ms stream) recv-at-ms)
                           :last-payload-at-ms recv-at-ms))]
      (if (and compatible? (= "l2Book" (:topic stream)))
        (update-effective-payload stream* recv-at-ms exchange-at-ms)
        stream*))
    stream))

(defn- update-stream-seq
  [stream seq-value recv-at-ms]
  (if (and (map? stream)
           (:subscribed? stream)
           (number? seq-value))
    (let [last-seq (:last-seq stream)
          gap? (and (number? last-seq)
                    (> seq-value (inc last-seq)))
          next-last-seq (if (number? last-seq)
                          (max last-seq seq-value)
                          seq-value)]
      (cond-> (assoc stream :last-seq next-last-seq)
        gap?
        (-> (assoc :seq-gap-detected? true
                   :last-gap {:expected (inc last-seq)
                              :actual seq-value
                              :at-ms recv-at-ms})
            (update :seq-gap-count (fnil inc 0)))))
    stream))

(defn record-stream-payload
  [state envelope recv-at-ms]
  (let [stream-keys (health/match-stream-keys (:streams state) envelope)
        seq-value (get-in envelope [:payload :seq])
        exchange-at-ms (get-in envelope [:payload :data :time])]
    (reduce (fn [acc sub-key]
              (if (contains? (:streams acc) sub-key)
                (update-in acc
                           [:streams sub-key]
                           (fn [stream]
                             (if (accept-stream-payload? stream recv-at-ms)
                               (let [compatible? (compatible-book-payload? stream envelope)
                                     next-stream (update-stream-payload stream
                                                                         recv-at-ms
                                                                         exchange-at-ms
                                                                         compatible?)]
                                 (if compatible?
                                   (update-stream-seq next-stream seq-value recv-at-ms)
                                   next-stream))
                               stream)))
                acc))
            state
            stream-keys)))

(defn- active-fast-l2?
  [stream s recv-at-ms]
  (and (:subscribed? stream)
       (= "l2" (:topic stream))
       (= s (get-in stream [:descriptor :s]))
       (received-after-subscription? stream recv-at-ms)))

(defn- active-matching-book?
  [stream s recv-at-ms]
  (and (:subscribed? stream)
       (= "l2Book" (:topic stream))
       (= s (get-in stream [:descriptor :nSigFigs]))
       (received-after-subscription? stream recv-at-ms)))

(defn record-l2-book-applied
  [state {:keys [coin exchange-at-ms recv-at-ms socket-id s]}]
  (let [fast-l2-key (model/subscription-key {:type "l2" :c coin})
        book-key (model/subscription-key {:type "l2Book" :coin coin})
        fast-l2 (get-in state [:streams fast-l2-key])
        book (get-in state [:streams book-key])]
    (if (and (string? coin)
             (number? recv-at-ms)
             (some? socket-id)
             (= socket-id (:active-socket-id state))
             (active-fast-l2? fast-l2 s recv-at-ms)
             (active-matching-book? book s recv-at-ms))
      (update-in state [:streams book-key]
                 (fn [stream]
                   (update-effective-payload stream recv-at-ms exchange-at-ms)))
      state)))
