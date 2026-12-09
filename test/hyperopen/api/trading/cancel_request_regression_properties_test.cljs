(ns hyperopen.api.trading.cancel-request-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.trading.cancel-request :as cancel-request]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.tabs.open-orders :as open-orders-tab]
            [hyperopen.views.account-info.vm :as account-info-vm]))

(def ^:private dex-names
  ["xyz" "hyna" "flx" "km"])

(def ^:private base-coins
  ["SILVER" "GOLD" "TSLA" "BTC"])

(def ^:private base-dex-asset-id
  9999)

(def ^:private owner-address
  "0x1111111111111111111111111111111111111111")

(defn- named-dex-market
  [dex base idx asset-id]
  (cond-> {:coin (str dex ":" base)
           :base base
           :dex dex
           :market-type :perp
           :idx idx}
    (some? asset-id) (assoc :asset-id asset-id)))

(def ^:private oid-gen
  (gen/fmap (fn [[n string?]] (if string? (str n) n))
            (gen/tuple (gen/choose 1 999999999) gen/boolean)))

(def ^:private cancel-case-gen
  (gen/let [target-dex (gen/elements dex-names)
            base (gen/elements base-coins)
            decoy-dexes (gen/fmap set (gen/vector (gen/elements dex-names) 0 3))
            base-dex-market? gen/boolean
            target-present? (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]])
            target-has-asset-id? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            target-asset-id (gen/choose 110000 199999)
            target-idx (gen/choose 0 300)
            context-idx (gen/choose 0 300)
            oid oid-gen
            order-shape (gen/elements [:bare-coin-with-dex :namespaced-coin :nested-bare-coin-with-dex])
            upper-case-order-dex? gen/boolean]
    (let [decoys (disj decoy-dexes target-dex)
          decoy-markets (into {}
                              (map-indexed (fn [i dex]
                                             [(str "perp:" dex ":" base)
                                              (named-dex-market dex base i (+ 200000 i))]))
                              (sort decoys))
          markets (cond-> decoy-markets
                    base-dex-market?
                    (assoc (str "perp:" base) {:coin base
                                               :base base
                                               :market-type :perp
                                               :idx 7
                                               :asset-id base-dex-asset-id})
                    target-present?
                    (assoc (str "perp:" target-dex ":" base)
                           (named-dex-market target-dex base target-idx
                                             (when target-has-asset-id? target-asset-id))))
          namespaced (str target-dex ":" base)
          order-dex (if upper-case-order-dex? (str/upper-case target-dex) target-dex)
          order (case order-shape
                  :bare-coin-with-dex {:coin base :dex order-dex :oid oid}
                  :namespaced-coin {:coin namespaced :oid oid}
                  :nested-bare-coin-with-dex {:order {:coin base :dex order-dex :oid oid}})]
      {:state {:asset-contexts {(keyword namespaced) {:idx context-idx}
                                namespaced {:idx context-idx}
                                (keyword base) {:idx context-idx}
                                base {:idx context-idx}}
               :asset-selector {:market-by-key markets}}
       :order order
       :namespaced-without-market? (and (= :namespaced-coin order-shape)
                                        (not target-present?))
       :foreign-asset-ids (conj (set (map :asset-id (vals decoy-markets))) base-dex-asset-id)
       :expected-asset-id (when (and target-present? target-has-asset-id?)
                            target-asset-id)
       :expected-oid (js/parseInt (str oid) 10)})))

(deftest named-dex-cancel-resolves-only-the-order-dex-market-asset-id-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state order expected-asset-id expected-oid
                                       namespaced-without-market? foreign-asset-ids]} cancel-case-gen]
                  (let [request (cancel-request/build-cancel-order-request state order)]
                    (if namespaced-without-market?
                      (not (contains? foreign-asset-ids (get-in request [:action :cancels 0 :a])))
                      (= (when expected-asset-id
                           {:action {:type "cancel"
                                     :cancels [{:a expected-asset-id :o expected-oid}]}})
                         request)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest bare-coin-with-dex-cancels-like-its-namespaced-coin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state order expected-asset-id]} cancel-case-gen]
                  (let [inner (or (:order order) order)
                        coin (:coin inner)
                        dex (:dex inner)
                        namespaced (if (and dex (not (str/includes? coin ":")))
                                     (str (str/lower-case dex) ":" coin)
                                     coin)
                        request (cancel-request/build-cancel-order-request state order)]
                    (if (nil? expected-asset-id)
                      (or (nil? dex) (nil? request))
                      (= (cancel-request/build-cancel-order-request state {:coin namespaced :oid (:oid inner)})
                         request)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- with-agent-status
  [state status]
  (assoc state :wallet {:address owner-address
                        :agent {:status status}}))

(defn- with-stale-cancel-and-agent-errors
  [state]
  (-> state
      (assoc-in [:orders :cancel-error] "stale cancel error")
      (assoc-in [:wallet :agent :error] "stale agent error")))

(defn- apply-save-effects
  [state effects]
  (reduce (fn [state* [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in state* (first args) (second args))
              :effects/save-many (reduce (fn [acc [path value]]
                                           (assoc-in acc path value))
                                         state*
                                         (first args))
              state*))
          state
          effects))

(defn- effects-before-unlock
  [effects]
  (take-while #(not= :effects/unlock-agent-trading (first %)) effects))

(def ^:private agent-status-gen
  (gen/elements [:ready :locked :unlocking :not-ready nil]))

(deftest locked-cancel-unlocks-then-replays-the-ready-cancel-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state order]} cancel-case-gen
                               status agent-status-gen]
                  (let [state* (with-stale-cancel-and-agent-errors (with-agent-status state status))
                        ready-state (with-agent-status state :ready)
                        request (cancel-request/build-cancel-order-request state order)
                        effects (order-actions/cancel-order state* order)
                        ready-effects (order-actions/cancel-order ready-state order)
                        unlock-effect (some #(when (= :effects/unlock-agent-trading (first %)) %) effects)
                        replay-actions (get-in unlock-effect [1 :after-success-actions])]
                    (cond
                      (= :ready status)
                      (or (nil? request)
                          (= [:effects/api-cancel-order request] (last effects)))

                      (and (= :locked status) (map? request))
                      (let [prompted-state (apply-save-effects state* (effects-before-unlock effects))]
                        (and (= [[:actions/submit-unlocked-cancel-request request]] replay-actions)
                             (= unlock-effect (last effects))
                             (nil? (get-in prompted-state [:orders :cancel-error]))
                             (= :unlocking (get-in prompted-state [:wallet :agent :status]))
                             (nil? (get-in prompted-state [:wallet :agent :error]))
                             (not-any? #(= :effects/api-cancel-order (first %)) effects)
                             (= ready-effects
                                (order-actions/submit-unlocked-cancel-request ready-state request))))

                      :else
                      (and (nil? unlock-effect)
                           (not-any? #(= :effects/api-cancel-order (first %)) effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cancel-request-gen
  (gen/fmap (fn [[asset oids]]
              {:action {:type "cancel"
                        :cancels (mapv (fn [oid] {:a asset :o oid}) oids)}})
            (gen/tuple (gen/choose 0 199999)
                       (gen/vector (gen/choose 1 999999999) 1 3))))

(deftest locked-cancel-effect-dispatches-unlock-with-cancel-replay-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [request cancel-request-gen
                               status (gen/elements [:locked :unlocking :not-ready nil])
                               prior-error (gen/one-of [(gen/return nil) gen/string-alphanumeric])]
                  (let [dispatched (atom [])
                        toasts (atom [])
                        store (atom (-> (with-agent-status {} status)
                                        (assoc-in [:orders :cancel-error] prior-error)))]
                    (order-effects/api-cancel-order
                     {:dispatch! (fn [_ _ actions] (swap! dispatched conj actions))
                      :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))}
                     nil
                     store
                     request)
                    (if (= :locked status)
                      (and (= [[[:actions/unlock-agent-trading
                                 {:after-success-actions [[:actions/submit-unlocked-cancel-request request]]}]]]
                              @dispatched)
                           (nil? (get-in @store [:orders :cancel-error]))
                           (empty? @toasts))
                      (and (empty? @dispatched)
                           (string? (get-in @store [:orders :cancel-error]))
                           (= 1 (count @toasts)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cancel-error-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [[lead text trail]] (str lead text trail))
                         (gen/tuple (gen/elements ["" " " "\n" "  "])
                                    gen/string-alphanumeric
                                    (gen/elements ["" " " "\t"])))]))

(def ^:private open-order-row
  {:oid 101
   :coin "BTC"
   :side "B"
   :sz "1.0"
   :orig-sz "1.0"
   :px "100.0"
   :type "Limit"
   :time 1700000000000
   :reduce-only false
   :is-trigger false
   :trigger-condition nil
   :is-position-tpsl false})

(deftest open-orders-tab-shows-cancel-error-as-alert-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [cancel-error cancel-error-gen
                               rows (gen/elements [[] [open-order-row]])]
                  (let [content (open-orders-tab/open-orders-tab-content rows
                                                                         {:column "Time" :direction :desc}
                                                                         {:cancel-error cancel-error})
                        error-node (hiccup/find-by-data-role content "open-orders-cancel-error")
                        expected (some-> cancel-error str/trim not-empty)]
                    (if expected
                      (and (some? error-node)
                           (= "alert" (get-in error-node [1 :role]))
                           (= [expected] (hiccup/collect-strings error-node)))
                      (nil? error-node)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-info-vm-carries-order-cancel-error-into-open-orders-state-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [cancel-error cancel-error-gen]
                  (let [state {:account-info {:selected-tab :open-orders}
                               :webdata2 {}
                               :orders {:open-orders []
                                        :open-orders-snapshot []
                                        :open-orders-snapshot-by-dex {}
                                        :cancel-error cancel-error}
                               :spot {:meta nil
                                      :clearinghouse-state nil}
                               :account {:mode :classic}
                               :perp-dex-clearinghouse {}}]
                    (= cancel-error
                       (get-in (account-info-vm/account-info-vm state)
                               [:open-orders-state :cancel-error])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
