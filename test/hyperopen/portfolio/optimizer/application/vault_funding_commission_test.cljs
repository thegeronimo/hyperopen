(ns hyperopen.portfolio.optimizer.application.vault-funding-commission-test
  "A vault withdrawal pays out net of the leader's commission on its profit,
   so a rebalance plans deposits only from what will actually arrive: never
   more than the new cash plus each withdrawal's net."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.vault-funding.model :as model]
            [hyperopen.portfolio.optimizer.application.vault-funding.plan :as plan]
            [hyperopen.portfolio.optimizer.application.vault-funding.run :as run]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private owner "0x9999999999999999999999999999999999999999")
(def ^:private va "0x1111111111111111111111111111111111111111")
(def ^:private vb "0x2222222222222222222222222222222222222222")
(def ^:private now 1800000000000)
(def ^:private signature {:input-signature "sig-1" :scenario-id nil})

(defn- state-with [details-for-a]
  (-> {:wallet {:address owner :agent {:status :ready}}
       :router {:path "/portfolio/optimize/draft"}
       :account {:mode :classic}
       :webdata2 {:clearinghouseState {:withdrawable "0"}}
       :vaults {:user-equities [{:vault-address va :equity 1000}]
                :user-equity-by-address {va {:vault-address va :equity 1000 :locked-until-ms nil}}
                :user-equities-for-address owner
                :details-by-address (if details-for-a {va details-for-a} {})}}
      (assoc-in contracts/last-successful-run-path
                {:request-signature signature
                 :result {:status :solved
                          :instrument-ids [(str "vault:" va) (str "vault:" vb)]
                          :target-weights [0 1]
                          :labels-by-instrument {(str "vault:" va) "Alpha" (str "vault:" vb) "Beta"}}})
      (assoc-in contracts/run-state-path {:status :succeeded :request-signature signature})))

(defn- funding [state]
  (model/funding-model state (get-in state contracts/last-successful-run-result-path) now))

(defn- deposits [f]
  (reduce + 0 (keep #(when (= :deposit (:kind %)) (:usd %)) (get-in f [:plan :steps]))))

(deftest a-rebalance-deposits-only-what-the-withdrawal-nets-test
  (testing "the audit case: 1,000 out of a vault half profit at a 10% profit share nets 950"
    (let [f (funding (state-with {:leader-commission 0.1
                                  :follower-state {:user owner :vault-equity 1000 :pnl 500}}))]
      (is (= 1000 (get-in f [:plan :totals :withdraw])))
      (is (= 50 (get-in f [:plan :totals :commission])))
      (is (<= (deposits f) 950))
      (is (= 950 (deposits f)))
      (is (:ready? f))))
  (testing "without this wallet's follower state the whole withdrawal counts as profit"
    (let [f (funding (state-with {:leader-commission 0.1}))]
      (is (= 900 (deposits f)))))
  (testing "a percent-valued profit share reads the same"
    (let [f (funding (state-with {:leader-commission 10
                                  :follower-state {:user owner :vault-equity 1000 :pnl 500}}))]
      (is (= 950 (deposits f)))))
  (testing "another wallet's follower state is not used"
    (let [f (funding (state-with {:leader-commission 0.1
                                  :follower-state {:user va :vault-equity 1000 :pnl 0}}))]
      (is (= 900 (deposits f)))))
  (testing "the vault's own leader pays no commission"
    (let [f (funding (state-with {:leader owner :leader-commission 0.1}))]
      (is (= 1000 (deposits f)))))
  (testing "the sheet's fresh read wins over the loaded details"
    (let [f (funding (assoc-in (state-with {:leader-commission 0.1})
                               (conj contracts/ui-vault-funding-path :limits)
                               {:status :ready :by-address {va {:withdraw-fee 0.02}}}))]
      (is (= 980 (deposits f))))))

(deftest a-run-knows-what-the-leader-keeps-test
  (let [f (funding (state-with {:leader-commission 0.1
                                :follower-state {:user owner :vault-equity 1000 :pnl 500}}))]
    (is (= [[:withdraw 1000 50] [:deposit 950 nil]]
           (map (juxt :kind :usd :commission) (run/rows-from-plan (:plan f))))
        "what a plan has left is worked out from it")))

(deftest an-unknown-profit-share-blocks-the-withdrawal-test
  (let [f (funding (state-with nil))]
    (is (= "Couldn't read Alpha's leader commission. Close and reopen to retry." (:block f)))
    (is (false? (:ready? f)))
    (is (zero? (deposits f)) "nothing is planned from proceeds of unknown size")))

(deftest withdraw-fee-reads-the-wallets-own-profit-test
  (is (= 0.05 (model/withdraw-fee {:leader-commission 0.1 :follower-state {:user owner :vault-equity 1000 :pnl 500}} owner)))
  (is (= 0 (model/withdraw-fee {:leader-commission 0.1 :follower-state {:user owner :vault-equity 1000 :pnl -200}} owner))
      "a position at a loss pays no commission")
  (is (nil? (model/withdraw-fee {} owner)))
  (is (= 0.05 (:withdraw-fee (model/deposit-limit {:leader-commission 0.1
                                                   :follower-state {:user owner :vault-equity 1000 :pnl 500}}
                                                  owner)))))

(deftest the-planner-conserves-net-cash-test
  (let [p (plan/build-plan {:targets [{:address va :weight 0} {:address vb :weight 0.5} {:address owner :weight 0.5}]
                            :holdings {va {:equity 2000 :withdraw-fee 0.1}}
                            :amount 300 :available 300 :now-ms now})]
    (is (= 200 (get-in p [:totals :commission])))
    (is (<= (get-in p [:totals :deposit]) (+ 300 (- 2000 200))))
    (is (= 2100 (get-in p [:totals :deposit])))))
