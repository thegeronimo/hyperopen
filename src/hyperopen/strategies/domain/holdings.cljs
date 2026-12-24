(ns hyperopen.strategies.domain.holdings
  "What a live run may still hold, worked out from the records of its orders,
  so that its exit closes what the run opened and leaves everything else on
  the account alone. Pure.

  An entry order without a definite answer counts with its full size, and an
  order that closes counts only with what it certainly filled. The run may
  hold less than this says, never more. An exit first finds out what such
  orders did (see `settlement`), so it works with exact sizes."
  (:require [clojure.string :as str]
            [hyperopen.strategies.domain.sizing :as sizing]))

(defn- finite? [x] (and (number? x) (js/isFinite x)))

(defn- entry? [record] (= :entry (:kind record)))

(defn- signed [{:keys [side]} size] (if (= :sell side) (- size) size))

(defn- filled [{:keys [filled-size]}] (if (finite? filled-size) (max 0 filled-size) 0))

(defn- opened
  "The most an entry order may have opened."
  [{:keys [status size] :as record}]
  (cond
    (contains? #{:rejected :not-sent} status) 0
    (and (= :filled status) (pos? (filled record))) (filled record)
    :else (or size 0)))

(defn unreadable?
  "True when some send attempts of the run cannot be read."
  [run]
  (pos? (or (:unreadable-attempts run) 0)))

(defn- left?
  "False for an order of which it is certain that it never left the page."
  [record]
  (not= :not-sent (:status record)))

(defn entry-sent?
  "True when the run may have sent an entry order: it has a record of one that
  left the page, or some of its attempts cannot be read."
  [run]
  (or (unreadable? run)
      (boolean (some (every-pred entry? left?) (vals (:orders run))))))

(defn remaining
  "`{coin signed-size}` of what the run may still hold, positive long."
  [run]
  (let [records (vals (:orders run))
        by-coin (fn [size-of records]
                  (reduce (fn [acc record] (update acc (:coin record) (fnil + 0) (signed record (size-of record)))) {} records))
        closed (by-coin filled (remove entry? records))]
    (into {}
          (keep (fn [[coin size]]
                  (let [decimals (get-in run [:markets coin :sz-decimals] 8)
                        left (js/Number (.toFixed (+ size (get closed coin 0)) decimals))]
                    (when (pos? (* left size)) [coin left]))))
          (by-coin opened (filter entry? records)))))

(defn may-hold?
  "True when positions the run opened may still be open."
  [run]
  (or (unreadable? run) (boolean (seq (remaining run)))))

(defn flatten-may-close?
  "False when a Flatten of the run finds nothing to do. One that has begun closes
  everything in the run's markets, also when the run's own part is closed."
  [run]
  (or (may-hold? run) (boolean (seq (get-in run [:intents :flatten])))))

(defn- closable?
  "False for a part of a position that is worth less than the smallest order."
  [size position mid]
  (or (= (js/Math.abs size) (js/Math.abs position))
      (not (finite? mid))
      (>= (* (js/Math.abs size) mid) sizing/min-order-value-usd)))

(defn to-close
  "`[{:coin :size :market}]` the run has to close now: in each market at most
  what it may still hold, at most the position the account has, and nothing
  where the position runs the other way."
  [run positions books]
  (into []
        (keep (fn [[coin size]]
                (let [position (get positions coin)]
                  (when (and (finite? position) (pos? (* position size)))
                    (let [part (if (< (js/Math.abs position) (js/Math.abs size)) position size)]
                      (when (closable? part position (get-in books [coin :mid]))
                        {:coin coin :size part :market (get-in run [:markets coin])}))))))
        (remaining run)))

(defn own-orders
  "The orders among the venue's `open-orders` that the run sent."
  [run open-orders]
  (let [orders (or (:orders run) {})
        oids (into #{} (keep #(some-> (:oid %) str)) (vals orders))]
    (filterv #(or (contains? orders (:cloid %)) (contains? oids (str (:oid %)))) open-orders)))

(defn unrecorded
  "Names of the markets where the account holds a position that an entry
  order without a record may have opened. Empty unless attempts of the run
  cannot be read."
  [run positions]
  (if (unreadable? run)
    (into []
          (comp (remove #(contains? (:orders run) (:cloid %)))
                (filter #(pos? (signed % (or (get positions (:coin %)) 0))))
                (map #(last (str/split (:coin %) #":")))
                (distinct))
          (get-in run [:intents :entry]))
    []))
