(ns hyperopen.asset-selector.markets-cache-order
  "The order the asset selector market cache stores rows in: the selector's
   sort column and direction, ties broken by previous cache order, symbol,
   coin and key. Each market's sort values are read once (`keyed-market`)
   rather than on every comparison of the sort."
  (:require [clojure.string :as str]
            [hyperopen.utils.parse :as parse-utils]))

(defn- parse-sort-number
  [value]
  (let [num (cond
              (number? value) value
              (string? value) (js/parseFloat value)
              :else js/NaN)]
    (if (or (not (number? num))
            (js/isNaN num))
      0
      num)))

(defn- sort-token
  [value]
  (let [text (some-> value str str/trim)]
    (str/lower-case (if (seq text) text ""))))

(defn- primary-sort-value
  [sort-by market]
  (case sort-by
    :name (sort-token (:symbol market))
    :price (parse-sort-number (:mark market))
    :change (parse-sort-number (:change24hPct market))
    :funding (parse-sort-number (:fundingRate market))
    :openInterest (parse-sort-number (:openInterest market))
    :volume (parse-sort-number (:volume24h market))
    (parse-sort-number (:volume24h market))))

(defn- fallback-rank
  [market]
  [(or (parse-utils/parse-int-value (:cache-order market))
       js/Number.MAX_SAFE_INTEGER)
   (sort-token (:symbol market))
   (sort-token (:coin market))
   (sort-token (:key market))])

(defn keyed-market
  "`market` with the values the cache order compares it by."
  [sort-by market]
  {:primary (primary-sort-value sort-by market)
   :fallback (fallback-rank market)
   :market market})

(defn- compare-keyed-markets
  [sort-direction a b]
  (let [primary-cmp (compare (:primary a) (:primary b))
        directional-primary (if (= :desc sort-direction)
                              (- primary-cmp)
                              primary-cmp)]
    (if (zero? directional-primary)
      (compare (:fallback a) (:fallback b))
      directional-primary)))

(defn order-keyed-markets
  "The markets of `keyed-markets` in cache order (a stable sort)."
  [keyed-markets sort-direction]
  (->> keyed-markets
       (sort (fn [a b]
               (neg? (compare-keyed-markets sort-direction a b))))
       (mapv :market)))
