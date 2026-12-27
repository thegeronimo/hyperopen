(ns hyperopen.runtime.effect-adapters.vol-range-moved-cards-test
  "Whoever tells that a ladder is closed, its card leaves the list, and the time of that
  is noted. Simulator only."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.platform :as platform]
            [hyperopen.platform.locks :as locks]
            [hyperopen.runtime.effect-adapters.vol-range-execution :as vre]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.vol-range.application.grid-store :as grid-store]
            [hyperopen.vol-range.application.lifecycle :as lifecycle]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.infrastructure.executor :as ex]
            [hyperopen.vol-range.infrastructure.executor-place :as place]
            [hyperopen.vol-range.infrastructure.live-ingress :as ingress]
            [hyperopen.vol-range.simulator :as sim]))

(def ^:private told-at-ms 1700000500000)

(defn- with-ladder
  "Runs `f` with a simulator, the ladder placed in it, and a store that shows it."
  [f]
  (let [s (sim/new-sim)
        originals [vre/executor-deps api-state/post-info! platform/now-ms
                   account-context/active-trading-account-address snapshots/current-scope]
        put-back! (fn [[deps post now address scope]]
                    (set! vre/executor-deps deps)
                    (set! api-state/post-info! post)
                    (set! platform/now-ms now)
                    (set! account-context/active-trading-account-address address)
                    (set! snapshots/current-scope scope))]
    (locks/reset-in-tab-state!)
    (-> (place/place! (sim/deps s) {:frozen-plan (sim/frozen-plan s) :frozen-scope sim/scope})
        (.then (fn [{:keys [grid]}] (ex/reconcile! (sim/deps s) grid)))
        (.then (fn [{:keys [grid]}]
                 (put-back! [(fn [_] (sim/deps s))
                             (sim/post-info s)
                             (constantly told-at-ms)
                             (fn [_] (:account-address sim/scope))
                             (fn [_] sim/scope)])
                 (f s grid (atom {:wallet {:address "0xabc"}
                                  :vol-range {:execution {:grids {(:grid-id grid) grid}}}}))))
        (.finally #(put-back! originals)))))

(defn- fill-all!
  [s grid]
  (doseq [{:keys [cloid original-base]} (vals (:legs grid))]
    (sim/fill! s cloid original-base)))

(def ^:private who-tells
  {"the answer to its cancel"
   (fn [_ {:keys [grid-id]} store]
     (vre/vol-range-execute nil store :cancel {:grid-id grid-id}))
   "a refresh"
   (fn [s {:keys [grid-id] :as grid} store]
     (fill-all! s grid)
     (vre/vol-range-execute nil store :refresh {:grid-id grid-id}))
   "the background check"
   (fn [s grid store]
     (fill-all! s grid)
     (vre/vol-range-execute nil store :reconcile-open {}))
   "another tab, through the journal"
   (fn [s grid store]
     (fill-all! s grid)
     (.then (ex/reconcile! (sim/deps s) grid)
            (fn [_] (vre/vol-range-execute nil store :sync {}))))
   "the live fills"
   (fn [s grid store]
     (fill-all! s grid)
     (ingress/observe-user-fills! store (sim/ws-fills-frame s) told-at-ms)
     (js/Promise.resolve nil))})

(deftest whoever-closes-a-ladder-the-move-of-the-cards-is-noted-test
  (async done
    (-> (exchange/in-order
         (fn [[who tells!]]
           (with-ladder
            (fn [s grid store]
              (-> (tells! s grid store)
                  (.then (fn [_]
                           (testing who
                             (is (lifecycle/closed? (get-in @store [:vol-range :execution :grids
                                                                    (:grid-id grid)])))
                             (is (= {:moved-at-ms told-at-ms}
                                    (get-in @store grid-store/moved-cards-path))))))))))
         who-tells)
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-ladder-that-stays-moves-nothing-test
  (async done
    (-> (with-ladder
         (fn [_ grid store]
           (.then (vre/vol-range-execute nil store :refresh {:grid-id (:grid-id grid)})
                  (fn [_]
                    (is (nil? (get-in @store grid-store/moved-cards-path)))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-ladder-found-on-the-exchange-moves-the-cards-test
  (async done
    (-> (with-ladder
         (fn [s _ store]
           (sim/rest-order! s {:side :sell :price "90" :size "5"
                               :cloid "0x484f5652aaaaaaaaaaaaaaaaaaaaaaaa"})
           (.then (vre/vol-range-execute nil store :sync {})
                  (fn [_]
                    (is (= [true nil]
                           (map :recovered? (lifecycle/listed
                                             (vals (get-in @store [:vol-range :execution :grids]))))))
                    (is (= {:moved-at-ms told-at-ms}
                           (get-in @store grid-store/moved-cards-path)))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
