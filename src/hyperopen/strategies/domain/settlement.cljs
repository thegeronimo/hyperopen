(ns hyperopen.strategies.domain.settlement
  "What became of the orders a live run has no answer for. Pure.

  An order can be carried out until its time limit has passed. From then on
  the fills of the account tell what it did: a fill names the client order id
  of its order, and an order without a fill did nothing."
  (:require [hyperopen.strategies.domain.order-records :as order-records]))

(def awaiting-answers-text
  "Some orders were sent without an answer. Waiting until it is certain what they did.")

(def fills-lost-text
  "The account had so many fills since some orders were sent without an answer that the exchange can no longer tell what they did. The exit cannot know which positions are the strategy's, so it closed nothing. Flatten closes every position in the strategy's markets and cancels every working order on the dex.")

(def order-lifetime-ms
  "How long after it was signed the exchange may carry out an order."
  30000)

(def ^:private readable-after-ms
  "How long after its time limit an order's fills can be read for certain."
  5000)

(def ^:private clock-margin-ms
  "How far the clock of this device may be ahead of the exchange's."
  3600000)

(def fills-per-read
  "The most fills the exchange returns for one request."
  2000)

(def fills-kept
  "How many fills of an account, the latest ones, the exchange returns at all."
  10000)

(defn- time-limit [{:keys [expires-after-ms sent-at-ms]}]
  (or expires-after-ms (+ (or sent-at-ms 0) order-lifetime-ms)))

(defn under-way?
  "True while it is not certain what one of the `unsettled` orders did."
  [unsettled now-ms]
  (boolean (some #(<= now-ms (+ (time-limit %) readable-after-ms)) unsettled)))

(defn entry-under-way?
  "True while one of the `unsettled` orders may still open a position."
  [unsettled now-ms]
  (under-way? (filter #(= :entry (:kind %)) unsettled) now-ms))

(defn- window [{:keys [sent-at-ms] :as order}]
  (let [limit (time-limit order)]
    {:start-ms (- (min limit (or sent-at-ms limit)) clock-margin-ms)
     :end-ms (+ limit readable-after-ms)}))

(defn by-window
  "`{{:start-ms :end-ms} orders}`: when the fills of the `unsettled` orders
  must have happened."
  [unsettled]
  (group-by window unsettled))

(defn- total [k fills] (reduce + 0 (map k fills)))

(defn- outcome [fills]
  (let [size (total :size fills)]
    (if (pos? size)
      {:status :filled :filled-size size :avg-px (/ (total :usd fills) size) :oid (:oid (first fills))}
      {:status :rejected :filled-size 0 :error "The exchange shows no fill for this order."})))

(defn records
  "A record for each of the `unsettled` orders, told by the account's `fills`.
  An order of which only the id is known has one when it filled."
  [unsettled fills]
  (let [by-cloid (group-by :cloid fills)]
    (into []
          (keep (fn [{:keys [cloid] :as order}]
                  (let [own (get by-cloid cloid)
                        known (merge (select-keys (first own) [:coin :side]) order)]
                    (when (:coin known)
                      (order-records/order-record known (merge known (outcome own)) nil)))))
          unsettled)))

(defn with-answers
  "`run` with those of `records` that answer an order it has no answer for."
  [run records]
  (order-records/with-records
    run
    (remove #(or (= :unknown (:status %)) (order-records/answered? run (:cloid %))) records)))
