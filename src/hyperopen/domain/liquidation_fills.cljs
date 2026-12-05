(ns hyperopen.domain.liquidation-fills
  "Whose position a Hyperliquid liquidation fill closed.

  Hyperliquid attaches the same `liquidation` payload
  `{:liquidatedUser :markPx :method}` to both sides of a liquidation: the
  liquidated account's closing fills and the fills of every counterparty whose
  resting order absorbed that position. Only `liquidatedUser` says which side
  the viewed account was on, so a payload alone never means the viewed account
  was liquidated."
  (:require [clojure.string :as str]))

(defn- normalized-address
  [value]
  (some-> value str str/trim str/lower-case not-empty))

(defn liquidation-fill?
  "True when `fill` carries Hyperliquid's liquidation payload, on either side."
  [fill]
  (and (map? fill)
       (map? (:liquidation fill))))

(defn liquidated-user
  "The lower-cased address of the account the liquidation closed, or nil."
  [fill]
  (when (liquidation-fill? fill)
    (normalized-address (get-in fill [:liquidation :liquidatedUser]))))

(defn own-liquidation-fill?
  "True when `fill` closed `account-address`'s own position in a liquidation.

  Without a known account, a payload that names a liquidated user counts as
  the viewer's own only on the taking side: a market liquidation sends the
  liquidated position as the taker, so a maker fill is always a counterparty.
  A payload that names no liquidated user is taken as the viewer's own."
  [fill account-address]
  (boolean
   (when (liquidation-fill? fill)
     (let [liquidated (liquidated-user fill)
           account (normalized-address account-address)]
       (cond
         (and liquidated account) (= liquidated account)
         liquidated (not (false? (:crossed fill)))
         :else true)))))

(defn own-liquidation-row?
  "True when a raw fill row liquidated `account-address`'s own position: a
  `Liquidated ...` dir, or a liquidation payload naming that account."
  [row account-address]
  (boolean
   (and (map? row)
        (or (own-liquidation-fill? row account-address)
            (some-> (:dir row) str str/lower-case (str/includes? "liquidat"))))))
