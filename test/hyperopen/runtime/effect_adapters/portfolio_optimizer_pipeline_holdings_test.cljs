(ns hyperopen.runtime.effect-adapters.portfolio-optimizer-pipeline-holdings-test
  "A run started while the shown account is still on its way. Its orders are sized
  from what that account is worth and holds."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-pipeline :as pipeline]
            [hyperopen.startup.runtime.account-state :as account-state]
            [hyperopen.test-support.async :as async-support]))

(def ^:private wallet "0x1111111111111111111111111111111111111111")
(def ^:private other-wallet "0x2222222222222222222222222222222222222222")

(def ^:private bitcoin {:instrument-id "perp:BTC" :market-type :perp :coin "BTC"})
(def ^:private venue-perp {:instrument-id "perp:xyz:CRCL" :market-type :perp :coin "xyz:CRCL"})

(def ^:private prices [{:time 1000 :close "100"} {:time 2000 :close "110"}])

(def ^:private setup
  {:portfolio {:optimizer
               {:draft {:id "draft-1"
                        :universe [bitcoin]
                        :objective {:kind :minimum-variance}
                        :return-model {:kind :historical-mean}
                        :risk-model {:kind :diagonal-shrink}
                        :constraints {:long-only? true :max-asset-weight 1.0}}
                :history-data {:candle-history-by-coin {"BTC" prices "xyz:CRCL" prices}
                               :funding-history-by-coin {}
                               :loaded-at-ms 2100}
                :runtime {:as-of-ms 3000 :stale-after-ms 60000}}}})

(def ^:private arrived
  (arrived-holdings/with-arrived-holdings
   (merge setup
          {:wallet {:address wallet}}
          arrived-holdings/with-spot-tokens)))

(def ^:private known
  "What the orders are sized from."
  (juxt :address
        #(get-in % [:capital :nav-usdc])
        #(into {} (map (juxt key (comp :weight val))) (:by-instrument %))))

(defn- known-of
  [state]
  (known (current-portfolio/current-portfolio-snapshot state)))

(defn- calculate!
  "Runs the pipeline on `store`. Resolves with what the worker was asked to
  calculate from, one entry for each request."
  [store env]
  (let [requests (atom [])]
    (-> (pipeline/run-portfolio-optimizer-pipeline-effect
         (merge {:now-ms (constantly 1000)
                 :next-run-id (constantly "run-1")
                 :holdings-poll-ms 1
                 :load-history! (fn [_store _opts] (js/Promise.resolve nil))
                 :request-run! #(swap! requests conj (known (get-in % [:request :current-portfolio])))}
                env)
         nil
         store)
        (.then (fn [_] @requests)))))

(defn- progress
  [store]
  (let [{:keys [status error]} (get-in @store contracts/optimization-progress-path)]
    [status (:message error)]))

(def ^:private still-loading
  [:failed "Holdings are still loading for this account."])

(defn- all-of
  "Runs `check!`, which returns a promise, for every one of `xs`."
  [xs check!]
  (js/Promise.all (into-array (map check! xs))))

(defn- finish
  "A run that goes on for ever fails its test instead of keeping the others waiting."
  [promise done]
  (-> (js/Promise.race
       #js [promise
            (js/Promise. (fn [_ reject]
                           (js/setTimeout #(reject (js/Error. "The run never ended.")) 5000)))])
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-run-is-worked-out-from-all-holdings-whichever-part-comes-last-test
  (async done
    (finish
     (all-of arrived-holdings/awaited-parts-with-spot-tokens
             (fn [part]
               (let [store (atom (arrived-holdings/without-part arrived part))]
                 (js/setTimeout #(arrived-holdings/arrives! store arrived part) 10)
                 (.then (calculate! store {})
                        (fn [requests]
                          (testing part
                            (is (= [(known-of arrived)] requests))))))))
     done)))

(deftest a-run-says-so-when-its-orders-would-be-wrong-test
  (async done
    (finish
     (all-of [[[:account-type] [bitcoin]]
              [[:spot-balances] [bitcoin]]
              [[:base-perps] [bitcoin]]
              [[:market-list] [bitcoin]]
              [[:venue] [bitcoin venue-perp]]
              [[:venue-list :venue] [bitcoin venue-perp]]]
             (fn [[parts universe]]
               (let [store (atom (reduce arrived-holdings/without-part
                                         (assoc-in arrived contracts/draft-universe-path universe)
                                         parts))]
                 (.then (calculate! store {:holdings-wait-ms 5})
                        (fn [requests]
                          (testing parts
                            (is (= [] requests))
                            (is (= still-loading (progress store)))))))))
     done)))

(deftest a-run-goes-on-without-a-venue-that-holds-no-asset-of-the-draft-test
  (async done
    (let [store (atom (arrived-holdings/without-part arrived :venue))
          incomplete (known-of @store)]
      (finish
       (.then (calculate! store {:holdings-wait-ms 5})
              (fn [requests]
                (is (= [incomplete] requests))))
       done))))

(deftest a-run-is-worked-out-for-the-account-that-took-over-meanwhile-test
  (async done
    (let [store (atom (assoc-in arrived (conj contracts/history-data-path :candle-history-by-coin) {}))
          other (arrived-holdings/with-arrived-holdings
                 (assoc-in setup [:wallet :address] other-wallet))
          other-account-shown! (fn [store _opts]
                                 (swap! store
                                        #(-> (account-state/reset-account-surface-state %)
                                             (assoc-in [:wallet :address] other-wallet)
                                             (assoc-in contracts/history-data-path
                                                       (get-in setup contracts/history-data-path))))
                                 (js/setTimeout
                                  (fn []
                                    (doseq [part arrived-holdings/awaited-parts]
                                      (arrived-holdings/arrives! store other part)))
                                  10)
                                 (js/Promise.resolve nil))]
      (finish
       (.then (calculate! store {:load-history! other-account-shown!})
              (fn [requests]
                (is (= [(known-of other)] requests))))
       done))))

(deftest a-run-does-not-wait-for-ever-for-histories-asked-for-before-test
  (async done
    (let [store (atom (-> arrived
                          (assoc-in contracts/history-load-state-status-path :loading)
                          (assoc-in contracts/history-prefetch-active-instrument-id-path
                                    "perp:BTC")))]
      (finish
       (.then (calculate! store {:history-idle-poll-ms 1 :history-idle-timeout-ms 5})
              (fn [requests]
                (is (= [] requests))
                (is (= [:failed "Timed out waiting for optimizer history prefetch to settle."]
                       (progress store)))))
       done))))

(deftest a-run-that-was-given-up-while-it-waited-asks-for-nothing-test
  (async done
    (let [store (atom (arrived-holdings/without-part arrived :spot-balances))]
      (js/setTimeout #(swap! store assoc-in contracts/optimization-progress-path {:status :idle}) 5)
      (finish
       (.then (calculate! store {:holdings-wait-ms 2000})
              (fn [requests]
                (is (= [] requests))
                (is (= [:idle nil] (progress store)))))
       done))))
