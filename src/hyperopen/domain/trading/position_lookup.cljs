(ns hyperopen.domain.trading.position-lookup
  (:require [hyperopen.domain.market.instrument :as instrument]
            [hyperopen.domain.trading.core :as core]
            [clojure.string :as str]))

(defn- normalized-coin-token
  [value]
  (some-> value
          str
          str/trim
          str/upper-case))

(defn- position-entry
  [entry]
  (or (:position entry) entry))

(defn- position-coin-token
  [entry]
  (some-> (or (:coin (position-entry entry))
              (:coin entry))
          normalized-coin-token))

(defn- position-base-token
  [entry]
  (some-> (or (:coin (position-entry entry))
              (:coin entry))
          instrument/base-symbol-from-value
          normalized-coin-token))

(defn- active-coin-candidates
  [active-asset market]
  (->> [active-asset
        (:coin market)
        (:symbol market)]
       (keep normalized-coin-token)
       distinct
       vec))

(defn- active-base-candidates
  [active-asset market]
  (->> [active-asset
        (:coin market)
        (:symbol market)]
       (keep instrument/base-symbol-from-value)
       (keep normalized-coin-token)
       distinct
       vec))

(defn- exact-coin-match?
  [active-asset market entry]
  (let [coin-token (position-coin-token entry)]
    (boolean (and coin-token
                  (some #{coin-token} (active-coin-candidates active-asset market))))))

(defn- base-symbol-match?
  [active-asset market entry]
  (let [base-token (position-base-token entry)]
    (boolean (and base-token
                  (some #{base-token} (active-base-candidates active-asset market))))))

(defn position-matches-active-asset?
  [active-asset market entry]
  (or (exact-coin-match? active-asset market entry)
      (base-symbol-match? active-asset market entry)))

(defn- first-position-matching
  [match? active-asset market positions]
  (some (fn [entry]
          (let [position (position-entry entry)]
            (when (and (map? position)
                       (match? active-asset market position))
              position)))
        positions))

(defn position-for-market
  "The perp position held on the context's market, preferring an exact coin
   match over a base-symbol match. Spot markets hold balances, not positions,
   so a spot market never resolves to a perp position on the same base token."
  [context]
  (let [active-asset (:active-asset context)
        market (or (:market context) {})
        clearinghouse (or (:clearinghouse context) {})
        positions (or (:assetPositions clearinghouse)
                      (get-in clearinghouse [:clearinghouseState :assetPositions]))]
    (when-not (core/spot-market-context? {:market market})
      (or (first-position-matching exact-coin-match? active-asset market positions)
          (first-position-matching base-symbol-match? active-asset market positions)))))
