(ns hyperopen.runtime.effect-adapters.vol-range-execution-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.order.effects.spot-refresh :as spot-refresh]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.vol-range-execution :as vre]
            [hyperopen.vol-range.infrastructure.execution-gate :as gate]
            [hyperopen.vol-range.infrastructure.executor :as ex]
            [hyperopen.vol-range.infrastructure.executor-cancel :as executor-cancel]))

(def ^:private ops
  [:place :cancel :repair :reconcile-open :sync :refresh :resync :repair-preview
   :replace-cancel :replace-confirm])

(def ^:private statuses
  [:live :closed :ok :error :partial :refused :busy :coordination-unavailable])

(def ^:private sent-statuses [:live :closed :ok :error :partial])

(def ^:private sending-ops #{:place :cancel :repair})

(def ^:private nothing-sent #{:refused :busy :coordination-unavailable})

(def ^:private grid-address "0xabc")

(def ^:private store-owner "0x1111111111111111111111111111111111111111")

(defn- scope-for
  [market-type with-address? dex]
  (cond-> {:market-type market-type
           :coin (if (= :perp market-type) "xyz:NVDA" "@107")}
    with-address? (assoc :account-address grid-address)
    (= :perp market-type) (assoc :dex dex)))

(def ^:private grid-gen
  (gen/let [shape (gen/elements [:none :empty :scope-without-address :full-scope])
            market-type (gen/elements [:spot :perp])
            dex (gen/elements [nil "xyz" "abc"])]
    (case shape
      :none nil
      :empty {}
      :scope-without-address {:scope (scope-for market-type false dex)}
      :full-scope {:scope (scope-for market-type true dex)})))

(def ^:private store-state-gen
  (gen/let [owner? gen/boolean
            market-type (gen/elements [nil :spot :perp])]
    (cond-> {}
      owner? (assoc :wallet {:address store-owner})
      market-type (assoc :active-market
                         (cond-> {:market-type market-type
                                  :coin (if (= :perp market-type) "xyz:NVDA" "@107")}
                           (= :perp market-type) (assoc :dex "xyz"))))))

(defn- expected-refresh
  [store-state op {:keys [grid status]}]
  (let [address (or (get-in grid [:scope :account-address])
                    (when (:wallet store-state) store-owner))
        market-type (if (:scope grid)
                      (get-in grid [:scope :market-type])
                      (get-in store-state [:active-market :market-type]))]
    (cond
      (or (not (contains? sending-ops op))
          (contains? nothing-sent status)
          (nil? address))
      {:surfaces [] :spot []}

      (= :perp market-type)
      {:surfaces [address] :spot []}

      :else
      {:surfaces [] :spot [address]})))

(defn- run-refresh
  [store-state op result]
  (let [surfaces (atom [])
        spot (atom [])]
    (with-redefs [order-effects/refresh-account-surfaces-after-order-mutation!
                  (fn [_store address & _] (swap! surfaces conj address))
                  spot-refresh/refresh-spot-clearinghouse-snapshot!
                  (fn [_store address _opts] (swap! spot conj address))]
      (vre/refresh-surfaces-after-send! (atom store-state) op result))
    {:surfaces @surfaces :spot @spot}))

(deftest refresh-fires-exactly-once-iff-a-mutating-op-sent-something-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [op (gen/elements ops)
                               status (gen/elements statuses)
                               grid grid-gen
                               store-state store-state-gen]
                  (let [refresh-result {:grid grid :status status}
                        {:keys [surfaces spot]} (run-refresh store-state op refresh-result)
                        total (+ (count surfaces) (count spot))]
                    (and (= (expected-refresh store-state op refresh-result)
                            {:surfaces surfaces :spot spot})
                         (if (and (contains? sending-ops op)
                                  (not (contains? nothing-sent status))
                                  (or (get-in grid [:scope :account-address])
                                      (:wallet store-state)))
                           (= 1 total)
                           (zero? total))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-ladder-sends-refetch-spot-balances-only-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [op (gen/elements (vec sending-ops))
                               status (gen/elements sent-statuses)
                               scope-source (gen/elements [:grid :store])
                               with-address? gen/boolean]
                  (let [grid (when (= :grid scope-source)
                               {:scope (scope-for :spot with-address? nil)})
                        store-state (cond-> {:wallet {:address store-owner}}
                                      (= :store scope-source)
                                      (assoc :active-market {:market-type :spot :coin "@107"}))
                        expected-address (if (and (= :grid scope-source) with-address?)
                                           grid-address
                                           store-owner)
                        {:keys [surfaces spot]} (run-refresh store-state op {:grid grid :status status})]
                    (and (= [expected-address] spot) (empty? surfaces)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-ladder-sends-refresh-order-surfaces-and-never-spot-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [op (gen/elements (vec sending-ops))
                               status (gen/elements sent-statuses)
                               dex (gen/elements [nil "xyz" "abc"])
                               scope-source (gen/elements [:grid :store-without-grid :store-with-empty-grid])
                               with-address? gen/boolean]
                  (let [grid (case scope-source
                               :grid {:scope (scope-for :perp with-address? dex)}
                               :store-without-grid nil
                               :store-with-empty-grid {})
                        store-state (cond-> {:wallet {:address store-owner}}
                                      (not= :grid scope-source)
                                      (assoc :active-market {:market-type :perp :coin "xyz:NVDA" :dex dex}))
                        expected-address (if (and (= :grid scope-source) with-address?)
                                           grid-address
                                           store-owner)
                        {:keys [surfaces spot]} (run-refresh store-state op {:grid grid :status status})]
                    (and (= [expected-address] surfaces) (empty? spot)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private execute-case-gen
  (gen/let [op (gen/elements [:cancel :cancel :refresh :place :repair :repair-preview])
            status (gen/elements statuses)
            grid grid-gen
            store-state store-state-gen]
    {:op op :status status :grid grid :store-state store-state}))

(defn- install-execute-stubs!
  [calls]
  (let [originals {:cancel executor-cancel/cancel!
                   :reconcile ex/reconcile!
                   :enabled gate/enabled?
                   :max-ladder gate/max-ladder-usdc
                   :timeout platform/set-timeout!
                   :deps vre/executor-deps
                   :surfaces order-effects/refresh-account-surfaces-after-order-mutation!
                   :spot spot-refresh/refresh-spot-clearinghouse-snapshot!}
        stubbed-result (fn [deps _]
                         (js/Promise.resolve (:stubbed-result deps)))]
    (set! executor-cancel/cancel! stubbed-result)
    (set! ex/reconcile! stubbed-result)
    (set! gate/enabled? (constantly false))
    (set! gate/max-ladder-usdc (constantly nil))
    (set! platform/set-timeout! (fn [_ _] nil))
    (set! vre/executor-deps (fn [store] {:stubbed-result (::stubbed-result @store)}))
    (set! order-effects/refresh-account-surfaces-after-order-mutation!
          (fn [store address & _] (swap! calls conj [store :surfaces address])))
    (set! spot-refresh/refresh-spot-clearinghouse-snapshot!
          (fn [store address _opts] (swap! calls conj [store :spot address])))
    (fn restore! []
      (set! executor-cancel/cancel! (:cancel originals))
      (set! ex/reconcile! (:reconcile originals))
      (set! gate/enabled? (:enabled originals))
      (set! gate/max-ladder-usdc (:max-ladder originals))
      (set! platform/set-timeout! (:timeout originals))
      (set! vre/executor-deps (:deps originals))
      (set! order-effects/refresh-account-surfaces-after-order-mutation! (:surfaces originals))
      (set! spot-refresh/refresh-spot-clearinghouse-snapshot! (:spot originals)))))

(defn- execute-case!
  [calls {:keys [op status grid store-state] :as sample}]
  (let [result {:status status :grid grid}
        store (atom (-> store-state
                        (assoc ::stubbed-result result)
                        (assoc-in [:vol-range :execution :grids "g1"] {:grid-id "g1"})))]
    (-> (vre/vol-range-execute nil store op {:grid-id "g1"})
        (.then (fn [_]
                 (let [mine (filter #(identical? store (first %)) @calls)
                       observed {:surfaces (vec (keep (fn [[_ kind address]]
                                                        (when (= :surfaces kind) address))
                                                      mine))
                                 :spot (vec (keep (fn [[_ kind address]]
                                                    (when (= :spot kind) address))
                                                  mine))}
                       effective-result (if (contains? #{:cancel :refresh} op)
                                          result
                                          {:status :refused})
                       expected (expected-refresh store-state op effective-result)]
                   (when (not= expected observed)
                     {:sample (dissoc sample :store-state)
                      :store-state store-state
                      :expected expected
                      :observed observed})))))))

(deftest vol-range-execute-refreshes-once-after-a-sending-op-settles-property-test
  (async done
    (let [calls (atom [])
          restore! (install-execute-stubs! calls)
          samples (gen/sample execute-case-gen 150)
          finish! (fn [] (restore!) (done))]
      (-> (js/Promise.all (clj->js (mapv #(execute-case! calls %) samples)))
          (.then (fn [results]
                   (let [bad (vec (remove nil? (array-seq results)))
                         sent-cancels (filter #(and (= :cancel (:op %))
                                                    (not (contains? nothing-sent (:status %))))
                                              samples)]
                     (is (seq sent-cancels))
                     (is (empty? bad) (pr-str (take 3 bad)))
                     (finish!))))
          (.catch (fn [e]
                    (is false (str e))
                    (finish!)))))))
