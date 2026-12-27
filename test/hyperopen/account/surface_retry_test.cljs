(ns hyperopen.account.surface-retry-test
  (:require [cljs.test :refer-macros [deftest is testing use-fixtures]]
            [goog.object :as gobj]
            [hyperopen.account.surface-retry :as surface-retry]
            [hyperopen.platform :as platform]))

(use-fixtures :each
  {:before surface-retry/cancel-all!
   :after surface-retry/cancel-all!})

(defn- with-timers
  "Calls `f` with the running timers by id, each as `[delay-ms callback]`."
  [f]
  (let [timers (atom (sorted-map))
        next-id (atom 0)]
    (with-redefs [platform/set-timeout! (fn [callback delay-ms]
                                          (let [id (swap! next-id inc)]
                                            (swap! timers assoc id [delay-ms callback])
                                            id))
                  platform/clear-timeout! (fn [id] (swap! timers dissoc id))]
      (f timers))))

(defn- run-timer!
  [timers]
  (let [[id [_ callback]] (first @timers)]
    (swap! timers dissoc id)
    (callback)))

(defn- delays
  [timers]
  (mapv first (vals @timers)))

(deftest the-wait-grows-up-to-two-minutes-test
  (with-timers
    (fn [timers]
      (doseq [failures (range 1 7)]
        (surface-retry/schedule! [:surface failures] failures (fn [] nil)))
      (is (= [5000 15000 30000 60000 120000 120000] (delays timers))))))

(deftest each-surface-has-one-timer-test
  (with-timers
    (fn [timers]
      (let [asked (atom [])]
        (surface-retry/schedule! :spot 1 #(swap! asked conj :first))
        (surface-retry/schedule! :fees 1 #(swap! asked conj :fees))
        (surface-retry/schedule! :spot 2 #(swap! asked conj :second))
        (is (= [5000 15000] (delays timers)))
        (run-timer! timers)
        (run-timer! timers)
        (is (= [:fees :second] @asked))
        (is (= [] (delays timers)))
        (surface-retry/schedule! :spot 3 #(swap! asked conj :third))
        (surface-retry/schedule! :fees 3 #(swap! asked conj :third))
        (surface-retry/cancel-all!)
        (is (= [] (delays timers)))))))

(defn- with-page-visibility
  [visibility f]
  (let [before (gobj/get js/globalThis "document")]
    (gobj/set js/globalThis "document" #js {:visibilityState visibility})
    (try
      (f)
      (finally
        (if (undefined? before)
          (gobj/remove js/globalThis "document")
          (gobj/set js/globalThis "document" before))))))

(deftest a-hidden-page-asks-for-nothing-until-it-is-shown-test
  (with-timers
    (fn [timers]
      (let [asked (atom 0)]
        (surface-retry/schedule! :spot 2 #(swap! asked inc))
        (testing "hidden"
          (with-page-visibility "hidden" #(run-timer! timers))
          (is (= 0 @asked))
          (is (= [15000] (delays timers))))
        (testing "shown"
          (with-page-visibility "visible" #(run-timer! timers))
          (is (= 1 @asked))
          (is (= [] (delays timers))))))))
