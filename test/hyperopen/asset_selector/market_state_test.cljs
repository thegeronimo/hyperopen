(ns hyperopen.asset-selector.market-state-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.asset-selector.market-state :as market-state]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.asset-selector.outcome-fixtures :as outcome-fixtures]
            [hyperopen.outcomes.test-support.fixture :as ladder-fixture]))

(def ^:private spot-meta
  {:tokens [{:index 0 :name "USDC" :szDecimals 8}
            {:index 1 :name "PURR" :szDecimals 0}
            {:index 2 :name "HYPE" :szDecimals 2}]
   :universe [{:name "PURR/USDC" :index 0 :tokens [1 0]}
              {:name "@107" :index 1 :tokens [2 0]}
              {:name "@999" :index 9 :tokens [2 0]}]})

(def ^:private outcome-meta
  {:outcomes (vec (concat (:outcomes outcome-fixtures/live-outcome-meta)
                          (:outcomes ladder-fixture/outcome-meta)))
   :questions (vec (concat (:questions outcome-fixtures/live-outcome-meta)
                           (:questions ladder-fixture/outcome-meta)))})

(def ^:private spot-asset-ctxs
  (vec (concat [{:coin "PURR/USDC" :markPx "0.5" :prevDayPx "0.4" :dayNtlVlm "100"}
                {:coin "@107" :markPx "10" :prevDayPx "9" :dayNtlVlm "250"}]
               outcome-fixtures/live-outcome-ctxs
               ladder-fixture/asset-ctxs)))

(def ^:private perp-results
  [[{:universe [{:name "BTC" :maxLeverage 40 :szDecimals 5}
                {:name "ETH" :maxLeverage 25 :szDecimals 4}]
     :collateralToken 0}
    [{:markPx "100" :prevDayPx "90" :dayNtlVlm "1000" :openInterest "2" :funding "0.0001"}
     {:markPx "200" :prevDayPx "100" :dayNtlVlm "500" :openInterest "6" :funding "-0.0002"}]]
   [{:universe [{:name "xyz:GOLD" :maxLeverage 20 :szDecimals 2}]
     :collateralToken 0}
    [{:markPx "4000" :prevDayPx "3900" :dayNtlVlm "9000" :openInterest "300" :funding "0.00001"}]]])

(defn- build-at-once
  [active-asset]
  (market-state/build-market-state (constantly 42)
                                   active-asset
                                   :full
                                   ["xyz"]
                                   spot-meta
                                   spot-asset-ctxs
                                   perp-results
                                   outcome-meta))

(defn- yield-after-every-unit
  [yields]
  {:yield! (fn []
             (swap! yields inc)
             (js/Promise.resolve nil))
   :now-ms (let [clock (atom 0)]
             (fn [] (swap! clock inc)))
   :budget-ms 0})

(deftest build-market-state-composes-perp-spot-and-outcome-builders-test
  (let [state (build-at-once "ETH")
        outcome-markets (markets/build-outcome-markets outcome-meta spot-asset-ctxs)
        expected-markets (vec (concat (markets/build-perp-markets (ffirst perp-results)
                                                                  (second (first perp-results))
                                                                  {0 "USDC"}
                                                                  :dex nil
                                                                  :perp-dex-index 0)
                                      (markets/build-perp-markets (first (second perp-results))
                                                                  (second (second perp-results))
                                                                  {0 "USDC"}
                                                                  :dex "xyz"
                                                                  :perp-dex-index 1)
                                      (markets/build-spot-markets spot-meta spot-asset-ctxs)
                                      outcome-markets))]
    (is (seq outcome-markets))
    (is (some #(= :ladder (:outcome-kind %)) outcome-markets))
    (is (some #(= :question (:outcome-kind %)) outcome-markets))
    (is (= expected-markets (:markets state)))
    (is (= (into {} (map (juxt :key identity)) expected-markets)
           (:market-by-key state)))
    (is (= (into {} (map-indexed (fn [idx market] [(:key market) idx])) expected-markets)
           (:market-index-by-key state)))
    (is (= "perp:ETH" (get-in state [:active-market :key])))
    (is (= 42 (:loaded-at-ms state)))))

(deftest build-market-state!-across-tasks-equals-build-at-once-test
  (async done
    (let [yields (atom 0)]
      (-> (market-state/build-market-state! (yield-after-every-unit yields)
                                            (constantly 42)
                                            "ETH"
                                            :full
                                            ["xyz"]
                                            spot-meta
                                            spot-asset-ctxs
                                            perp-results
                                            outcome-meta)
          (.then (fn [state]
                   (is (= (build-at-once "ETH") state))
                   (is (< 20 @yields))
                   (done)))
          (.catch (fn [error]
                    (is false (str "Unexpected error: " error))
                    (done)))))))

(deftest build-market-state-bootstrap-builds-only-the-default-dex-test
  (let [state (market-state/build-market-state (constantly 7)
                                               nil
                                               :bootstrap
                                               []
                                               {}
                                               nil
                                               (take 1 perp-results)
                                               {:outcomes [] :questions []})]
    (is (= ["perp:BTC" "perp:ETH"] (mapv :key (:markets state))))
    (is (nil? (:active-market state)))
    (is (= 7 (:loaded-at-ms state)))))
