(ns hyperopen.borrow-lend.unknown-lending-value-test
  "Lending that cannot be valued is unknown, never zero: the classic account
   total shows no figure until this account's lending is loaded and priced,
   and an unpriced borrow never reads as no debt, so borrow and withdraw are
   refused rather than offered against the whole limit."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.api.projections.borrow-lend :as projections]
            [hyperopen.borrow-lend.account :as bl-account]
            [hyperopen.borrow-lend.actions :as actions]
            [hyperopen.startup.collaborators.borrow-lend :as bootstrap]
            [hyperopen.views.account-equity-fixtures :as fixtures]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.portfolio.vm.equity :as vm-equity]))

(def ^:private account-a "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private usdc-reserve {:token 0 :oracle-px 1 :ltv 0})

(defn- classic-state []
  (-> (some (fn [{:keys [label state]}]
              (when (= "classic / empty base dex, whole book on a named dex" label) state))
            (fixtures/classic))
      (assoc :wallet {:address account-a})
      (assoc :account-equity/hyperevm-funds {:status :ready :address account-a :usd 0 :unpriced-count 0})
      (assoc :vaults {:user-equities [] :user-equities-for-address account-a
                      :loading {:user-equities? false} :errors {:user-equities nil}})))

(defn- metrics-for [state]
  (derived-cache/reset-derived-cache!)
  (view/reset-account-equity-metrics-cache!)
  (view/account-equity-metrics state))

(defn- loaded [state reserves positions]
  (-> state
      (projections/apply-borrow-lend-reserves-success reserves)
      (projections/apply-borrow-lend-user-state-success account-a {:positions positions})))

(deftest classic-total-is-unknown-until-this-accounts-lending-is-valued-test
  (let [priced (metrics-for (loaded (classic-state) [usdc-reserve] [{:token 0 :supplied 10000}]))]
    (is (= 10000 (:earn-equity priced)))
    (is (number? (:total-account-value-display priced)))
    (testing "after an account switch resets the lending state, while it loads"
      (let [store (atom (classic-state))]
        (bootstrap/fetch-borrow-lend-state!
         {:request-borrow-lend-reserve-states! (fn [_] (js/Promise. (fn [_ _])))
          :request-borrow-lend-user-state! (fn [_ _] (js/Promise. (fn [_ _])))}
         store account-a {})
        (is (nil? (:total-account-value-display (metrics-for @store))))))
    (testing "after the user-state read fails"
      (let [failed (projections/apply-borrow-lend-user-state-error (classic-state) (js/Error. "boom"))]
        (is (nil? (:total-account-value-display (metrics-for failed))))))
    (testing "positions arrive before the reserves that price them, in either order"
      (let [positions-first (projections/apply-borrow-lend-user-state-success
                             (classic-state) account-a {:positions [{:token 0 :supplied 10000}]})]
        (is (nil? (:earn-equity (metrics-for positions-first))))
        (is (nil? (:total-account-value-display (metrics-for positions-first))))
        (is (= (:total-account-value-display priced)
               (:total-account-value-display
                (metrics-for (projections/apply-borrow-lend-reserves-success
                              positions-first [usdc-reserve])))))))
    (testing "the portfolio total follows the same rule"
      (is (nil? (vm-equity/compute-total-equity {:top-up-enabled? false :vault-equity 0
                                                 :spot-equity 10 :earn-equity nil})))
      (is (= 10 (vm-equity/compute-total-equity {:top-up-enabled? true :vault-equity 0
                                                 :spot-equity 10 :earn-equity nil}))))))

(deftest a-never-lent-account-gets-a-total-once-its-empty-lending-loads-test
  (let [store (atom (classic-state))]
    (bootstrap/fetch-borrow-lend-state!
     {:request-borrow-lend-reserve-states! (fn [_] (js/Promise. (fn [_ _])))
      :request-borrow-lend-user-state! (fn [_ _] (js/Promise. (fn [_ _])))}
     store account-a {})
    (derived-cache/reset-derived-cache!)
    (view/reset-account-equity-metrics-cache!)
    (is (nil? (:total-account-value-display (view/account-equity-metrics @store))))
    (is (number? (:total-account-value-display
                  (view/account-equity-metrics (loaded @store [usdc-reserve] [])))))))

(def ^:private unpriced-debt-state
  {:wallet {:address account-a :connected? true}
   :account {:mode :unified :abstraction-raw "unifiedAccount"}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 8}
                          {:index 150 :name "HYPE" :weiDecimals 8}]}
          :clearinghouse-state {:balances [{:coin "USDC" :token 0 :total "5000" :hold "0"}]}}
   :borrow-lend {:reserves [{:token 0 :ltv 0 :oracle-px nil}
                            {:token 150 :ltv 0.5 :oracle-px 40}]
                 :user-address account-a
                 :user-state {:positions [{:token 0 :supplied 0 :borrowed 1000}
                                          {:token 150 :supplied 100 :borrowed 0}]}}
   :borrow-lend-ui {:modal {:open? false}}})

(defn- submit-error
  [state modal]
  (let [effects (actions/submit-borrow-lend
                 (update-in state [:borrow-lend-ui :modal] merge {:open? true} modal))]
    (when (= 1 (count effects)) (get-in effects [0 2]))))

(deftest an-unpriced-borrow-never-reads-as-no-debt-test
  (let [health (bl-account/health unpriced-debt-state)]
    (is (true? (:debt-unknown? health)))
    (is (nil? (:borrowed-usd health)))
    (is (nil? (:available-to-borrow-usd health)))
    (is (nil? (:health-factor health))))
  (is (nil? (bl-account/modal-max-amount unpriced-debt-state :withdraw 150)))
  (is (nil? (bl-account/modal-max-amount unpriced-debt-state :borrow 0)))
  (testing "borrow and withdraw are refused, even at max; repay stays open"
    (doseq [modal [{:kind :withdraw :token 150 :amount "10"}
                   {:kind :withdraw :token 150 :max? true}
                   {:kind :borrow :token 0 :amount "10"}]]
      (is (= "Prices for your borrowed tokens are still loading. Try again in a moment."
             (submit-error unpriced-debt-state modal))))
    (is (nil? (submit-error unpriced-debt-state {:kind :repay :token 0 :amount "10"}))))
  (testing "a withdraw of a token with no reserve is refused"
    (let [no-reserve (assoc-in unpriced-debt-state [:borrow-lend :reserves] [{:token 0 :ltv 0 :oracle-px 1}])]
      (is (nil? (bl-account/modal-max-amount no-reserve :withdraw 150)))
      (is (= "Market data for this token is still loading. Try again in a moment."
             (submit-error no-reserve {:kind :withdraw :token 150 :amount "10"})))))
  (testing "the stored totals are unknown while a non-zero leg is unpriced"
    (let [s (projections/apply-borrow-lend-user-state-success
             (assoc-in unpriced-debt-state [:borrow-lend :reserves] [])
             account-a {:positions [{:token 0 :borrowed 1000}]})]
      (is (nil? (get-in s [:borrow-lend :total-borrowed-usd])))
      (is (= 0 (get-in s [:borrow-lend :total-supplied-usd])))
      (is (nil? (bl-account/net-earn-usd s))))))
