(ns hyperopen.strategies.infrastructure.watcher-test
  "The Strategies watcher only dispatches `[:actions/strategies-tick]`: on its
  interval, when the page becomes visible, once when persisted sleeves load
  and once per dev-clock change. A reinstall never doubles ticks. Platform
  timers, microtasks and the document are fakes."
  (:require [cljs.test :refer-macros [deftest is testing use-fixtures]]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.infrastructure.watcher :as watcher]))

(def ^:private microtasks (atom []))
(def ^:private interval-fn (atom nil))
(def ^:private interval-ms (atom nil))
(def ^:private cleared (atom []))
(def ^:private dispatched (atom []))
(def ^:private originals (atom nil))

(use-fixtures :each
  {:before (fn []
             (reset! originals {:queue platform/queue-microtask! :set-interval platform/set-interval!
                                :clear-interval platform/clear-interval!})
             (reset! microtasks [])
             (reset! interval-fn nil)
             (reset! interval-ms nil)
             (reset! cleared [])
             (reset! dispatched [])
             (set! platform/queue-microtask! (fn [f] (swap! microtasks conj f)))
             (set! platform/set-interval! (fn [f ms] (reset! interval-fn f) (reset! interval-ms ms) :interval))
             (set! platform/clear-interval! (fn [id] (swap! cleared conj id))))
   :after (fn []
            (let [{:keys [queue set-interval clear-interval]} @originals]
              (set! platform/queue-microtask! queue)
              (set! platform/set-interval! set-interval)
              (set! platform/clear-interval! clear-interval)))})

(defn- flush! []
  (loop [n 0]
    (when-let [fs (seq @microtasks)]
      (reset! microtasks [])
      (doseq [f fs] (f))
      (when (< n 20) (recur (inc n))))))

(defn- fake-document [hidden?]
  (let [listeners (atom [])
        doc #js {:hidden hidden?}]
    (set! (.-addEventListener doc) (fn [t f] (swap! listeners conj [t f])))
    (set! (.-removeEventListener doc) (fn [t f] (swap! listeners #(vec (remove #{[t f]} %)))))
    {:doc doc :listeners listeners}))

(defn- fire-visibility! [{:keys [listeners]}]
  (doseq [[t f] @listeners :when (= "visibilitychange" t)] (f)))

(defn- new-store []
  (atom {:strategies {:ui {:persisted? false} :dev {:clock-ms nil} :watcher {:last-tick-ms nil}}}))

(def ^:private tick [:actions/strategies-tick])
(def ^:private load [:actions/strategies-ensure-loaded])

(defn- install! [store doc]
  (watcher/install-strategies-watcher!
   {:store store :document doc :now-ms-fn (constantly 0)
    :dispatch! (fn [_ _ actions] (swap! dispatched into actions))})
  (is (= [load] (take-last 1 @dispatched)) "installing asks for the stored runs, on every route")
  (reset! dispatched []))

(deftest install-writes-the-watcher-state-test
  (let [store (new-store)]
    (install! store (:doc (fake-document false)))
    (is (= {:last-tick-ms nil :installed? true :interval-ms 20000} (get-in @store [:strategies :watcher])))
    (is (= 20000 @interval-ms))
    (is (= [] @dispatched) "installing alone does not tick")))

(deftest a-lifted-hold-ticks-once-test
  (let [store (new-store)]
    (install! store (:doc (fake-document false)))
    (swap! store assoc-in [:strategies :runs "r1"] {:id "r1" :held-step {:step-id :exit}})
    (flush!)
    (is (= [] @dispatched) "holding does not tick")
    (swap! store update-in [:strategies :runs "r1"] dissoc :held-step)
    (flush!)
    (is (= [tick] @dispatched) "a confirmed hold wakes the tick")))

(deftest interval-ticks-visible-or-hidden-test
  (let [store (new-store)
        {:keys [doc]} (fake-document true)]
    (install! store doc)
    (@interval-fn)
    (is (= [tick] @dispatched) "a hidden page still ticks")
    (set! (.-hidden doc) false)
    (@interval-fn)
    (is (= [tick tick] @dispatched))))

(deftest becoming-visible-ticks-at-once-test
  (let [store (new-store)
        {:keys [doc] :as d} (fake-document true)]
    (install! store doc)
    (fire-visibility! d)
    (is (= [] @dispatched) "hiding does not tick")
    (set! (.-hidden doc) false)
    (fire-visibility! d)
    (is (= [tick] @dispatched))))

(deftest persisted-flip-ticks-once-test
  (let [store (new-store)]
    (install! store (:doc (fake-document false)))
    (swap! store assoc-in [:strategies :ui :persisted?] true)
    (swap! store assoc-in [:strategies :ui :selected-sleeve-id] :s1)
    (flush!)
    (is (= [tick] @dispatched))
    (testing "staying persisted does not tick again"
      (swap! store assoc-in [:strategies :ui :settings-open?] true)
      (flush!)
      (is (= [tick] @dispatched)))))

(deftest dev-clock-change-ticks-once-test
  (let [store (new-store)]
    (install! store (:doc (fake-document false)))
    (swap! store assoc-in [:strategies :dev :clock-ms] 1800115200000)
    (flush!)
    (is (= [tick] @dispatched))
    (testing "changes in one task coalesce into one tick"
      (swap! store assoc-in [:strategies :dev :clock-ms] 1800118800000)
      (swap! store assoc-in [:strategies :dev :clock-ms] 1800122400000)
      (flush!)
      (is (= [tick tick] @dispatched)))
    (testing "an unrelated change does not tick"
      (swap! store assoc :other 1)
      (flush!)
      (is (= [tick tick] @dispatched)))))

(deftest reinstall-does-not-double-dispatch-test
  (let [store (new-store)
        a (fake-document false)
        b (fake-document false)]
    (install! store (:doc a))
    (reset! cleared [])
    (install! store (:doc b))
    (is (= [:interval] @cleared) "the previous interval is cleared")
    (is (empty? @(:listeners a)) "the previous visibility listener is removed")
    (fire-visibility! a)
    (fire-visibility! b)
    (is (= [tick] @dispatched))
    (reset! dispatched [])
    (swap! store assoc-in [:strategies :dev :clock-ms] 1)
    (flush!)
    (is (= [tick] @dispatched) "one store watch")
    (reset! dispatched [])
    (@interval-fn)
    (is (= [tick] @dispatched))))
