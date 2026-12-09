(ns hyperopen.wallet.address-watcher-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform :as platform]
            [hyperopen.startup.watchers :as startup-watchers]
            [hyperopen.wallet.address-watcher :as watcher]))

(def ^:private address-a
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private address-b
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private address-c
  "0xcccccccccccccccccccccccccccccccccccccccc")

(defn- reset-watcher-state! []
  (reset! @#'hyperopen.wallet.address-watcher/address-watcher-state
          {:handlers []
           :current-address nil
           :watching? false
           :pending-subscription nil
           :ws-connected? false}))

(use-fixtures
  :each
  {:before reset-watcher-state!
   :after reset-watcher-state!})

(def ^:private address-gen
  (gen/elements [nil address-a address-b address-c]))

(def ^:private change-event-gen
  (gen/fmap (fn [address] [:change address]) address-gen))

(def ^:private direct-event-gen
  (gen/frequency [[3 change-event-gen]
                  [1 (gen/return [:connect])]
                  [1 (gen/return [:disconnect])]]))

(def ^:private ws-status-gen
  (gen/elements [:connecting :connected :reconnecting :disconnected]))

(def ^:private runtime-event-gen
  (gen/frequency [[3 change-event-gen]
                  [2 (gen/fmap (fn [status] [:status status]) ws-status-gen)]]))

(defn- recording-handler
  [calls]
  (reify watcher/IAddressChangeHandler
    (on-address-changed [_ old-address new-address]
      (swap! calls conj [old-address new-address]))
    (get-handler-name [_]
      "address-watcher-regression-property-handler")))

(defn- step-verdict
  [{:keys [connected? address dirty?] :as model} event new-calls]
  (let [[kind value] event]
    (case kind
      :change
      (cond
        (= value address)
        [(empty? new-calls) model]

        connected?
        [(= [[address value]] new-calls)
         (assoc model :address value)]

        :else
        [(empty? new-calls)
         (assoc model :address value :dirty? true)])

      :connect
      (if (and (not connected?) dirty?)
        [(and (= 1 (count new-calls))
              (= address (second (first new-calls))))
         (assoc model :connected? true :dirty? false)]
        [(empty? new-calls)
         (assoc model :connected? true)])

      :disconnect
      [(empty? new-calls)
       (assoc model :connected? false)]

      :noop
      [(empty? new-calls) model])))

(defn- replay-events-hold-subscription-laws?
  [events apply-event! connected-event]
  (let [store (atom {:wallet {:address nil}})
        calls (atom [])]
    (reset-watcher-state!)
    (watcher/add-handler! (recording-handler calls))
    (watcher/start-watching! store)
    (try
      (loop [remaining events
             model {:connected? false :address nil :dirty? false}]
        (if-let [event (first remaining)]
          (let [before (count @calls)
                _ (apply-event! store event)
                new-calls (subvec @calls before)
                [ok? next-model] (step-verdict model (connected-event model event) new-calls)]
            (if ok?
              (recur (rest remaining) next-model)
              false))
          true))
      (finally
        (watcher/stop-watching! store)
        (reset-watcher-state!)))))

(defn- apply-direct-event!
  [store [kind value]]
  (case kind
    :change (swap! store assoc-in [:wallet :address] value)
    :connect (watcher/on-websocket-connected!)
    :disconnect (watcher/on-websocket-disconnected!)))

(deftest address-changes-defer-while-socket-down-and-flush-once-on-connect-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [events (gen/vector direct-event-gen 0 30)]
                  (replay-events-hold-subscription-laws?
                   events
                   apply-direct-event!
                   (fn [_model event] event))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- status-event->watcher-event
  [previous-status]
  (fn [_model [kind value :as event]]
    (if (= :status kind)
      (cond
        (= value @previous-status) [:noop]
        (= :connected value) [:connect]
        :else [:disconnect])
      event)))

(defn- runtime-view-replay-holds-subscription-laws?
  [events]
  (let [runtime-view (atom {:connection {:status :disconnected}})
        previous-status (atom :disconnected)
        translate (status-event->watcher-event previous-status)]
    (with-redefs [platform/queue-microtask! (fn [_] nil)]
      (startup-watchers/install-websocket-watchers!
       {:store (atom {})
        :runtime-view runtime-view
        :append-diagnostics-event! (fn [& _] nil)
        :sync-websocket-health! (fn [& _] nil)
        :on-websocket-connected! watcher/on-websocket-connected!
        :on-websocket-disconnected! watcher/on-websocket-disconnected!})
      (try
        (replay-events-hold-subscription-laws?
         events
         (fn [store [kind value]]
           (case kind
             :change (swap! store assoc-in [:wallet :address] value)
             :status (swap! runtime-view assoc-in [:connection :status] value)))
         (fn [model event]
           (let [translated (translate model event)]
             (when (= :status (first event))
               (reset! previous-status (second event)))
             translated)))
        (finally
          (remove-watch runtime-view
                        @#'hyperopen.startup.watchers/websocket-runtime-view-watch-key))))))

(deftest runtime-socket-status-transitions-drive-deferred-address-subscriptions-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [events (gen/vector runtime-event-gen 0 30)]
                  (runtime-view-replay-holds-subscription-laws? events)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
