(ns hyperopen.views.portfolio.vm.total-equity-arrival-test
  "While an account loads, Total Equity is unknown or complete, whatever order
   its answers arrive in."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.account :as account-endpoints]
            [hyperopen.api.projections :as api-projections]
            [hyperopen.api.projections.borrow-lend :as borrow-lend-projections]
            [hyperopen.funding.test-support.hyperevm-transfer :as fixture]
            [hyperopen.startup.runtime.account-state :as account-state]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.account-info.projections.hyperevm-funds :as hyperevm-funds]
            [hyperopen.views.portfolio.funds-locations :as funds-locations]
            [hyperopen.views.portfolio.test-support :as portfolio-support]
            [hyperopen.views.portfolio.vm :as portfolio-vm]))

(def ^:private loaded-account
  (fixture/state))

(def ^:private signed-in
  "The page right after a change of account: only HyperEVM has answered."
  (-> portfolio-support/sample-state
      (merge (select-keys loaded-account [:wallet :spot :asset-selector]))
      account-state/reset-account-surface-state
      (assoc :router {:path "/portfolio"}
             :hyperevm (:hyperevm loaded-account)
             :borrow-lend {})))

(defn- account-type
  [raw]
  #(api-projections/apply-user-abstraction-snapshot
    % fixture/owner {:mode (account-endpoints/normalize-user-abstraction-mode raw)
                     :abstraction-raw raw}))

(def ^:private answers
  {:spot #(api-projections/apply-spot-balances-success
           % (get-in loaded-account [:spot :clearinghouse-state]))
   :perps #(api-projections/apply-default-clearinghouse-success
            % (get-in loaded-account [:webdata2 :clearinghouseState]))
   :vaults #(-> %
                (api-projections/begin-user-vault-equities-load fixture/owner)
                (api-projections/apply-user-vault-equities-success fixture/owner [{:equity-raw "500"}]))
   :lending #(-> %
                 (borrow-lend-projections/apply-borrow-lend-reserves-success
                  [{:token 0 :oracle-px 1 :ltv 0}])
                 (borrow-lend-projections/apply-borrow-lend-user-state-success
                  fixture/owner {:positions [{:token 0 :supplied 250}]}))})

(defn- shown
  [state]
  (hyperevm-funds/reset-hyperevm-funds-cache!)
  (derived-cache/reset-derived-cache!)
  (portfolio-vm/reset-portfolio-vm-cache!)
  (reset! portfolio-vm/last-metrics-request nil)
  (let [{:keys [summary]} (portfolio-vm/portfolio-vm state)]
    {:total (:total-equity summary)
     :strip (:total (funds-locations/funds-locations-model state summary))}))

(defn- after
  [& arrived]
  (reduce #(%2 %1) signed-in arrived))

(def ^:private balances
  (vals answers))

(def ^:private complete-total
  (memoize
   (fn [raw]
     (:total (shown (apply after (account-type raw) balances))))))

(deftest the-type-of-an-account-decides-its-total-test
  (is (number? (complete-total "default")))
  (is (number? (complete-total "unifiedAccount")))
  (is (< (js/Math.abs (- (complete-total "default")
                         (complete-total "unifiedAccount")
                         (+ 800 250)))
         1e-6)
      "a unified account's perps collateral and lending are part of its spot balance")
  (is (= (complete-total "unifiedAccount") (complete-total "portfolioMargin"))))

(defn- total-holds?
  [raw order]
  (let [needed (cond-> #{:type :spot :vaults}
                 (= "default" raw) (conj :perps :lending))
        answer (assoc answers :type (account-type raw))]
    (loop [state signed-in
           arrived #{}
           left order]
      (let [{:keys [total strip]} (shown state)
            complete? (every? arrived needed)]
        (cond
          (not= total (when complete? (complete-total raw))) false
          (not= (and complete? (contains? arrived :perps)) (:known? strip)) false
          (empty? left) complete?
          :else (recur ((get answer (first left)) state)
                       (conj arrived (first left))
                       (rest left)))))))

(deftest a-loading-account-never-shows-a-partial-total-property-test
  (let [result (tc/quick-check
                80
                (prop/for-all [raw (gen/elements ["default" "unifiedAccount"])
                               order (gen/shuffle [:type :spot :perps :vaults :lending])]
                  (total-holds? raw order)))]
    (is (true? (:pass? result)) (pr-str (get-in result [:shrunk :smallest])))))

(deftest an-account-whose-type-could-not-be-read-counts-as-classic-test
  (let [failed #(api-projections/apply-user-abstraction-error % fixture/owner (js/Error. "offline"))
        waiting (apply after balances)]
    (is (nil? (:total (shown waiting))))
    (is (= "Balances loading" (get-in (shown waiting) [:strip :status-text]))
        "the vault balances are known")
    (is (= (complete-total "default") (:total (shown (failed waiting)))))
    (is (= (complete-total "unifiedAccount")
           (:total (shown ((account-type "unifiedAccount") (failed waiting)))))
        "a later answer still counts")))

(deftest a-failed-balance-read-leaves-the-total-unknown-test
  (let [without-spot (after (account-type "default") (:perps answers) (:vaults answers) (:lending answers)
                            #(api-projections/apply-spot-balances-error % (js/Error. "offline")))]
    (is (nil? (:total (shown without-spot))))
    (is (= "HyperCore balances unavailable" (get-in (shown without-spot) [:strip :status-text])))))

(deftest a-unified-account-with-dollars-needs-no-perps-state-test
  (let [unified (account-type "unifiedAccount")
        without-perps (apply after unified (vals (dissoc answers :perps)))]
    (is (= (complete-total "unifiedAccount") (:total (shown without-perps))))
    (is (nil? (:total (shown (update-in without-perps [:spot :clearinghouse-state :balances]
                                        (partial filterv #(not= "USDC" (:coin %)))))))
        "without USDC its collateral is read from the perps state")
    (is (nil? (:total (shown (apply after (account-type "default") (vals (dissoc answers :perps)))))))))

(deftest a-coin-without-a-price-does-not-hide-the-total-test
  (let [without-prices (assoc-in (apply after (account-type "unifiedAccount") balances)
                                 [:asset-selector :market-by-key] {})]
    (is (= (+ 2105.4 500) (:total (shown without-prices)))
        "the market list that brings the prices can take seconds longer")))

(deftest a-page-with-no-account-totals-nothing-test
  (is (= 0 (:total (shown (dissoc signed-in :wallet))))))

(deftest a-change-of-account-hides-the-previous-total-test
  (let [state (apply after (account-type "default") balances)]
    (is (number? (:total (shown state))))
    (is (nil? (:total (shown (account-state/reset-account-surface-state state)))))))
