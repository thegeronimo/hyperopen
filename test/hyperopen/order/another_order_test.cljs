(ns hyperopen.order.another-order-test
  "Somebody who fills in another order while the last one is on its way means it, however
  soon after the answer the button is pressed. A click that follows on the same form does
  not, even when the market has moved the amounts in it meanwhile."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.history.actions :as history-actions]
            [hyperopen.account.requests :as requests]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.state.trading :as trading]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]
            [hyperopen.test-support.trader :as trader]
            [hyperopen.trading.order-form-context-sync :as context-sync]))

(def ^:private funded
  (assoc trader/ready-to-trade
         :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                         :totalMarginUsed "0"}
                                         :withdrawable "1000"
                                         :assetPositions []}}))

(defn- change!
  [{:keys [store]} action & args]
  (apply press/press! store {} action args))

(defn- fill-in!
  "Chooses the kind of order and fills in its fields, given as path and value."
  [t kind & fields]
  (change! t order-actions/select-pro-order-type kind)
  (doseq [[path value] (partition 2 fields)]
    (change! t order-actions/update-order-form path value)))

(defn- price-moves!
  [{:keys [store]}]
  (swap! store #(-> %
                    (assoc-in [:orderbooks "BTC"] {:bids [{:px "119"}] :asks [{:px "121"}]})
                    (assoc-in [:active-market :mark] 120)
                    context-sync/reconcile-active-order-form)))

(defn- sent-orders
  "The orders that were carried out, each with its take profit and stop loss and with the
  leverage that was set before."
  [{:keys [carried-out]}]
  (:orders
   (reduce (fn [{:keys [leverage] :as sent} {:keys [action]}]
             (case (:type action)
               "updateLeverage" (assoc sent :leverage (dissoc action :type))
               "order" (update sent :orders conj
                               (mapv #(assoc (dissoc % :c) :leverage leverage) (:orders action)))
               "twapOrder" (update sent :orders conj [(assoc (:twap action) :leverage leverage)])
               sent))
           {:orders []}
           @carried-out)))

(defn- story!
  "Presses the button of `dialog`, lets `next-one!` change something and presses again a
  tenth of a second after the answer. Resolves to the orders that were carried out."
  [{:keys [dialog fill-in! next-one! state]}]
  (exchange/with-exchange
   {:script [:ok] :state (merge funded state)}
   (fn [{:keys [now] :as exchange*}]
     (let [t (trader/trader exchange*)]
       (trader/open! t dialog "BTC")
       (when fill-in! (fill-in! t))
       (-> (trader/submit! t dialog)
           (.then (fn [_]
                    (is (= 1 (count (sent-orders t))))
                    (swap! now + 100)
                    (next-one! t)
                    (trader/submit! t dialog)))
           (.then (fn [_]
                    (is (nil? (trader/error-of t dialog)))
                    (sent-orders t))))))))

(defn- a-scale!
  [t]
  (fill-in! t :scale [:scale :start] "90" [:scale :end] "80" [:scale :count] "2"))

(defn- all-stories!
  [done stories check]
  (-> (exchange/in-order
       (fn [[title story]]
         (.then (story! story)
                (fn [orders]
                  (testing title
                    (check orders)))))
       stories)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest another-order-goes-out-right-after-the-answer-test
  (async done
    (all-stories!
     done
     {"another price"
      {:dialog :ticket
       :next-one! #(change! % order-actions/update-order-form [:price] "99")}
      "another size"
      {:dialog :ticket
       :next-one! #(change! % order-actions/set-order-size-display "3")}
      "the same number in the other unit"
      {:dialog :ticket
       :fill-in! (fn [t]
                   (change! t order-actions/set-order-size-input-mode :quote)
                   (change! t order-actions/set-order-size-display "20"))
       :next-one! (fn [t]
                    (change! t order-actions/set-order-size-input-mode :base)
                    (change! t order-actions/set-order-size-display "20"))}
      "another share of the account"
      {:dialog :ticket
       :fill-in! #(change! % order-actions/set-order-size-percent 10)
       :next-one! #(change! % order-actions/set-order-size-percent 20)}
      "the same share at a higher leverage"
      {:dialog :ticket
       :fill-in! (fn [t]
                   (change! t order-actions/set-order-ui-leverage 5)
                   (change! t order-actions/set-order-size-percent 10))
       :next-one! #(change! % order-actions/set-order-ui-leverage 10)}
      "isolated instead of cross"
      {:dialog :ticket
       :next-one! #(change! % order-actions/set-order-margin-mode :isolated)}
      "at the market instead of at a price"
      {:dialog :ticket
       :next-one! #(change! % order-actions/select-order-entry-mode :market)}
      "a stop after a limit order"
      {:dialog :ticket
       :next-one! #(fill-in! % :stop-market [:trigger-px] "130")}
      "a stop at another price"
      {:dialog :ticket
       :fill-in! #(fill-in! % :stop-market [:trigger-px] "130")
       :next-one! #(change! % order-actions/update-order-form [:trigger-px] "131")}
      "a take instead of a stop at the same price"
      {:dialog :ticket
       :fill-in! #(fill-in! % :stop-limit [:trigger-px] "130" [:price] "130")
       :next-one! #(fill-in! % :take-limit [:trigger-px] "130" [:price] "130")}
      "a take profit with it"
      {:dialog :ticket
       :next-one! #(change! % order-actions/update-order-form [:tp :trigger] "130")}
      "a stop loss with it"
      {:dialog :ticket
       :next-one! #(change! % order-actions/update-order-form [:sl :trigger] "70")}
      "a scale that ends elsewhere"
      {:dialog :ticket
       :fill-in! a-scale!
       :next-one! #(change! % order-actions/update-order-form [:scale :end] "70")}
      "a scale that starts elsewhere"
      {:dialog :ticket
       :fill-in! a-scale!
       :next-one! #(change! % order-actions/update-order-form [:scale :start] "95")}
      "a scale of more orders"
      {:dialog :ticket
       :fill-in! a-scale!
       :next-one! #(change! % order-actions/update-order-form [:scale :count] "3")}
      "a scale with more at its end"
      {:dialog :ticket
       :fill-in! a-scale!
       :next-one! #(change! % order-actions/update-order-form [:scale :skew] "2")}
      "a longer TWAP"
      {:dialog :ticket
       :fill-in! #(fill-in! % :twap [:twap :minutes] "30")
       :next-one! #(change! % order-actions/update-order-form [:twap :minutes] "45")}
      "for this moment only"
      {:dialog :ticket
       :next-one! #(change! % order-actions/update-order-form [:tif] :ioc)}
      "post only"
      {:dialog :ticket
       :next-one! #(change! % order-actions/update-order-form [:post-only] true)}
      "all of the position after a quarter of it"
      {:dialog :close
       :fill-in! #(change! % history-actions/set-position-reduce-size-percent 25)
       :next-one! #(change! % history-actions/set-position-reduce-size-percent 100)}
      "a close at another price"
      {:dialog :close
       :next-one! #(change! % history-actions/set-position-reduce-popover-field
                            [:limit-price] "12")}
      "a close at the market"
      {:dialog :close
       :next-one! #(change! % history-actions/set-position-reduce-popover-field
                            [:close-type] :market)}}
     (fn [orders]
       (is (= 2 (count (distinct orders))))))))

(deftest clicking-on-is-no-other-order-when-the-price-moves-test
  (async done
    (all-stories!
     done
     (into {}
           (for [[title fill-in!]
                 {"a limit order" nil
                  "a share of the account"
                  #(change! % order-actions/set-order-size-percent 10)
                  "an amount in dollars"
                  (fn [t]
                    (change! t order-actions/set-order-size-input-mode :quote)
                    (change! t order-actions/set-order-size-display "50"))
                  "a market order for a share of the account"
                  (fn [t]
                    (change! t order-actions/select-order-entry-mode :market)
                    (change! t order-actions/set-order-size-percent 10))
                  "a limit order whose price was left open"
                  #(change! % order-actions/update-order-form [:price] "")
                  "a market order in dollars"
                  (fn [t]
                    (change! t order-actions/select-order-entry-mode :market)
                    (change! t order-actions/set-order-size-input-mode :quote)
                    (change! t order-actions/set-order-size-display "50"))}]
             [title {:dialog :ticket :fill-in! fill-in! :next-one! price-moves!}]))
     (fn [orders]
       (is (= 1 (count orders)))))))

(deftest the-form-follows-the-price-by-itself-test
  (let [store (atom funded)
        t {:store store}
        size #(:size (trading/order-form-draft @store))]
    (change! t order-actions/select-order-entry-mode :market)
    (change! t order-actions/set-order-size-percent 10)
    (let [size-before (size)]
      (price-moves! t)
      (is (not= size-before (size))
          "Otherwise the test above proves nothing."))))

(deftest a-row-of-different-orders-goes-out-whole-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok] :state funded}
         (fn [{:keys [now] :as exchange*}]
           (let [t (trader/trader exchange*)
                 prices (map str (range 90 100))]
             (-> (exchange/in-order
                  (fn [price]
                    (swap! now + 400)
                    (change! t order-actions/update-order-form [:price] price)
                    (trader/submit! t :ticket))
                  prices)
                 (.then (fn [_]
                          (is (= prices (map (comp :p first) (sent-orders t))))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest another-order-waits-for-the-answer-and-the-question-like-the-same-one-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok :lost :ok] :state funded}
         (fn [exchange*]
           (let [t (trader/trader exchange*)
                 first-press (trader/submit! t :ticket)]
             (change! t order-actions/update-order-form [:price] "99")
             (trader/submit! t :ticket)
             (is (= requests/under-way-message (trader/error-of t :ticket)))
             (-> first-press
                 (.then (fn [_]
                          (change! t order-actions/update-order-form [:price] "98")
                          (trader/submit! t :ticket)))
                 (.then (fn [_]
                          (is (= requests/unconfirmed-message (trader/error-of t :ticket)))
                          (change! t order-actions/update-order-form [:price] "97")
                          (trader/submit! t :ticket)))
                 (.then (fn [_]
                          (is (= 1 (trader/carried-out t :ticket))
                              "Nobody has read the question that soon.")))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
