(ns hyperopen.order.typed-in
  "What the user has filled in for an order. The forms hold more than that: a size that
  follows the market by itself, the price that was worked out for the last market order."
  (:require [clojure.string :as str]
            [hyperopen.state.trading :as trading]))

(defn- typed-size
  [{:keys [size size-display size-input-mode size-input-source size-percent]}]
  (if (= :percent size-input-source)
    [:percent size-percent]
    [size-input-mode (if (str/blank? size-display) size size-display)]))

(defn- in-ticket
  [state]
  (let [{:keys [type price scale] :as form} (trading/order-form-draft state)]
    (cond-> (select-keys form [:type :post-only :tif :trigger-px :twap :tp :sl
                               :ui-leverage :margin-mode])
      true (assoc :size (typed-size form)
                  :scale (select-keys scale [:start :end :count :skew]))
      (trading/limit-like-type? type) (assoc :price price))))

(defn- in-close-dialog
  [state]
  (let [{:keys [open?] :as dialog} (get-in state [:positions-ui :reduce-popover])]
    (when open?
      (select-keys dialog [:close-type :size-percent-input :limit-price]))))

(defn order
  "Two presses with different values here ask for two orders, also about the same asset
  and side."
  [state]
  {:ticket (in-ticket state)
   :close-dialog (in-close-dialog state)})
