(ns hyperopen.margin-rec.intent-once-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.actions :as actions]
            [hyperopen.margin-rec.batch-plan :as batch-plan]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.margin-rec.test-support :as support :refer [btc tsm]]
            [hyperopen.test-support.press :as press]))

(def ^:private now 1700000000000)

(def ^:private order
  "An order for one more TSM, sent while the account held 100."
  {:position-key tsm :coin "xyz:TSM" :dex "xyz"
   :size-before 100 :expected-size 101
   :target-equity nil :max-add 500 :source :trade})

(defn- with-order
  ([state]
   (with-order state order))
  ([state fields]
   (assoc-in state
             (conj margin-rec-state/intents-path (:position-key fields))
             (margin-rec-state/make-intent (account-requests/for-this-account state fields)
                                           now))))

(defn- holding
  "The account after its TSM position came to `size`."
  ([size]
   (holding (support/account-at-risk now) size))
  ([state size]
   (-> state
       (support/with-account-data (+ now 1000)
         (assoc support/positions :tsm {:size size :margin 40}))
       (support/with-recommendations 50))))

(defn- pass!
  ([store sent]
   (pass! store sent (+ now 5000)))
  ([store sent now-ms]
   (press/press! store (support/recording sent now-ms) actions/margin-rec-process-intents now-ms)))

(defn- topups
  "What the passes over `state` send."
  [state]
  (let [store (atom state)
        sent (atom [])]
    (pass! store sent)
    (pass! store sent (+ now 6000))
    @sent))

(defn- intent
  [state]
  (get-in state (conj margin-rec-state/intents-path tsm)))

(deftest a-refused-order-is-not-followed-by-a-topup-test
  (testing "the size is within the tolerance before anything was filled"
    (is (= [] (topups (with-order (holding 100)))))
    (is (= [] (topups (with-order (holding -100) (assoc order :size-before -100))))))
  (testing "a position that was reduced meanwhile did not get the order"
    (is (= [] (topups (with-order (holding 99.5))))))
  (testing "a filled order gets one top-up"
    (is (= [[tsm 50]] (topups (with-order (holding 101)))))
    (is (= [[tsm 50]] (topups (with-order (holding -101) (assoc order :size-before -100)))))
    (is (= [[tsm 50]] (topups (with-order (holding 101)
                                (assoc order :size-before 0)))))))

(deftest an-order-without-its-account-or-the-size-before-it-gets-no-topup-test
  (doseq [missing [:charged-account :size-before]]
    (testing missing
      (let [store (atom (update-in (with-order (holding 101))
                                   (conj margin-rec-state/intents-path tsm)
                                   dissoc missing))
            sent (atom [])]
        (pass! store sent)
        (is (= :pending (:status (intent @store))))
        (pass! store sent (+ now margin-rec-state/intent-ttl-ms))
        (is (= :expired (:status (intent @store))))
        (is (= [] @sent))))))

(deftest an-order-of-another-account-is-dropped-for-good-test
  (let [store (atom (-> (support/account-at-risk now)
                        support/select-subaccount
                        with-order
                        support/select-master
                        (holding 101)))
        sent (atom [])]
    (pass! store sent)
    (is (= [] @sent))
    (is (= [:skipped :account-changed] ((juxt :status :skip-reason) (intent @store))))
    (swap! store support/select-subaccount)
    (pass! store sent (+ now 6000))
    (is (= [] @sent))))

(deftest an-order-waits-while-another-account-is-looked-at-test
  (doseq [[view look-away look-back]
          [["spectating" #(support/spectate % true) #(support/spectate % false)]
           ["a trader's page"
            #(assoc-in % [:router :path] "/portfolio/trader/0x5555555555555555555555555555555555555555")
            #(assoc-in % [:router :path] "/portfolio")]]]
    (testing view
      (let [store (atom (look-away (with-order (holding 101))))
            sent (atom [])]
        (pass! store sent)
        (is (= [] @sent))
        (is (= :pending (:status (intent @store))))
        (swap! store look-back)
        (pass! store sent (+ now 6000))
        (is (= [[tsm 50]] @sent))))))

(deftest an-order-of-a-subaccount-waits-while-the-list-is-read-again-test
  (let [store (atom (-> (support/account-at-risk now)
                        support/select-subaccount
                        (holding 101)
                        with-order))
        rows (get-in @store [:account-context :subaccounts :rows])
        sent (atom [])]
    (swap! store assoc-in [:account-context :subaccounts :rows] [])
    (pass! store sent)
    (is (= [] @sent))
    (is (= :pending (:status (intent @store))))
    (swap! store assoc-in [:account-context :subaccounts :rows] rows)
    (pass! store sent (+ now 6000))
    (is (= [[tsm 50]] @sent))))

(defn- offered
  [state]
  (mapv :position-key (:batch-candidates (batch-plan/ui-slice state))))

(defn- apply-batch!
  [store sent now-ms]
  (press/press! store {} actions/toggle-margin-rec-batch-panel)
  (press/press! store (support/recording sent now-ms) actions/apply-margin-rec-batch))

(deftest an-automatic-topup-and-the-panel-know-of-each-other-test
  (testing "the panel does not offer what was just topped up automatically"
    (let [store (atom (with-order (holding 101)))
          sent (atom [])]
      (pass! store sent)
      (is (= [btc] (offered @store)))
      (apply-batch! store sent (+ now 6000))
      (is (= [[tsm 50] [btc 50]] @sent))))
  (testing "an automatic top-up waits for the data that include the one from the panel"
    (let [store (atom (with-order (holding 101)))
          sent (atom [])
          funded (fn [state]
                   (-> state
                       (support/with-account-data (+ now 30000)
                         (assoc support/positions :tsm {:size 101 :margin 90}))
                       (support/with-recommendations 20)))]
      (apply-batch! store sent now)
      (is (= [[tsm 50] [btc 50]] @sent))
      (pass! store sent)
      (is (= 2 (count @sent)))
      (is (= :pending (:status (intent @store))))
      (swap! store funded)
      (pass! store sent (+ now 30000))
      (is (= [tsm 20] (last @sent)) "Only what is still missing is added."))))

(deftest an-automatic-topup-waits-for-the-answer-of-another-one-test
  (let [store (atom (account-requests/begin (with-order (holding 101))
                                            :margin support/tsm-asset
                                            {:token :manual :since-ms now}))
        sent (atom [])]
    (pass! store sent)
    (is (= :pending (:status (intent @store))))
    (swap! store account-requests/finish :manual)
    (pass! store sent (+ now 6000))
    (is (= [[tsm 50]] @sent))))

(deftest an-intent-keeps-the-account-and-the-size-before-the-order-test
  (let [state (support/select-subaccount (support/account-at-risk now))
        account {:owner support/master :vault support/subaccount}]
    (is (= {:size-before 100 :charged-account account}
           (select-keys (margin-rec-state/make-intent-draft
                         (account-requests/for-this-account state order))
                        [:size-before :charged-account])
           (select-keys (account-requests/for-this-account
                         state (margin-rec-state/make-intent-draft order))
                        [:size-before :charged-account])))))

(deftest the-size-before-an-order-is-known-only-with-the-data-of-its-dex-test
  (let [state (holding -100)
        row (fn [coin] {:status :ready :instrument-type :perp :coin coin
                        :side :sell :quantity 1 :delta-notional-usd -10})]
    (is (= -100 (margin-rec-state/size-before state "xyz:TSM")))
    (is (= 0 (margin-rec-state/size-before state "xyz:NVDA")))
    (is (nil? (margin-rec-state/size-before state "abc:OIL")))
    (is (nil? (margin-rec-state/size-before (dissoc state :webdata2) "BTC")))
    (testing "the legs of an optimizer run carry it"
      (is (= [["xyz:TSM" -100] ["abc:OIL" nil]]
             (map (juxt :coin :size-before)
                  (margin-rec-state/isolated-execution-legs state (map row ["xyz:TSM" "abc:OIL"]))))))))
