(ns hyperopen.borrow-lend.account-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.api.projections.borrow-lend :as projections]
            [hyperopen.borrow-lend.account :as bl-account]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.utils.formatting :as fmt]
            [hyperopen.views.account-equity-fixtures :as fixtures]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.portfolio.vm.equity :as vm-equity]
            [hyperopen.views.trade-view :as trade-view]))

(def ^:private account-a "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def ^:private account-b "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private amount-gen (gen/one-of [(gen/return nil) (gen/choose 0 5000)]))
(def ^:private px-gen (gen/one-of [(gen/return nil) (gen/choose 1 100)]))

(def ^:private lending-gen
  (gen/let [tokens (gen/vector-distinct (gen/choose 0 8) {:min-elements 0 :max-elements 6})
            pxs (gen/vector px-gen 6)
            amounts (gen/vector (gen/tuple amount-gen amount-gen) 6)]
    {:reserves (vec (keep (fn [[t px]] (when px {:token t :oracle-px px :ltv 0.5}))
                          (map vector tokens pxs)))
     :positions (vec (map (fn [t [s b]] {:token t :supplied s :borrowed b})
                          tokens amounts))}))

(defn- leg-sum [{:keys [reserves positions]} leg]
  (let [px (into {} (map (juxt :token :oracle-px)) reserves)]
    (reduce (fn [acc p]
              (let [a (get p leg) x (get px (:token p))]
                (cond
                  (not (and a (pos? a))) acc
                  x (+ acc (* a x))
                  :else (reduced nil))))
            0
            positions)))

(defn- expected-net [lending same-account?]
  (when same-account?
    (let [supplied (leg-sum lending :supplied)
          borrowed (leg-sum lending :borrowed)]
      (when (and supplied borrowed)
        (- supplied borrowed)))))

(defn- same-value? [expected actual]
  (if (nil? expected)
    (nil? actual)
    (and (number? actual) (== expected actual))))

(def ^:private lending-scenario-gen
  (gen/tuple lending-gen gen/boolean))

(defn- with-lending [state address {:keys [reserves positions]}]
  (-> state
      (projections/apply-borrow-lend-reserves-success reserves)
      (projections/apply-borrow-lend-user-state-success address {:positions positions})))

(defn- shown-state [address]
  {:wallet {:address address}})

(deftest projection-totals-match-position-sums-at-oracle-prices-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [lending lending-gen]
                  (let [state (with-lending (shown-state account-a) account-a lending)]
                    (and (same-value? (leg-sum lending :supplied)
                                      (get-in state [:borrow-lend :total-supplied-usd]))
                         (same-value? (leg-sum lending :borrowed)
                                      (get-in state [:borrow-lend :total-borrowed-usd]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest net-earn-is-supplied-minus-borrowed-for-the-shown-account-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [lending lending-gen]
                  (let [state (with-lending (shown-state account-a) account-a lending)]
                    (same-value? (expected-net lending true)
                                 (bl-account/net-earn-usd state)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest net-earn-is-unknown-for-another-accounts-lending-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [lending lending-gen]
                  (let [state (with-lending (shown-state account-a) account-b lending)]
                    (nil? (bl-account/net-earn-usd state)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private stored-total-gen
  (gen/one-of [(gen/return nil)
               (gen/return js/NaN)
               (gen/return js/Infinity)
               (gen/return js/-Infinity)
               (gen/choose 0 100000)]))

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(deftest net-earn-is-unknown-while-a-stored-total-is-not-finite-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [supplied stored-total-gen
                               borrowed stored-total-gen]
                  (let [state (-> (with-lending (shown-state account-a) account-a {:reserves [] :positions []})
                                  (assoc-in [:borrow-lend :total-supplied-usd] supplied)
                                  (assoc-in [:borrow-lend :total-borrowed-usd] borrowed))]
                    (same-value? (when (and (finite? supplied) (finite? borrowed))
                                   (- supplied borrowed))
                                 (bl-account/net-earn-usd state)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-earn-balance-is-net-lending-of-the-shown-account-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[lending same-account?] lending-scenario-gen]
                  (let [stored-address (if same-account? account-a account-b)
                        state (with-lending (shown-state account-a) stored-address lending)]
                    (same-value? (expected-net lending same-account?)
                                 (vm-equity/earn-balance state)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- classic-base-state []
  (-> (or (some (fn [{:keys [label state]}]
                  (when (= "classic / empty base dex, whole book on a named dex" label) state))
                (fixtures/classic))
          (throw (js/Error. "classic fixture missing")))
      (assoc :wallet {:address account-a})
      (assoc :account-equity/hyperevm-funds {:status :ready :address account-a :usd 0 :unpriced-count 0})
      (assoc :vaults {:user-equities [] :user-equities-for-address account-a
                      :loading {:user-equities? false} :errors {:user-equities nil}})
      (with-lending account-a {:reserves [] :positions []})))

(defn- reset-metric-caches! []
  (derived-cache/reset-derived-cache!)
  (view/reset-account-equity-metrics-cache!))

(defn- metrics-for [state]
  (reset-metric-caches!)
  (let [result (view/account-equity-metrics state)]
    (reset-metric-caches!)
    result))

(deftest classic-total-account-value-moves-by-net-lending-property-test
  (let [baseline (metrics-for (classic-base-state))
        result (tc/quick-check
                100
                (prop/for-all [lending lending-gen
                               same-account? gen/boolean]
                  (let [stored-address (if same-account? account-a account-b)
                        m (metrics-for (with-lending (classic-base-state) stored-address lending))
                        net (expected-net lending same-account?)]
                    (and (same-value? net (:earn-equity m))
                         (same-value? (some->> net (+ (:total-account-value-display baseline)))
                                      (:total-account-value-display m))))))]
    (is (number? (:total-account-value-display baseline)))
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-equity-metrics-recompute-when-only-lending-changes-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [first-lending lending-gen
                               second-lending lending-gen]
                  (let [base (classic-base-state)
                        baseline (metrics-for base)
                        _ (reset-metric-caches!)
                        before (view/account-equity-metrics (with-lending base account-a first-lending))
                        after (view/account-equity-metrics (with-lending base account-a second-lending))]
                    (reset-metric-caches!)
                    (and (number? (:total-account-value-display baseline))
                         (same-value? (expected-net first-lending true) (:earn-equity before))
                         (same-value? (expected-net second-lending true) (:earn-equity after))
                         (same-value? (some->> (expected-net second-lending true)
                                               (+ (:total-account-value-display baseline)))
                                      (:total-account-value-display after))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- trade-account-equity-slice [state]
  (@#'trade-view/account-equity-view-state state))

(deftest trade-account-equity-slice-carries-lending-into-the-earn-figure-property-test
  (let [base (classic-base-state)
        result (tc/quick-check
                100
                (prop/for-all [[lending same-account?] lending-scenario-gen]
                  (let [stored-address (if same-account? account-a account-b)
                        slice (trade-account-equity-slice (with-lending base stored-address lending))
                        net (expected-net lending same-account?)]
                    (and (same-value? net (bl-account/net-earn-usd slice))
                         (same-value? net (:earn-equity (metrics-for slice)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- earn-row-value [rendered]
  (let [rows (hiccup/find-all-nodes
              rendered
              (fn [node]
                (let [children (hiccup/node-children node)
                      value-node (last children)]
                  (and (= 2 (count children))
                       (vector? value-node)
                       (contains? (hiccup/node-class-set value-node) "num")
                       (some #{"Earn"} (hiccup/collect-strings (first children)))))))]
    (when (= 1 (count rows))
      (first (hiccup/collect-strings (last (hiccup/node-children (first rows))))))))

(deftest classic-panel-earn-row-shows-net-lending-property-test
  (let [base (classic-base-state)
        result (tc/quick-check
                100
                (prop/for-all [[lending same-account?] lending-scenario-gen]
                  (let [stored-address (if same-account? account-a account-b)
                        state (with-lending base stored-address lending)
                        _ (reset-metric-caches!)
                        rendered (view/account-equity-view state)]
                    (reset-metric-caches!)
                    (= (if-let [net (expected-net lending same-account?)]
                         (fmt/format-currency net)
                         "--")
                       (earn-row-value rendered)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private bootstrap-address-gen
  (gen/elements [account-a account-b "0xcccccccccccccccccccccccccccccccccccccccc"]))

(defn- recording-lending-api [calls]
  {:request-borrow-lend-reserve-states! (fn [opts]
                                          (swap! calls conj [:reserves opts])
                                          (js/Promise. (fn [_ _])))
   :request-borrow-lend-user-state! (fn [address opts]
                                      (swap! calls conj [:user-state address opts])
                                      (js/Promise. (fn [_ _])))})

(defn- lending-kept-or-cleared? [lending-state lending same-account? store]
  (if same-account?
    (and (some? (:user-state lending-state))
         (same-value? (leg-sum lending :supplied) (:total-supplied-usd lending-state))
         (same-value? (leg-sum lending :borrowed) (:total-borrowed-usd lending-state)))
    (and (nil? (:user-state lending-state))
         (zero? (:total-supplied-usd lending-state))
         (zero? (:total-borrowed-usd lending-state))
         (nil? (bl-account/net-earn-usd @store)))))

(deftest account-bootstrap-loads-lending-for-the-bootstrapped-address-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [address bootstrap-address-gen
                               stored-address bootstrap-address-gen
                               defer? gen/boolean
                               lending lending-gen]
                  (let [calls (atom [])
                        deps (collaborators/startup-base-deps {:api (recording-lending-api calls)})
                        store (atom (with-lending (shown-state address) stored-address lending))]
                    (surface-service/bootstrap-account-surfaces!
                     {:store store
                      :address address
                      :defer-non-visible-account-surfaces? defer?
                      :set-timeout-fn (fn [_ _] :timeout-id)
                      :fetch-borrow-lend-state! (:fetch-borrow-lend-state! deps)})
                    (and (boolean (some #{[:reserves {:priority :high}]} @calls))
                         (boolean (some #{[:user-state address {:priority :high}]} @calls))
                         (lending-kept-or-cleared? (:borrow-lend @store) lending
                                                   (= address stored-address) store)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
