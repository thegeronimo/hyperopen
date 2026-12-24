(ns hyperopen.subaccounts.transfer-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.account.requests :as requests]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.effects :as effects]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.test-support.press :as press]
            [hyperopen.views.subaccounts-view :as view]))

(def ^:private owner exchange/owner-address)
(def ^:private desk "0x2222222222222222222222222222222222222222")
(def ^:private ops "0x3333333333333333333333333333333333333333")

(def ^:private unknown-outcome-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private rows
  (for [[label address] [["Desk" desk] ["Ops" ops]]]
    {:name label
     :master owner
     :sub-account-user address
     :clearinghouse-state {:marginSummary {:accountValue "50" :totalMarginUsed "0"}
                           :withdrawable "50"}
     :spot-state {:balances []}}))

(defn- page
  [mode]
  {:wallet {:address owner}
   :spot {:meta {:tokens []}}
   :account-context
   {:subaccounts {:status :loaded
                  :loaded-for-owner owner
                  :selection-loaded? true
                  :owner-mode {:owner owner :mode mode}
                  :owner-snapshot {:owner owner
                                   :loading? false
                                   :clearinghouse-state {:marginSummary {:accountValue "900"
                                                                         :totalMarginUsed "0"}
                                                         :withdrawable "900"}
                                   :spot-state {:balances [{:coin "USDC" :total "900" :hold "0"}]}}
                  :rows (vec rows)
                  :create-name ""}}})

(defn- subaccounts
  [store k]
  (get-in @store [:account-context :subaccounts k]))

(defn- waits?
  [store address]
  (true? (some-> (view/subaccounts-view @store)
                 (hiccup/find-by-data-role (str "subaccounts-transfer-submit-" address))
                 (get-in [1 :disabled]))))

(defn- send-label
  [store address]
  (some-> (view/subaccounts-view @store)
          (hiccup/find-by-data-role (str "subaccounts-transfer-submit-" address))
          hiccup/collect-strings
          first))

(defn- read-list!
  "The reload of the page, with an exchange that answers when `answer` settles."
  [answer]
  (fn [{:keys [store]}]
    (effects/load-subaccounts! {:store store
                                :request-sub-accounts! (fn [_ _] answer)
                                :local-storage-get (constantly nil)})))

(defn- handlers
  [{:keys [toasts dispatched list-answer] :as deps}]
  {:effects/api-transfer-subaccount
   (fn [_ store request]
     (effects/transfer-subaccount!
      (merge {:store store
              :request request
              :show-toast! (fn [_ kind message] (some-> toasts (swap! conj [kind message])))
              :dispatch! (fn [_ _ fx] (some-> dispatched (swap! conj fx)))
              :load-subaccounts! (read-list! (or list-answer (js/Promise.resolve rows)))}
             (select-keys deps [:submit-send-asset! :transfer-sub-account! :dispatch!]))))})

(defn- open-and-fill!
  [store address amount]
  (press/press! store {} actions/start-transfer-subaccount address)
  (press/press! store {} actions/set-subaccount-form-field :transfer-amount amount))

(defn- press-send!
  [store handlers* address]
  (first (press/press! store handlers* actions/submit-transfer-subaccount address)))

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-second-press-sends-nothing-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state (page :classic)}
      (fn [{:keys [store carried-out]}]
        (let [handlers* (handlers {})]
          (open-and-fill! store desk "5")
          (is (= "Send" (send-label store desk)))
          (is (not (waits? store desk)))
          (let [run (press-send! store handlers* desk)]
            (is (= [] (actions/submit-transfer-subaccount @store desk)))
            (is (= "Sending..." (send-label store desk)))
            (is (waits? store desk))
            (press-send! store handlers* desk)
            (.then run
                   (fn [_]
                     (is (= 1 (count @carried-out)))
                     (is (nil? (subaccounts store :transferring-address)))
                     (is (= "" (subaccounts store :transfer-amount))))))))))))

(deftest the-same-press-in-one-frame-sends-one-transfer-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state (page :classic)}
      (fn [{:keys [store carried-out]}]
        (open-and-fill! store desk "5")
        (let [before-the-press @store
              handlers* (handlers {})
              run (press-send! store handlers* desk)]
          (press/perform! store handlers*
                          (actions/submit-transfer-subaccount before-the-press desk))
          (.then run (fn [_] (is (= 1 (count @carried-out)))))))))))

(deftest a-dialog-opened-again-shows-the-transfer-under-way-until-the-list-is-fresh-test
  (async done
    (let [list-answer (press/answer-later)
          toasts (atom [])]
      (finish
       done
       (exchange/with-exchange
        {:script [:ok] :state (page :classic)}
        (fn [{:keys [store carried-out]}]
          (let [handlers* (handlers {:list-answer (:promise list-answer) :toasts toasts})]
            (open-and-fill! store desk "5")
            (let [run (press-send! store handlers* desk)]
              (press/press! store {} actions/cancel-transfer-subaccount)
              (open-and-fill! store desk "5")
              (is (waits? store desk))
              (is (= "Sending..." (send-label store desk)))
              (is (= [] (actions/submit-transfer-subaccount @store desk)))
              (open-and-fill! store ops "5")
              (is (not (waits? store ops)) "Another subaccount is not held up.")
              (open-and-fill! store desk "7")
              (-> (press/soon #(seq @toasts))
                  (.then (fn [_]
                           (is (= [[:success {:headline "Transfer submitted"
                                              :subline "5 USDC from Master Account to Desk"}]]
                                  @toasts)
                               "The result is told before the list has been read again.")
                           (is (= desk (subaccounts store :transferring-address)))
                           (is (= "7" (subaccounts store :transfer-amount))
                               "What was typed after the first transfer stays.")
                           (is (= [] (actions/submit-transfer-subaccount @store desk))
                               "Nothing is sent while the list is still the old one.")
                           ((:resolve! list-answer) rows)
                           run))
                  (.then (fn [_]
                           (is (= 1 (count @carried-out)))
                           (is (not (waits? store desk)))
                           (is (= "7" (subaccounts store :transfer-amount)))
                           (press-send! store handlers* desk)))
                  (.then (fn [_]
                           (is (= 2 (count @carried-out))))))))))))))

(deftest a-list-that-does-not-come-holds-the-next-transfer-up-only-for-seconds-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state (page :classic)}
      (fn [{:keys [store carried-out now]}]
        (let [toasts (atom [])
              handlers* (handlers {:list-answer (js/Promise. (fn [_ _])) :toasts toasts})
              told-at (atom nil)]
          (open-and-fill! store desk "5")
          (press-send! store handlers* desk)
          (open-and-fill! store desk "7")
          (-> (press/soon #(seq @toasts))
              (.then (fn [_]
                       (reset! told-at @now)
                       (is (waits? store desk))
                       (press/soon #(not (waits? store desk)))))
              (.then (fn [free?]
                       (is (true? free?))
                       (is (< 4000 (- @now @told-at) 6000))
                       (is (= "7" (subaccounts store :transfer-amount)))
                       (press-send! store handlers* desk)
                       (press/soon #(= 2 (count @carried-out)))))
              (.then (fn [sent?] (is (true? sent?)))))))))))

(deftest a-refusal-is-told-by-a-toast-and-on-the-page-test
  (async done
    (let [toasts (atom [])]
      (finish
       done
       (exchange/with-exchange
        {:script [:refused] :state (page :classic)}
        (fn [{:keys [store carried-out]}]
          (open-and-fill! store desk "5")
          (.then (press-send! store (handlers {:toasts toasts}) desk)
                 (fn [_]
                   (is (= [[:error "Transfer failed: Insufficient margin."]] @toasts))
                   (is (= "Insufficient margin." (subaccounts store :error)))
                   (is (empty? @carried-out))
                   (open-and-fill! store desk "5")
                   (is (not (waits? store desk)))))))))))

(deftest a-lost-answer-is-not-called-failed-and-the-account-is-read-again-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [mode]
        (let [toasts (atom [])
              dispatched (atom [])]
          (exchange/with-exchange
           {:script [:lost] :state (page mode)}
           (fn [{:keys [store carried-out]}]
             (open-and-fill! store desk "5")
             (.then (press-send! store (handlers {:toasts toasts :dispatched dispatched}) desk)
                    (fn [_]
                      (testing (str mode)
                        (is (= 1 (count @carried-out)))
                        (is (= [[:error (requests/unconfirmed-notice "Transfer"
                                                                     unknown-outcome-message)]]
                               @toasts))
                        (is (= unknown-outcome-message (subaccounts store :error))
                            "Reading the list again does not take the sentence away.")
                        (is (= [[[:effects/api-load-user-data owner]]] @dispatched))
                        (is (nil? (subaccounts store :transferring-address)))
                        (is (not (str/includes? (pr-str (view/subaccounts-view @store)) "failed"))))))))))
      [:classic :unified]))))

(deftest an-answer-leaves-the-dialog-of-another-subaccount-alone-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [answer]
        (let [transfer (press/answer-later)
              toasts (atom [])
              store (atom (page :classic))
              handlers* (handlers {:toasts toasts
                                   :transfer-sub-account! (fn [& _] (:promise transfer))})]
          (open-and-fill! store desk "5")
          (let [run (press-send! store handlers* desk)]
            (open-and-fill! store ops "8")
            ((:resolve! transfer) answer)
            (.then run
                   (fn [_]
                     (testing (pr-str answer)
                       (is (= 1 (count @toasts)))
                       (is (= ops (subaccounts store :transferring-address)))
                       (is (= "8" (subaccounts store :transfer-amount)))
                       (is (nil? (subaccounts store :error)))))))))
      [{:status "ok"} {:status "err" :response "Too late."}]))))

(deftest a-wallet-prompt-without-an-answer-does-not-block-transfers-for-good-test
  (async done
    (let [first-prompt (press/answer-later)
          asked (atom 0)
          toasts (atom [])
          store (atom (page :unified))
          handlers* (handlers {:toasts toasts
                               :submit-send-asset! (fn [& _]
                                                     (if (= 1 (swap! asked inc))
                                                       (:promise first-prompt)
                                                       (js/Promise. (fn [_ _]))))})]
      (open-and-fill! store desk "5")
      (let [run (press-send! store handlers* desk)]
        (is (waits? store desk))
        (is (= [] (actions/submit-transfer-subaccount @store desk)))
        (press/press! store {} actions/cancel-transfer-subaccount)
        (open-and-fill! store desk "6")
        (is (not (waits? store desk)))
        (press-send! store handlers* desk)
        (is (= 2 @asked))
        ((:resolve! first-prompt) {:status "ok"})
        (finish
         done
         (.then run
                (fn [_]
                  (is (= 1 (count @toasts)))
                  (is (waits? store desk) "The answer to the first transfer does not free the second one.")
                  (is (= "6" (subaccounts store :transfer-amount))))))))))

(deftest an-error-after-the-success-does-not-call-the-transfer-failed-test
  (async done
    (let [toasts (atom [])
          store (atom (page :classic))]
      (open-and-fill! store desk "5")
      (-> (press-send! store
                       (handlers {:toasts toasts
                                  :transfer-sub-account! (fn [& _] (js/Promise.resolve {:status "ok"}))
                                  :dispatch! (fn [& _] (throw (js/Error. "boom")))})
                       desk)
          exchange/outcome-of
          (.then (fn [_]
                   (is (= [:success] (map first @toasts)))
                   (is (nil? (subaccounts store :error)))
                   (is (nil? (subaccounts store :transferring-address)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))
