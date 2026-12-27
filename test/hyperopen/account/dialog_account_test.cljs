(ns hyperopen.account.dialog-account-test
  "A dialog that was filled in for one account sends nothing for another one."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.outcomes.application.merge-actions :as merge-actions]
            [hyperopen.staking.actions :as staking-actions]
            [hyperopen.test-support.press :as press]
            [hyperopen.vaults.actions :as vault-actions]))

(def ^:private owner "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")
(def ^:private owner-as-the-wallet-writes-it "0xABCDEFabcdefABCDEFabcdefABCDEFabcdefABCD")
(def ^:private other-owner "0x2222222222222222222222222222222222222222")
(def ^:private subaccount "0x5555555555555555555555555555555555555555")
(def ^:private vault "0x3333333333333333333333333333333333333333")
(def ^:private validator "0x4444444444444444444444444444444444444444")

(defn- loaded-staking
  [address]
  {:account-address address
   :loaded-for {:spot-state address :delegator-summary address :delegations address}
   :spot-state {:balances [{:coin "HYPE" :available 100}]}
   :delegator-summary {:undelegated 50}
   :delegations [{:validator validator :amount 40}]})

(defn- connected-with
  [state address]
  (-> state
      (assoc-in [:wallet :address] address)
      (assoc :staking (loaded-staking (some-> address str/lower-case)))))

(defn- with-subaccount
  [state selected]
  (assoc state :account-context
         {:subaccounts {:selected-address selected
                        :rows [{:sub-account-user subaccount :master owner}]}}))

(def ^:private page
  (-> {:router {:path (str "/vaults/" vault)}
       :account {:mode :classic}
       :webdata2 {:clearinghouseState {:withdrawable "900"}}
       :vaults {:details-by-address {vault {:name "First" :allow-deposits? true}}}
       :staking-ui {:deposit-amount "1"
                    :withdraw-amount "2"
                    :delegate-amount "3"
                    :undelegate-amount "4"
                    :selected-validator validator}}
      (connected-with owner)
      (with-subaccount nil)))

(defn- staking-form
  [popover submit effect-id]
  {:open! #(press/press! % {} staking-actions/open-staking-action-popover popover)
   :submit submit
   :effect-id effect-id
   :error-path [:staking-ui :form-error]
   :way-out "Close this window and open it again."})

(def ^:private dialogs
  {"vault transfer"
   {:open! (fn [store]
             (press/press! store {} vault-actions/open-vault-transfer-modal vault :deposit)
             (press/press! store {} vault-actions/set-vault-transfer-amount "5"))
    :submit vault-actions/submit-vault-transfer
    :effect-id :effects/api-submit-vault-transfer
    :error-path [:vaults-ui :vault-transfer-modal :error]
    :way-out "Close this window and open it again."}

   "transfer to staking"
   (staking-form :transfer staking-actions/submit-staking-deposit :effects/api-submit-staking-deposit)

   "transfer from staking"
   (staking-form :transfer staking-actions/submit-staking-withdraw :effects/api-submit-staking-withdraw)

   "stake"
   (staking-form :stake staking-actions/submit-staking-delegate :effects/api-submit-staking-delegate)

   "unstake"
   (staking-form :unstake staking-actions/submit-staking-undelegate :effects/api-submit-staking-undelegate)

   "merge"
   {:open! (fn [store]
             (press/press! store {} order-actions/set-outcome-ticket-entry
                           {:merge {:coins ["#270370" "#270371"] :pairs "40"}})
             (press/press! store {} order-actions/set-outcome-ticket-entry {:merge-pairs "10"}))
    :submit #(merge-actions/submit-outcome-merge % {:outcome-id 27037 :pairs 10})
    :effect-id :effects/api-submit-outcome-merge
    :error-path [:outcome-ticket :merge :error]
    :way-out "Choose Merge pairs again."}})

(defn- sends?
  [state {:keys [submit effect-id]}]
  (boolean (some #(= effect-id (first %)) (submit state))))

(defn- opened
  ([dialog]
   (opened dialog page))
  ([{:keys [open!]} state]
   (let [store (atom state)]
     (open! store)
     store)))

(def ^:private switches
  {"another wallet" #(connected-with % other-owner)
   "a subaccount" #(with-subaccount % subaccount)})

(deftest a-dialog-sends-for-the-account-it-was-opened-for-test
  (doseq [[dialog spec] dialogs]
    (testing dialog
      (is (sends? @(opened spec) spec)))))

(deftest a-dialog-sends-nothing-for-another-account-test
  (doseq [[dialog {:keys [submit error-path way-out open!] :as spec}] dialogs
          [switch change] switches]
    (testing (str dialog ", " switch)
      (let [store (opened spec)]
        (swap! store change)
        (is (not (sends? @store spec)))
        (press/press! store {} submit)
        (is (= (str "The account was changed. Nothing was sent. " way-out)
               (get-in @store error-path)))
        (open! store)
        (if (and (= "vault transfer" dialog) (= "a subaccount" switch))
          (testing "opened again it says that the main account has to be selected"
            (press/press! store {} submit)
            (is (not (sends? @store spec)))
            (is (str/starts-with? (get-in @store error-path) "Switch to your main account"))
            (testing "and works once that and the dialog are"
              (swap! store with-subaccount nil)
              (open! store)
              (is (sends? @store spec))))
          (testing "until it is opened again"
            (is (sends? @store spec))))))))

(deftest a-dialog-works-again-once-its-account-is-back-test
  (doseq [[dialog spec] dialogs]
    (testing dialog
      (let [store (opened spec)]
        (swap! store connected-with other-owner)
        (swap! store connected-with owner-as-the-wallet-writes-it)
        (is (sends? @store spec))))))

(deftest a-vault-dialog-opened-without-a-wallet-stays-with-the-account-that-used-it-first-test
  (doseq [[label use-it] {"an amount" #(vault-actions/set-vault-transfer-amount % "7")
                          "all of it" #(vault-actions/set-vault-transfer-withdraw-all % true)}]
    (testing label
      (let [spec (get dialogs "vault transfer")
            store (opened spec (connected-with page nil))]
        (swap! store connected-with owner)
        (press/press! store {} use-it)
        (is (sends? @store spec))
        (swap! store connected-with other-owner)
        (is (not (sends? @store spec)))))))

(deftest a-dialog-opened-without-a-wallet-belongs-to-the-first-one-test
  (doseq [[dialog spec] dialogs]
    (testing dialog
      (let [store (opened spec (connected-with page nil))]
        (swap! store connected-with owner)
        (is (sends? @store spec))))))
