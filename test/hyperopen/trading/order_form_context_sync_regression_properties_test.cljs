(ns hyperopen.trading.order-form-context-sync-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform :as platform]
            [hyperopen.state.trading :as trading]
            [hyperopen.state.trading.test-support :as support]
            [hyperopen.trading.order-form-context-sync :as context-sync]
            [hyperopen.trading.order-form-transitions :as transitions]
            [hyperopen.websocket.market-projection-runtime :as market-runtime]
            [hyperopen.websocket.orderbook :as orderbook]))

(defn- price-text
  [scaled scale-digits]
  (.toFixed (/ scaled (js/Math.pow 10 scale-digits)) scale-digits))

(defn- committed-spot-buy-gen
  [sizing-gen]
  (gen/let [usdc (gen/choose 10 10000)
            sizing sizing-gen
            notional-share (gen/choose 1 100)
            percent (gen/choose 1 100)
            ask-cents (gen/choose 1 100000)
            tick-percent (gen/choose 50 200)
            sz-decimals (gen/choose 0 4)]
    {:usdc usdc
     :sizing sizing
     :notional (max 1 (js/Math.floor (/ (* usdc notional-share) 100)))
     :percent percent
     :ask (price-text ask-cents 2)
     :ticked-ask (price-text (* ask-cents tick-percent) 4)
     :sz-decimals sz-decimals}))

(defn- committed-state
  [{:keys [usdc sizing notional percent ask sz-decimals]}]
  (let [state (support/spot-buy-state {:ask ask :usdc (str usdc) :sz-decimals sz-decimals})
        transition (case sizing
                     :quote (transitions/set-order-size-display state (str notional))
                     :percent (transitions/set-order-size-percent state percent))]
    (support/apply-order-form-transition state transition)))

(defn- insufficient-usdc?
  [state]
  (contains? (support/validation-codes
              (trading/validate-order-form state (trading/order-form-draft state)))
             :spot/insufficient-usdc))

(defn- quote-commitment-preserved?
  [{:keys [sizing notional]} state]
  (or (not= :quote sizing)
      (= (str notional) (:size-display (trading/order-form-draft state)))))

(deftest affordable-quote-spot-buy-stays-affordable-after-best-ask-reprojection-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spot-buy (committed-spot-buy-gen (gen/return :quote))]
                  (let [committed (committed-state spot-buy)
                        ticked (support/set-active-best-ask committed (:ticked-ask spot-buy))
                        reconciled (context-sync/reconcile-active-order-form ticked)]
                    (or (insufficient-usdc? committed)
                        (and (not (insufficient-usdc? reconciled))
                             (quote-commitment-preserved? spot-buy reconciled))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- reset-orderbook-runtime!
  []
  (orderbook/reset-l2-decode-chain!)
  (reset! orderbook/orderbook-state {:subscriptions {}
                                     :l2-subscriptions {}
                                     :l2-sides {}
                                     :books {}})
  (market-runtime/reset-market-projection-runtime!))

(defn- deliver-l2book-tick!
  [store ask]
  (let [scheduled (atom nil)]
    (reset-orderbook-runtime!)
    (try
      (with-redefs [platform/request-animation-frame! (fn [f]
                                                        (reset! scheduled f)
                                                        :raf-id)]
        ((orderbook/create-orderbook-data-handler store)
         {:channel "l2Book"
          :data {:coin "PURR"
                 :levels [[{:px "0.0001" :sz "1000"}]
                          [{:px ask :sz "1000"}]]
                 :time 2}})
        (when-let [frame @scheduled]
          (frame 16)))
      (finally
        (reset-orderbook-runtime!)))
    @store))

(deftest l2book-tick-on-active-spot-market-keeps-committed-buy-affordable-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spot-buy (committed-spot-buy-gen (gen/return :quote))]
                  (let [committed (committed-state spot-buy)
                        after-tick (deliver-l2book-tick! (atom committed) (:ticked-ask spot-buy))]
                    (or (insufficient-usdc? committed)
                        (and (= (:ticked-ask spot-buy)
                                (get-in after-tick [:orderbooks "PURR" :asks 0 :px]))
                             (not (insufficient-usdc? after-tick))
                             (quote-commitment-preserved? spot-buy after-tick))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest reconcile-active-order-form-is-idempotent-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spot-buy (committed-spot-buy-gen (gen/elements [:quote :percent]))]
                  (let [ticked (support/set-active-best-ask (committed-state spot-buy)
                                                            (:ticked-ask spot-buy))
                        once (context-sync/reconcile-active-order-form ticked)]
                    (identical? once (context-sync/reconcile-active-order-form once)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
