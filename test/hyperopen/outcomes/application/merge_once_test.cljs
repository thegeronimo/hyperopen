(ns hyperopen.outcomes.application.merge-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.outcomes.application.merge-actions :as merge-actions]
            [hyperopen.outcomes.application.merge-effects :as merge-effects]
            [hyperopen.outcomes.test-support.fixture :as fixture]
            [hyperopen.runtime.effect-adapters.common :as common]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]
            [hyperopen.views.trade.outcome-ticket-vm :as ticket-vm]))

(def ^:private coins ["#270370" "#270371"])
(def ^:private other-coins ["#270380" "#270381"])

(def ^:private unknown-outcome-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private page
  {:active-asset "#270370"
   :active-market (markets/market-with-selected-outcome-coin
                   (some #(when (= "outcome:27037" (:key %)) %)
                         (markets/build-outcome-markets fixture/outcome-meta fixture/asset-ctxs))
                   "#270370")
   :spot {:clearinghouse-state {:balances [{:coin "+270370" :total "122.0" :entryNtl "99.92"}
                                           {:coin "+270371" :total "40.0" :entryNtl "7.0"}]}}})

(defn- open-ticket!
  [store coins* pairs]
  (press/press! store {} order-actions/set-outcome-ticket-entry {:merge {:coins coins* :pairs "40"}})
  (press/press! store {} order-actions/set-outcome-ticket-entry {:merge-pairs pairs}))

(defn- ticket
  [store]
  (get-in @store [:outcome-ticket :merge]))

(defn- shown
  [store]
  (:merge (ticket-vm/ticket-model @store
                                  {:side :buy :type :market :form {:size "" :price ""}
                                   :size-input-mode :quote :size-display ""}
                                  (js/Date.UTC 2026 10 9 16 25))))

(defn- toast
  [store]
  ((juxt :kind :message) (get-in @store [:ui :toast])))

(defn- handlers
  [{:keys [dispatched] :as deps}]
  {:effects/api-submit-outcome-merge
   (fn [_ store request]
     (merge-effects/api-submit-outcome-merge!
      (merge {:store store
              :request request
              :dispatch! (fn [_ _ actions] (some-> dispatched (swap! conj actions)))
              :submit-outcome-merge! trading-api/submit-outcome-merge!
              :exchange-response-error common/exchange-response-error
              :runtime-error-message common/runtime-error-message
              :show-toast! order-adapters/show-order-feedback-toast!}
             (select-keys deps [:dispatch!]))))})

(defn- press-merge!
  [store handlers* args]
  (first (press/press! store handlers* merge-actions/submit-outcome-merge args)))

(def ^:private ten-pairs {:outcome-id 27037 :pairs 10})

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-second-press-merges-nothing-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state page}
      (fn [{:keys [store carried-out]}]
        (open-ticket! store coins "10")
        (is (false? (:submit-blocked? (shown store))))
        (let [run (press-merge! store (handlers {}) ten-pairs)]
          (is (= [] (merge-actions/submit-outcome-merge @store ten-pairs)))
          (press-merge! store (handlers {}) ten-pairs)
          (.then run
                 (fn [_]
                   (is (= 1 (count @carried-out)))
                   (is (= [:success "Merged 10 pairs."] (toast store)))
                   (is (nil? (ticket store)))))))))))

(deftest a-merge-acts-for-the-selected-subaccount-test
  (async done
    (let [subaccount "0x2222222222222222222222222222222222222222"
          selected (assoc page :account-context
                          {:subaccounts {:selected-address subaccount
                                         :rows [{:sub-account-user subaccount :master exchange/owner-address}]}})]
      (finish
       done
       (exchange/in-order
        (fn [[state vault]]
          (exchange/with-exchange
           {:script [:ok] :state state}
           (fn [{:keys [store carried-out]}]
             (open-ticket! store coins "10")
             (.then (press-merge! store (handlers {}) ten-pairs)
                    (fn [_]
                      (is (= [vault] (mapv :vaultAddress @carried-out))))))))
        [[page nil] [selected subaccount]])))))

(deftest a-ticket-that-waits-for-an-answer-merges-nothing-test
  (is (= [] (merge-actions/submit-outcome-merge
             (assoc-in page [:outcome-ticket :merge :submitting?] true)
             ten-pairs))))

(deftest leaving-the-ticket-does-not-lose-the-merge-under-way-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state page}
      (fn [{:keys [store carried-out]}]
        (open-ticket! store coins "10")
        (let [run (press-merge! store (handlers {}) ten-pairs)]
          (press/press! store {} order-actions/set-outcome-ticket-entry {:side :buy})
          (is (nil? (ticket store)))
          (open-ticket! store coins "10")
          (is (true? (:submitting? (shown store))))
          (is (true? (:submit-blocked? (shown store))))
          (is (= [] (merge-actions/submit-outcome-merge @store ten-pairs)))
          (is (= [] (merge-actions/submit-outcome-merge @store {:outcome-id "27037" :pairs "10"})))
          (is (= 2 (count (merge-actions/submit-outcome-merge @store {:outcome-id 27038 :pairs 1})))
              "Another outcome is not held up.")
          (.then run
                 (fn [_]
                   (is (= 1 (count @carried-out)))
                   (is (nil? (ticket store))
                       "Its pairs were counted from the balance before the merge.")))))))))

(deftest an-answer-leaves-the-ticket-of-another-outcome-alone-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [step]
        (exchange/with-exchange
         {:script [step :silent] :state page}
         (fn [{:keys [store]}]
           (open-ticket! store coins "10")
           (let [run (press-merge! store (handlers {}) ten-pairs)]
             (open-ticket! store other-coins "7")
             (press-merge! store (handlers {}) {:outcome-id 27038 :pairs 7})
             (.then run
                    (fn [_]
                      (testing step
                        (is (= other-coins (:coins (ticket store))))
                        (is (= "7" (:pairs (ticket store))))
                        (is (true? (:submitting? (ticket store))))
                        (is (nil? (:error (ticket store)))))))))))
      [:ok :refused]))))

(deftest a-lost-answer-is-not-called-failed-and-the-account-is-read-again-test
  (async done
    (let [dispatched (atom [])]
      (finish
       done
       (exchange/with-exchange
        {:script [:lost] :state page}
        (fn [{:keys [store carried-out]}]
          (open-ticket! store coins "10")
          (.then (press-merge! store (handlers {:dispatched dispatched}) ten-pairs)
                 (fn [_]
                   (is (= 1 (count @carried-out)))
                   (is (= [:error unknown-outcome-message] (toast store)))
                   (is (= (requests/unconfirmed-notice "Merge" unknown-outcome-message)
                          (select-keys (get-in @store [:ui :toast])
                                       [:headline :detail :message :auto-timeout?])))
                   (is (= unknown-outcome-message (:error (shown store))))
                   (is (= [[[:actions/load-user-data exchange/owner-address]]] @dispatched))
                   (is (false? (:submitting? (shown store))))
                   (is (true? (:submit-blocked? (shown store)))
                       "The pairs are gone, so a press by reflex merges nothing.")))))))))

(deftest a-ticket-that-waits-is-freed-after-the-account-was-changed-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:refused] :state page}
      (fn [{:keys [store]}]
        (open-ticket! store coins "10")
        (let [run (press-merge! store (handlers {}) ten-pairs)]
          (swap! store assoc-in [:wallet :address] "0x4444444444444444444444444444444444444444")
          (.then run (fn [_] (is (false? (:submitting? (ticket store))))))))))))

(deftest a-ticket-opened-for-another-account-stays-as-it-is-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state page}
      (fn [{:keys [store]}]
        (open-ticket! store coins "10")
        (let [run (press-merge! store (handlers {}) ten-pairs)]
          (swap! store assoc-in [:wallet :address] "0x4444444444444444444444444444444444444444")
          (open-ticket! store coins "3")
          (.then run (fn [_] (is (= "3" (:pairs (ticket store))))))))))))

(deftest an-error-after-the-success-does-not-call-the-merge-failed-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state page}
      (fn [{:keys [store]}]
        (open-ticket! store coins "10")
        (.then (exchange/outcome-of
                (press-merge! store
                              (handlers {:dispatch! (fn [& _] (throw (js/Error. "boom")))})
                              ten-pairs))
               (fn [_]
                 (is (= [:success "Merged 10 pairs."] (toast store)))
                 (is (nil? (ticket store))))))))))
