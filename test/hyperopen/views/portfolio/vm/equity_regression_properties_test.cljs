(ns hyperopen.views.portfolio.vm.equity-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.views.portfolio.vm.equity :as equity]))

(def ^:private quarter-gen
  (gen/fmap #(/ % 4) (gen/choose 0 4000)))

(def ^:private raw-amount-gen
  (gen/one-of [(gen/return nil)
               quarter-gen
               (gen/fmap str quarter-gen)
               (gen/return "n/a")]))

(def ^:private summary-gen
  (gen/one-of
   [(gen/return nil)
    (gen/fmap (fn [[delegated undelegated pending]]
                (cond-> {}
                  (some? delegated) (assoc :delegated delegated)
                  (some? undelegated) (assoc :undelegated undelegated)
                  (some? pending) (assoc :total-pending-withdrawal pending)))
              (gen/tuple raw-amount-gen raw-amount-gen raw-amount-gen))]))

(def ^:private delegations-gen
  (gen/one-of
   [(gen/return nil)
    (gen/vector (gen/fmap (fn [amount] {:amount amount}) raw-amount-gen) 0 5)]))

(def ^:private staking-gen
  (gen/fmap (fn [[total-hype total summary delegations]]
              (cond-> {}
                (some? total-hype) (assoc :total-hype total-hype)
                (some? total) (assoc :total total)
                (some? summary) (assoc :delegator-summary summary)
                (some? delegations) (assoc :delegations delegations)))
            (gen/tuple raw-amount-gen raw-amount-gen summary-gen delegations-gen)))

(defn- numeric
  [raw]
  (cond
    (number? raw) raw
    (and (string? raw) (not (js/isNaN (js/parseFloat raw)))) (js/parseFloat raw)
    :else nil))

(defn- sum-present
  [raws]
  (let [numbers (keep numeric raws)]
    (when (seq numbers)
      (reduce + numbers))))

(defn- reference-staking-hype
  [{:keys [total-hype total delegator-summary delegations]}]
  (or (numeric total-hype)
      (numeric total)
      (sum-present [(:delegated delegator-summary)
                    (:undelegated delegator-summary)
                    (:total-pending-withdrawal delegator-summary)])
      (sum-present (map :amount delegations))
      0))

(deftest staking-account-hype-matches-reference-precedence-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [staking staking-gen]
                  (= (reference-staking-hype staking)
                     (equity/staking-account-hype {:staking staking}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest staking-account-hype-sums-delegator-summary-fields-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [delegated quarter-gen
                               undelegated quarter-gen
                               pending quarter-gen]
                  (= (+ delegated undelegated pending)
                     (equity/staking-account-hype
                      {:staking {:delegator-summary {:delegated delegated
                                                     :undelegated undelegated
                                                     :total-pending-withdrawal pending}}}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest staking-account-hype-falls-back-to-delegation-amounts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [amounts (gen/vector quarter-gen 1 6)]
                  (= (reduce + amounts)
                     (equity/staking-account-hype
                      {:staking {:delegations (mapv (fn [amount] {:amount amount}) amounts)}}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest staking-account-hype-is-finite-and-non-negative-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [staking staking-gen]
                  (let [hype (equity/staking-account-hype {:staking staking})]
                    (and (number? hype)
                         (js/isFinite hype)
                         (>= hype 0)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(deftest account-bootstrap-requests-staking-delegator-summary-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [address address-gen
                               defer? gen/boolean]
                  (let [calls (atom [])
                        store (atom {:wallet {:address address}})]
                    (surface-service/bootstrap-account-surfaces!
                     {:store store
                      :address address
                      :defer-non-visible-account-surfaces? defer?
                      :set-timeout-fn (fn [_callback _delay-ms] nil)
                      :fetch-staking-delegator-summary! (fn [& args]
                                                          (swap! calls conj args))})
                    (= [(list store address {:priority :high})] @calls))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest startup-deps-fetch-staking-delegator-summary-begins-load-for-address-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [address address-gen]
                  (let [requests (atom [])
                        store (atom {:wallet {:address address} :staking {}})
                        deps (collaborators/startup-base-deps
                              {:api {:get-request-stats (fn [] {})
                                     :request-staking-delegator-summary!
                                     (fn [requested opts]
                                       (swap! requests conj [requested opts])
                                       (js/Promise. (fn [_resolve _reject] nil)))}})
                        fetch! (:fetch-staking-delegator-summary! deps)]
                    (and (fn? fetch!)
                         (do (fetch! store address {:priority :high})
                             (and (= [[address {:priority :high}]] @requests)
                                  (true? (get-in @store [:staking :loading :delegator-summary]))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled-thenable
  [outcome value]
  (let [thenable #js {}]
    (set! (.-then thenable)
          (fn [on-resolved]
            (if (= :resolved outcome)
              (settled-thenable :resolved (on-resolved value))
              thenable)))
    (set! (.-catch thenable)
          (fn [on-rejected]
            (if (= :rejected outcome)
              (let [handled (on-rejected value)]
                (when (instance? js/Promise handled)
                  (.catch handled (fn [_] nil)))
                handled)
              thenable)))
    thenable))

(defn- fetch-delegator-summary-with!
  [store address outcome value]
  (let [deps (collaborators/startup-base-deps
              {:api {:get-request-stats (fn [] {})
                     :request-staking-delegator-summary!
                     (fn [_requested _opts]
                       (settled-thenable outcome value))}})
        result ((:fetch-staking-delegator-summary! deps) store address {:priority :high})]
    (when (instance? js/Promise result)
      (.catch result (fn [_] nil)))
    result))

(def ^:private delegator-summary-gen
  (gen/fmap (fn [[delegated undelegated pending]]
              {:delegated delegated
               :undelegated undelegated
               :total-pending-withdrawal pending})
            (gen/tuple quarter-gen quarter-gen quarter-gen)))

(deftest fetched-delegator-summary-lands-in-state-and-drives-staking-hype-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [address address-gen
                               summary delegator-summary-gen]
                  (let [store (atom {:wallet {:address address} :staking {}})
                        expected-hype (+ (:delegated summary)
                                         (:undelegated summary)
                                         (:total-pending-withdrawal summary))]
                    (fetch-delegator-summary-with! store address :resolved summary)
                    (and (= summary (get-in @store [:staking :delegator-summary]))
                         (false? (get-in @store [:staking :loading :delegator-summary]))
                         (= expected-hype (equity/staking-account-hype @store))
                         (= expected-hype (equity/verified-staking-account-hype @store))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest failed-delegator-summary-fetch-records-error-and-clears-loading-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [address address-gen
                               message (gen/fmap #(str "summary failed " %) gen/nat)]
                  (let [store (atom {:wallet {:address address} :staking {}})
                        error (js/Error. message)]
                    (fetch-delegator-summary-with! store address :rejected error)
                    (and (false? (get-in @store [:staking :loading :delegator-summary]))
                         (= (str error) (get-in @store [:staking :errors :delegator-summary]))
                         (nil? (get-in @store [:staking :delegator-summary]))
                         (zero? (equity/staking-account-hype @store))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
