(ns hyperopen.api.projections.orders-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.api.projections.orders :as orders]
            [hyperopen.startup.runtime.account-state :as account-state]
            [hyperopen.websocket.user-runtime.handlers :as handlers]))

(def ^:private address
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private open-order-row-gen
  (gen/let [coin (gen/elements ["BTC" "ETH" "SOL" "xyz:NVDA"])
            oid (gen/choose 1 1000)]
    {:coin coin :oid oid}))

(def ^:private open-order-rows-gen
  (gen/vector open-order-row-gen 0 4))

(def ^:private dex-gen
  (gen/elements [nil "" "xyz" "vault"]))

(def ^:private orders-slice-gen
  (gen/hash-map :open-orders-hydrated? (gen/elements [nil false true])
                :open-orders (gen/one-of [(gen/return []) open-order-rows-gen])
                :open-orders-snapshot (gen/one-of [(gen/return []) open-order-rows-gen])
                :open-orders-snapshot-by-dex (gen/one-of [(gen/return {})
                                                          (gen/map (gen/elements ["xyz" "vault"])
                                                                   open-order-rows-gen
                                                                   {:max-elements 2})])
                :fills (gen/return [])))

(defn- named-dex?
  [dex]
  (and (some? dex) (not= "" dex)))

(defn- snapshot-path
  [dex]
  (if (named-dex? dex)
    [:orders :open-orders-snapshot-by-dex dex]
    [:orders :open-orders-snapshot]))

(defn- other-snapshot-path
  [dex]
  (if (named-dex? dex)
    [:orders :open-orders-snapshot]
    [:orders :open-orders-snapshot-by-dex]))

(deftest open-orders-snapshot-success-marks-surface-hydrated-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [orders-slice orders-slice-gen
                        dex dex-gen
                        rows open-order-rows-gen]
           (let [state {:orders orders-slice :unrelated {:kept true}}
                 next-state (orders/apply-open-orders-success state dex rows)]
             (and (true? (get-in next-state [:orders :open-orders-hydrated?]))
                  (= rows (get-in next-state (snapshot-path dex)))
                  (= (get-in state (other-snapshot-path dex))
                     (get-in next-state (other-snapshot-path dex)))
                  (= (:open-orders orders-slice) (get-in next-state [:orders :open-orders]))
                  (= (if (named-dex? dex)
                       (dissoc (:open-orders-snapshot-by-dex orders-slice) dex)
                       (:open-orders-snapshot-by-dex orders-slice))
                     (if (named-dex? dex)
                       (dissoc (get-in next-state [:orders :open-orders-snapshot-by-dex]) dex)
                       (get-in next-state [:orders :open-orders-snapshot-by-dex])))
                  (= (:unrelated state) (:unrelated next-state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private usable-open-orders-health
  {:transport {:state :connected
               :freshness :live}
   :streams {["openOrders" nil address nil nil]
             {:topic "openOrders"
              :status :live
              :subscribed? true
              :descriptor {:type "openOrders"
                           :user address}}}})

(def ^:private surface-event-gen
  (gen/one-of [(gen/fmap (fn [[dex rows]] [:rest-snapshot dex rows])
                         (gen/tuple dex-gen open-order-rows-gen))
               (gen/fmap (fn [rows] [:stream-snapshot rows]) open-order-rows-gen)
               (gen/return [:account-switch-reset])]))

(defn- initial-surface-hydrated?
  [{:keys [open-orders-hydrated? open-orders open-orders-snapshot open-orders-snapshot-by-dex]}]
  (boolean (or (true? open-orders-hydrated?)
               (seq open-orders)
               (seq open-orders-snapshot)
               (some seq (vals open-orders-snapshot-by-dex)))))

(defn- surface-hydrated-after-events?
  [orders-slice events]
  (reduce (fn [hydrated? [event-type]]
            (case event-type
              :rest-snapshot true
              :stream-snapshot true
              :account-switch-reset false))
          (initial-surface-hydrated? orders-slice)
          events))

(defn- apply-surface-event!
  [store [event-type & args]]
  (case event-type
    :rest-snapshot (let [[dex rows] args]
                     (swap! store orders/apply-open-orders-success dex rows))
    :stream-snapshot (let [[rows] args]
                       ((handlers/open-orders-handler store) {:channel "openOrders"
                                                              :data rows}))
    :account-switch-reset (swap! store account-state/reset-account-surface-state)))

(defn- open-orders-fallback-fetches!
  [store]
  (let [scheduled (atom [])
        fetches (atom [])]
    (surface-service/bootstrap-account-surfaces!
     {:store store
      :address address
      :fetch-frontend-open-orders! (fn [_store fetch-address opts]
                                     (swap! fetches conj [fetch-address opts]))
      :startup-stream-backfill-delay-ms 5
      :set-timeout-fn (fn [callback _delay-ms]
                        (swap! scheduled conj callback)
                        :timer)})
    (doseq [callback @scheduled]
      (callback))
    @fetches))

(deftest open-orders-fallback-fetches-exactly-when-no-snapshot-hydrated-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [orders-slice orders-slice-gen
                        events (gen/vector surface-event-gen 0 5)]
           (let [store (atom {:wallet {:address address}
                              :orders orders-slice
                              :websocket {:migration-flags {:startup-bootstrap-ws-first? true}
                                          :health usable-open-orders-health}})
                 _ (doseq [event events]
                     (apply-surface-event! store event))
                 fetches (open-orders-fallback-fetches! store)]
             (if (surface-hydrated-after-events? orders-slice events)
               (= [] fetches)
               (= [[address {:priority :high}]] fetches)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
