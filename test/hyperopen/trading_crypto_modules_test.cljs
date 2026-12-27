(ns hyperopen.trading-crypto-modules-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [goog.object :as gobj]
            [shadow.loader :as loader]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.trading-crypto.module]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]))

(defn- loader-thenable
  [value]
  #js {:then (fn [resolve _reject]
               (resolve value))})

(deftest load-trading-crypto-module-handles-loader-thenables-without-finally-test
  (async done
    (trading-crypto-modules/reset-trading-crypto-module-state!)
    (with-redefs [loader/loaded? (constantly false)
                  loader/load (fn [_]
                                (loader-thenable nil))]
      (-> (trading-crypto-modules/load-trading-crypto-module!)
          (.then (fn [resolved]
                   (trading-crypto-modules/reset-trading-crypto-module-state!)
                   (is (map? resolved))
                   (is (fn? (:create-agent-credentials! resolved)))
                   (done)))
          (.catch (fn [err]
                    (trading-crypto-modules/reset-trading-crypto-module-state!)
                    (is false (str "Expected thenable loader result to resolve, got: " err))
                    (done)))))))

(defn- without-the-module!
  "The page as it is before the signing code has arrived. Returns a function that lets it
  arrive."
  []
  (let [module (gobj/getValueByKeys js/goog.global "hyperopen" "trading_crypto" "module")
        create! (gobj/get module "createAgentCredentials")]
    (trading-crypto-modules/reset-trading-crypto-module-state!)
    (gobj/set module "createAgentCredentials" nil)
    #(gobj/set module "createAgentCredentials" create!)))

(deftest a-module-that-does-not-load-says-that-nothing-was-sent-test
  (async done
    (let [loaded? loader/loaded?
          load loader/load
          arrive! (without-the-module!)]
      (set! loader/loaded? (constantly false))
      (-> (exchange/in-order
           (fn [[cause load-module]]
             (set! loader/load load-module)
             (.then (exchange/outcome-of (trading-crypto-modules/load-trading-crypto-module!))
                    (fn [{:keys [answer error]}]
                      (testing cause
                        (is (nil? answer))
                        (is (= trading-crypto-modules/not-loaded-message (some-> error .-message)))
                        (is (= cause (some-> error .-cause .-message)) "the cause is kept for the console")))))
           [["Consecutive load failures (0)" #(js/Promise.reject (js/Error. "Consecutive load failures (0)"))]
            ["thrown" #(throw (js/Error. "thrown"))]
            ["Loaded trading crypto module without exported helpers." #(js/Promise.resolve nil)]])
          (.then (fn [_]
                   (set! loader/load (fn [_] (arrive!) (js/Promise.resolve nil)))
                   (exchange/outcome-of (trading-crypto-modules/load-trading-crypto-module!))))
          (.then (fn [{:keys [answer]}]
                   (is (fn? (:create-agent-credentials! answer)) "the next try loads it")))
          (.finally (fn []
                      (arrive!)
                      (set! loader/loaded? loaded?)
                      (set! loader/load load)
                      (trading-crypto-modules/reset-trading-crypto-module-state!)
                      (done)))))))
