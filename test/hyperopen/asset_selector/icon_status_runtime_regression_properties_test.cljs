(ns hyperopen.asset-selector.icon-status-runtime-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.actions :as asset-actions]
            [hyperopen.asset-selector.icon-status-runtime :as icon-status-runtime]
            [hyperopen.schema.contracts.assertions :as contracts]
            [hyperopen.views.active-asset.icon-button :as icon-button]
            [hyperopen.views.active-asset.test-support :as view-support]))

(def ^:private coin-gen
  (gen/fmap #(apply str %) (gen/vector gen/char-alpha-numeric 1 6)))

(def ^:private market-key-gen
  (gen/one-of [(gen/fmap #(str "perp:" %) coin-gen)
               (gen/fmap #(str "spot:@" %) (gen/choose 0 500))]))

(def ^:private mark-action-gen
  (gen/elements [[:loaded asset-actions/mark-loaded-asset-icon]
                 [:missing asset-actions/mark-missing-asset-icon]]))

(def ^:private action-fn-by-id
  {:actions/mark-loaded-asset-icon asset-actions/mark-loaded-asset-icon
   :actions/mark-missing-asset-icon asset-actions/mark-missing-asset-icon})

(defn- flush!
  [store pending-statuses flush-handle]
  (icon-status-runtime/flush-queued-asset-icon-statuses!
   {:store store
    :pending-statuses pending-statuses
    :flush-handle flush-handle
    :apply-asset-icon-status-updates-fn asset-actions/apply-asset-icon-status-updates
    :save-many! (fn [runtime-store path-values]
                  (swap! runtime-store
                         (fn [state]
                           (reduce (fn [acc [path value]] (assoc-in acc path value))
                                   state
                                   path-values))))}))

(defn- effects-satisfy-contract?
  [effects]
  (try
    (contracts/assert-emitted-effects! effects {:phase :icon-status-property})
    true
    (catch :default _
      false)))

(defn- run-effects!
  [store pending-statuses flush-handle effects]
  (when (effects-satisfy-contract? effects)
    (doseq [[_ payload] effects]
      (icon-status-runtime/queue-asset-icon-status!
       {:store store
        :payload payload
        :pending-statuses pending-statuses
        :flush-handle flush-handle
        :schedule-animation-frame! (fn [f] (f) nil)
        :flush-queued-asset-icon-statuses! (fn [runtime-store]
                                             (flush! runtime-store pending-statuses flush-handle))}))
    true))

(defn- marked-as?
  [store status market-key]
  (let [loaded (get-in @store [:asset-selector :loaded-icons])
        missing (get-in @store [:asset-selector :missing-icons])]
    (if (= :loaded status)
      (and (contains? loaded market-key) (not (contains? missing market-key)))
      (and (contains? missing market-key) (not (contains? loaded market-key))))))

(deftest emitted-icon-status-effects-satisfy-the-contract-and-reach-the-store-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [market-key market-key-gen
                               [status action] mark-action-gen]
                  (let [store (atom {:asset-selector {:loaded-icons #{} :missing-icons #{}}})
                        pending (atom {})
                        handle (atom nil)
                        effects (action @store market-key)]
                    (and (= 1 (count effects))
                         (true? (run-effects! store pending handle effects))
                         (marked-as? store status market-key)
                         (empty? @pending)
                         (nil? @handle)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest emitted-icon-status-sequence-last-mark-wins-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [market-key market-key-gen
                               marks (gen/vector mark-action-gen 1 6)]
                  (let [store (atom {:asset-selector {:loaded-icons #{} :missing-icons #{}}})
                        pending (atom {})
                        handle (atom nil)]
                    (doseq [[_ action] marks]
                      (run-effects! store pending handle (action @store market-key)))
                    (marked-as? store (first (last marks)) market-key))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- probe-img
  [button]
  (some (fn [node] (when (fn? (get-in node [1 :replicant/on-render])) node))
        (view-support/find-img-nodes button)))

(defn- render-button
  [market store]
  (icon-button/asset-button market
                            false
                            (get-in @store [:asset-selector :missing-icons])
                            (get-in @store [:asset-selector :loaded-icons])))

(defn- fire-image-event!
  [store event-handlers]
  (let [pending (atom {})
        handle (atom nil)]
    (every? (fn [[action-id & args]]
              (when-let [action-fn (action-fn-by-id action-id)]
                (run-effects! store pending handle (apply action-fn @store args))))
            event-handlers)))

(deftest probe-image-load-or-error-moves-the-button-out-of-the-placeholder-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [coin coin-gen
                               primary-missing? gen/boolean
                               event (gen/elements [:load :error])]
                  (let [market-key (str "perp:" coin)
                        market {:key market-key :coin coin :base coin :market-type :perp}
                        store (atom {:asset-selector {:loaded-icons #{}
                                                      :missing-icons (if primary-missing? #{market-key} #{})}})
                        probe (probe-img (render-button market store))
                        probe-src (get-in probe [1 :src])
                        handlers (get-in probe [1 :on event])
                        fired? (and (some? probe)
                                    (seq handlers)
                                    (fire-image-event! store handlers))
                        next-button (render-button market store)
                        next-probe (probe-img next-button)
                        shown-srcs (set (map #(get-in % [1 :src])
                                             (view-support/find-img-nodes next-button)))]
                    (and fired?
                         (if (= :load event)
                           (and (nil? next-probe)
                                (contains? shown-srcs probe-src))
                           (not= probe-src (get-in next-probe [1 :src])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
