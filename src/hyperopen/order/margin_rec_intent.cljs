(ns hyperopen.order.margin-rec-intent
  "Notes that a position is to be topped up once the order that opens or grows it has
  filled."
  (:require [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.trading-settings :as trading-settings]))

(defn- parse-order-num
  [value]
  (let [n (cond
            (number? value) value
            (string? value) (js/parseFloat value)
            :else js/NaN)]
    (when (and (number? n) (js/isFinite n) (pos? n))
      n)))

(defn intent-save
  "When auto top-up is enabled and this is a single risk-increasing isolated
  perp order, record a one-shot intent keyed by the position; the background
  intent pass tops the filled position up to the modeled recommendation.
  Returns a projection effect or nil."
  [state form request]
  (when (and (trading-settings/margin-rec-auto-topup? state)
             (= :isolated (:margin-mode form))
             (= "order" (get-in request [:action :type])))
    (let [orders (get-in request [:action :orders])
          order (first orders)
          coin (get-in state [:active-market :coin])
          size (parse-order-num (:s order))]
      (when (and (= 1 (count orders))
                 (string? coin)
                 (seq coin)
                 size
                 (not (true? (:r order))))
        (let [position-key (margin-rec-state/position-key-for-coin coin)
              current-szi (or (some #(when (= position-key (:position-key %))
                                       (:szi %))
                                    (margin-rec-state/isolated-positions state))
                              0)
              expected (+ current-szi (if (true? (:b order)) size (- size)))
              expected-size (js/Math.abs expected)
              price (parse-order-num (:p order))
              order-notional (when price (* size price))]
          (when (> expected-size (js/Math.abs current-szi))
            (let [intent (margin-rec-state/make-intent-draft
                          {:position-key position-key
                           :coin coin
                           :dex (margin-rec-state/dex-for-coin coin)
                           :size-before (margin-rec-state/size-before state coin)
                           :expected-size expected-size
                           :target-equity nil
                           :max-add order-notional
                           :source :trade})]
              [:effects/save
               margin-rec-state/intents-path
               (assoc (get-in state margin-rec-state/intents-path)
                      position-key
                      (account-requests/for-this-account state intent))])))))))
