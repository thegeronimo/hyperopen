(ns hyperopen.position-risk.hip3
  (:require [clojure.string :as str]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]))

(defn position-coin [coin dex]
  (let [id (vol/market-coin coin {:market-type :perp :dex dex})]
    (when (and id (str/includes? id ":")) id)))

(defn positions [base by-venue]
  (into {}
        (for [[dex snapshot] (cons [nil base] by-venue)
              {:keys [position]} (:assetPositions snapshot)
              :let [id (position-coin (:coin position) dex)
                    q (trade/decimal (:szi position))]
              :when (and id q (not (zero? q)))]
          [id {:position position :dex dex :q q :at (:time snapshot)}])))

(defn position-map [state]
  (let [rows (positions (get-in state [:webdata2 :clearinghouseState]) (:perp-dex-clearinghouse state))]
    (into {} (map (fn [[coin {:keys [dex position at]}]]
                    (let [market (get-in state [:asset-selector :market-by-key (str "perp:" coin)])]
                      [coin (assoc position :coin coin :venue dex :snapshot-at at
                                   :szDecimals (:szDecimals market)
                                   :quote (or (:quote market) (:quote position) "quote units"))]))) rows)))

(defn snapshot-mark [position]
  (let [size (trade/decimal (:szi position))
        value (trade/decimal (:positionValue position))]
    (or (trade/decimal (:markPx position))
        (when (and value size (not (zero? size))) (/ value (abs size))))))

(defn live-mark [position [received price] now connected?]
  (when connected?
    (cond
      (and (history/fresh? now received) (pos? price)) price
      (history/fresh? now (:snapshot-at position))
      (let [v (snapshot-mark position)] (when (pos? v) v)))))
