(ns hyperopen.account.late-balance-refresh-test
  "Balances and orders asked for after an order or a claim. The store holds those of
  the shown account only, and that may be another one by the time they arrive."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.default :as api]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.order.effects.spot-refresh :as spot-refresh]
            [hyperopen.referrals.effects :as referrals-effects]
            [hyperopen.runtime.effect-adapters.referrals :as referrals-adapters]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.test-support.async :as async-support]))

(def ^:private wallet "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def ^:private subaccount "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
(def ^:private trader "0xcccccccccccccccccccccccccccccccccccccccc")

(def ^:private own-account
  {:wallet {:address wallet}
   :spot {:clearinghouse-state {:balances []}
          :loading-balances? false}
   :perp-dex-clearinghouse {"xyz" {}}})

(def ^:private subaccount-selected
  (assoc-in own-account [:account-context :subaccounts]
            {:selected-address subaccount
             :rows [{:sub-account-user subaccount :master wallet}]}))

(def ^:private watching-a-trader
  (assoc-in own-account [:account-context :spectate-mode] {:active? true :address trader}))

(def ^:private refreshes
  {"spot balances after an order"
   #(spot-refresh/refresh-spot-clearinghouse-snapshot! %1 %2 {})

   "open orders after an order"
   #(@#'order-effects/refresh-open-orders-snapshot! %1 %2 nil {})

   "perps after an order"
   #(@#'order-effects/refresh-default-clearinghouse-snapshot! %1 %2 {})

   "a venue's perps after an order"
   #(@#'order-effects/refresh-perp-dex-clearinghouse-snapshot! %1 %2 "xyz" {})

   "spot balances after a claim"
   (fn [store address]
     (with-redefs [referrals-effects/api-submit-referral-mutation!
                   (fn [{:keys [refresh-spot-balances!]}]
                     (refresh-spot-balances! store address))]
       (referrals-adapters/api-claim-referral-rewards-effect nil store {:owner address})))})

(def ^:private leaves-no-trace-of-a-failure #{"perps after an order"})

(defn- answered
  "The store after `refresh!` for `address`, with `before` shown at first and `after`
  when what `answer!` promises arrives. The same state means that nothing changed."
  [refresh! address before after answer!]
  (let [store (atom before)
        refreshed (with-redefs [api/request-spot-clearinghouse-state!
                                (fn
                                  ([_address] (answer!))
                                  ([_address _opts] (answer!)))
                                api/request-clearinghouse-state!
                                (fn
                                  ([_address _dex] (answer!))
                                  ([_address _dex _opts] (answer!)))
                                api/request-frontend-open-orders!
                                (fn
                                  ([_address] (answer!))
                                  ([_address _opts] (answer!)))]
                    (refresh! store address))]
    (when-not (= before after)
      (reset! store after))
    (-> (js/Promise.resolve refreshed)
        (.catch (fn [_] nil))
        (.then (fn [_] @store)))))

(deftest what-arrives-late-stays-out-of-another-account-test
  (async done
    (let [log! telemetry/log!
          finish! (fn []
                    (set! telemetry/log! log!)
                    (done))]
      (set! telemetry/log! (fn [& _] nil))
      (-> (js/Promise.all
           (into-array
            (for [[refresh refresh!] refreshes
                  [label address before after own?]
                  [["still shown" wallet own-account own-account true]
                   ["the subaccount's own" subaccount subaccount-selected subaccount-selected true]
                   ["a subaccount selected since" wallet own-account subaccount-selected false]
                   ["the wallet's own account again" subaccount subaccount-selected own-account false]
                   ["a trader watched since" wallet own-account watching-a-trader false]
                   ["never shown" wallet subaccount-selected subaccount-selected false]]
                  [outcome answer!] [["arrive" #(js/Promise.resolve {:balances [{:coin "USDC"}]})]
                                     ["fail" #(js/Promise.reject (js/Error. "refused"))]]]
              (.then (answered refresh! address before after answer!)
                     (fn [state]
                       (testing (str refresh " " outcome ": " label)
                         (is (= (and own?
                                     (or (= "arrive" outcome)
                                         (not (leaves-no-trace-of-a-failure refresh))))
                                (not= after state)))))))))
          (.then finish!)
          (.catch (async-support/unexpected-error finish!))))))
