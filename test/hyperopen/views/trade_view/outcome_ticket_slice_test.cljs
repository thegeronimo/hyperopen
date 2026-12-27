(ns hyperopen.views.trade-view.outcome-ticket-slice-test
  "The order-form panel sees a slice of the state. These tests play an outcome market's
  ticket through that slice, as the Trade page does."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.outcomes.application.exit-actions :as exit-actions]
            [hyperopen.outcomes.test-support.fixture :as fixture]
            [hyperopen.test-support.press :as press]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade.outcome-ticket-vm :as ticket-vm]))

(def ^:private slice @#'trade-view/order-form-view-state)

(def ^:private owner "0x1111111111111111111111111111111111111111")
(def ^:private subaccount "0x2222222222222222222222222222222222222222")

(def ^:private coins ["#270370" "#270371"])

(def ^:private market
  (markets/market-with-selected-outcome-coin
   (some #(when (= "outcome:27037" (:key %)) %)
         (markets/build-outcome-markets fixture/outcome-meta fixture/asset-ctxs))
   "#270370"))

(def ^:private page
  {:active-asset "#270370"
   :active-market market
   :asset-selector {:market-by-key {"outcome:27037" market}}
   :wallet {:address owner :connected? true}
   :spot {:clearinghouse-state {:balances [{:coin "+270370" :total "122.0" :entryNtl "99.92"}
                                           {:coin "+270371" :total "40.0" :entryNtl "7.0"}]}}})

(def ^:private with-subaccount
  (assoc page :account-context
         {:subaccounts {:selected-address subaccount
                        :rows [{:sub-account-user subaccount :master owner}]}}))

(defn- shown
  ([state] (shown state {:size "" :price ""}))
  ([state form]
   (ticket-vm/ticket-model (slice state)
                           {:side :buy :type :limit :form form
                            :size-input-mode :quote :size-display ""}
                           (js/Date.UTC 2026 10 9 16 25))))

(defn- after
  [state action & args]
  (let [store (atom state)]
    (apply press/press! store {} action args)
    @store))

(def ^:private opened-in-the-ticket
  #(after % order-actions/set-outcome-ticket-entry {:merge {:coins coins :pairs "40"}}))

(deftest merge-pairs-opens-from-the-ticket-and-from-the-outcomes-tab-test
  (is (= :buy (:mode (shown page))))
  (is (true? (:can-merge? (shown page))))
  (doseq [[from open] {"the ticket" opened-in-the-ticket
                       "the Outcomes tab" #(after % exit-actions/merge-outcome-pairs
                                                  "outcome:27037" (first coins) (second coins) 40)}]
    (testing from
      (let [{:keys [mode merge]} (shown (open page))]
        (is (= :merge mode))
        (is (= "40" (:pairs-text merge)))
        (is (= {:outcome-id 27037 :pairs 40} (:submit-args merge)))
        (is (false? (:submit-blocked? merge)))))))

(deftest what-is-typed-in-the-merge-ticket-is-shown-test
  (let [typed (-> page
                  opened-in-the-ticket
                  (after order-actions/set-outcome-ticket-entry {:merge-pairs "7"}))]
    (is (= "7" (get-in (shown typed) [:merge :pairs-text])))
    (is (= 7 (get-in (shown typed) [:merge :pairs])))
    (is (= "No." (get-in (shown (assoc-in typed [:outcome-ticket :merge :error] "No.")) [:merge :error])))
    (is (= :buy (:mode (shown (after typed order-actions/set-outcome-ticket-entry {:side :buy})))))))

(deftest a-merge-under-way-is-shown-as-such-in-a-ticket-opened-again-test
  (doseq [[account state] {"the main account" page
                           "a subaccount" with-subaccount}]
    (testing account
      (let [sent (requests/begin state :outcome-merge 27037 {:token :merge :since-ms 1})
            merge (:merge (shown (opened-in-the-ticket sent)))]
        (is (true? (:submitting? merge)))
        (is (true? (:submit-blocked? merge)))
        (is (false? (:submitting? (:merge (shown (opened-in-the-ticket state)))))))))
  (testing "another account's merge holds nobody up"
    (let [sent (requests/begin page :outcome-merge 27037 {:token :merge :since-ms 1})
          other (assoc with-subaccount :account-requests (:account-requests sent))]
      (is (false? (:submitting? (:merge (shown (opened-in-the-ticket other))))))))
  (testing "nothing is opened by a merge under way"
    (is (= :buy (:mode (shown (requests/begin page :outcome-merge 27037 {:token :merge :since-ms 1})))))))

(deftest exits-are-priced-at-the-rates-of-the-account-test
  (let [discounted (assoc-in page [:portfolio :user-fees]
                             {:userSpotCrossRate "0.0005" :userSpotAddRate "0.0002"})
        net #(get-in (shown (opened-in-the-ticket %)) [:merge :net])]
    (is (< (js/Math.abs (- 39.944 (net page))) 1e-9))
    (is (< (js/Math.abs (- 39.96 (net discounted))) 1e-9))))

(deftest a-typed-limit-keeps-its-dot-test
  (let [typed (after page order-actions/set-outcome-ticket-entry {:limit-cents "68."})]
    (is (= "68." (:limit-cents-text (shown typed (:order-form typed)))))))

(deftest other-markets-are-not-redrawn-for-an-outcome-ticket-test
  (let [perp (assoc page :active-asset "BTC" :active-market {:coin "BTC" :market-type :perp})]
    (is (= (slice perp)
           (slice (-> perp
                      (assoc :outcome-ticket {:limit-cents-text "68." :merge {:coins coins :pairs "40"}})
                      (assoc-in [:portfolio :user-fees] {:userSpotCrossRate "0.0005"})))))))
