(ns hyperopen.borrow-lend.submit-once-test
  "Repeats in the Earn dialog, played through the real action, effect, guard and sender."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.borrow-lend.actions :as actions]
            [hyperopen.borrow-lend.effects :as effects]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.runtime.account-requests :as runtime-requests]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.earn-view :as earn-view]
            [hyperopen.wallet.agent-runtime.errors :as errors]))

(def ^:private owner exchange/owner-address)
(def ^:private other-owner "0x2222222222222222222222222222222222222222")

(def ^:private no-answer
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private funds
  {:account {:mode :unified :abstraction-raw "unifiedAccount"}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 8}]}
          :clearinghouse-state {:balances [{:coin "USDC" :token 0 :total "12000" :hold "2000"}]}}
   :borrow-lend {:reserves [{:token 0 :oracle-px 1 :ltv 0 :available 1000000 :total-supplied 5000000
                             :total-borrowed 4000000 :utilization 0.8 :borrow-apy 0.05
                             :supply-apy 0.036}]
                 :user-address owner
                 :user-state {:positions [{:token 0 :supplied 5000 :borrowed 2000}]}}
   :borrow-lend-ui {:active-tab :markets :modal {:open? false}}})

(def ^:private connected
  (assoc funds :wallet {:address owner :connected? true}))

(defn- after
  [state effects*]
  (reduce (fn [state* [effect-id a b]]
            (case effect-id
              :effects/save (assoc-in state* a b)
              :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value)) state* a)
              state*))
          state
          effects*))

(defn- user
  [store]
  {:store store :toasts (atom []) :dispatched (atom [])})

(defn- submit!
  [{:keys [store toasts dispatched]} request]
  (js/Promise.resolve
   ((runtime-requests/wrap-effect-handler
     :effects/api-submit-borrow-lend
     (fn [_ store* request*]
       (effects/api-submit-borrow-lend!
        {:store store*
         :request request*
         :dispatch! (fn [_ _ actions*] (swap! dispatched into actions*))
         :submit-borrow-lend! trading-api/submit-borrow-lend!
         :exchange-response-error errors/exchange-response-error
         :runtime-error-message errors/runtime-error-message
         :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))})))
    nil store request)))

(defn- click!
  "One click: the saves of the action, then what it sends."
  [{:keys [store] :as user*} action]
  (let [effects* (action @store)
        [_ request] (first (filter #(= :effects/api-submit-borrow-lend (first %)) effects*))]
    (swap! store after effects*)
    (if request
      (submit! user* request)
      (js/Promise.resolve nil))))

(defn- fill!
  [user* kind amount]
  (click! user* #(actions/open-borrow-lend-modal % kind 0))
  (if (= :all amount)
    (click! user* #(actions/set-borrow-lend-amount-fraction % 1))
    (click! user* #(actions/set-borrow-lend-amount % amount)))
  user*)

(defn- modal
  [{:keys [store]}]
  (get-in @store [:borrow-lend-ui :modal]))

(defn- submit-button
  [state]
  (hiccup/find-by-data-role (earn-view/earn-view state) "earn-modal-submit"))

(deftest a-second-press-sends-nothing-while-the-first-is-under-way-test
  (let [state (-> connected
                  (after (actions/open-borrow-lend-modal connected :supply 0))
                  (assoc-in [:borrow-lend-ui :modal :amount] "10"))
        first-press (actions/submit-borrow-lend state)]
    (is (= :effects/api-submit-borrow-lend (first (last first-press))))
    (is (= [] (actions/submit-borrow-lend (after state first-press))))
    (testing "a changed amount does not free it either"
      (let [sending (after state first-press)]
        (is (= [] (actions/submit-borrow-lend
                   (after sending (actions/set-borrow-lend-amount sending "")))))))))

(deftest a-dialog-opened-while-a-request-is-under-way-shows-it-test
  (let [opened (after connected (actions/open-borrow-lend-modal connected :supply 0))
        filled (assoc-in opened [:borrow-lend-ui :modal :amount] "10")
        waiting (account-requests/begin filled :borrow-lend nil {:token 1 :since-ms 1})]
    (is (false? (get-in (submit-button filled) [1 :disabled])))
    (is (= [] (actions/submit-borrow-lend waiting)))
    (is (true? (get-in (submit-button waiting) [1 :disabled])))
    (is (= "Submitting…" (hiccup/node-text (submit-button waiting))))
    (testing "once it is answered the dialog can be used"
      (let [answered (account-requests/finish waiting 1)]
        (is (= "Supply 10.00 USDC" (hiccup/node-text (submit-button answered))))
        (is (seq (actions/submit-borrow-lend answered)))))))

(deftest a-lost-answer-is-not-called-a-failure-and-is-not-sent-again-test
  (async done
    (-> (exchange/in-order
         (fn [[kind amount step]]
           (exchange/with-exchange
             {:script [step] :state funds}
             (fn [{:keys [store carried-out]}]
               (let [user* (fill! (user store) kind amount)]
                 (-> (click! user* actions/submit-borrow-lend)
                     (.then (fn [_]
                              (testing (str (name kind) " " (name step))
                                (is (= no-answer (:error (modal user*))))
                                (is (= [[:error no-answer]] @(:toasts user*)))
                                (is (= [[:actions/load-borrow-lend] [:actions/load-user-data owner]]
                                       @(:dispatched user*)))
                                (is (true? (:open? (modal user*))))
                                (is (false? (:submitting? (modal user*)))))
                              (click! user* actions/submit-borrow-lend)))
                     (.then (fn [_]
                              (testing (str (name kind) " " (name step))
                                (is (= 1 (count @carried-out)))))))))))
         [[:supply "10" :lost]
          [:repay :all :gateway-lost]
          [:withdraw "10" :silent]])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-refusal-keeps-the-dialog-ready-test
  (async done
    (-> (exchange/with-exchange
          {:script [:refused] :state funds}
          (fn [{:keys [store]}]
            (let [user* (fill! (user store) :withdraw "10")]
              (-> (click! user* actions/submit-borrow-lend)
                  (.then (fn [_]
                           (is (= "Withdraw failed: Insufficient margin." (:error (modal user*))))
                           (is (= "10" (:amount (modal user*))))
                           (is (true? (:open? (modal user*))))
                           (is (false? (get-in (submit-button (merge @store {:borrow-lend (:borrow-lend funds)}))
                                               [1 :disabled])))
                           (is (= [] @(:dispatched user*)))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest an-answer-touches-only-the-dialog-it-was-sent-from-test
  (async done
    (-> (exchange/in-order
         (fn [[step toast]]
           (exchange/with-exchange
             {:script [step] :state funds}
             (fn [{:keys [store]}]
               (let [user* (fill! (user store) :supply "10")
                     answer (click! user* actions/submit-borrow-lend)]
                 (click! user* actions/close-borrow-lend-modal)
                 (fill! user* :repay "5")
                 (let [reopened (modal user*)]
                   (-> answer
                       (.then (fn [_]
                                (testing (name step)
                                  (is (= reopened (modal user*)))
                                  (is (= [toast] @(:toasts user*))))))))))))
         [[:ok [:success "Supply submitted."]]
          [:refused (clicks/lasting-toast "Supply failed: Insufficient margin.")]
          [:lost (clicks/lasting-toast no-answer)]])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-closed-dialog-stays-closed-when-its-answer-arrives-test
  (async done
    (-> (exchange/with-exchange
          {:script [:refused] :state funds}
          (fn [{:keys [store]}]
            (let [user* (fill! (user store) :supply "10")
                  answer (click! user* actions/submit-borrow-lend)]
              (click! user* actions/close-borrow-lend-modal)
              (-> answer
                  (.then (fn [_]
                           (is (false? (:open? (modal user*))))
                           (is (nil? (:error (modal user*))))
                           (is (= [(clicks/lasting-toast "Supply failed: Insufficient margin.")]
                                  @(:toasts user*)))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-dialog-opened-without-a-wallet-stays-with-the-account-that-used-it-first-test
  (doseq [[label use-it] {"all of it" #(actions/set-borrow-lend-amount-fraction % 1)
                          "an amount" #(actions/set-borrow-lend-amount % "5000")
                          "a tab" #(actions/set-borrow-lend-modal-kind % :withdraw)}]
    (testing label
      (let [press (fn [state action] (after state (action state)))
            opened (-> funds
                       (press #(actions/open-borrow-lend-modal % :supply 0))
                       (press #(actions/set-borrow-lend-modal-kind % :withdraw))
                       (assoc :wallet {:address owner :connected? true})
                       (press use-it)
                       (assoc-in [:borrow-lend-ui :modal :amount] "5000"))
            sends? #(boolean (some (comp #{:effects/api-submit-borrow-lend} first)
                                   (actions/submit-borrow-lend %)))
            switched (-> opened
                         (assoc-in [:wallet :address] other-owner)
                         (assoc-in [:borrow-lend :user-address] other-owner))]
        (is (sends? opened))
        (is (not (sends? switched)))
        (is (= "The account was changed. Nothing was sent. Close this window and open it again."
               (get-in (press switched actions/submit-borrow-lend)
                       [:borrow-lend-ui :modal :error])))))))

(deftest a-dialog-works-only-for-the-account-it-was-opened-for-test
  (let [filled (-> connected
                   (after (actions/open-borrow-lend-modal connected :supply 0))
                   (assoc-in [:borrow-lend-ui :modal :amount] "10"))
        switched (-> filled
                     (assoc-in [:wallet :address] other-owner)
                     (assoc-in [:borrow-lend :user-address] other-owner))
        effects* (actions/submit-borrow-lend switched)]
    (is (= "The account was changed. Nothing was sent. Close this window and open it again."
           (get-in (after switched effects*) [:borrow-lend-ui :modal :error])))
    (is (not-any? #(= :effects/api-submit-borrow-lend (first %)) effects*))
    (testing "opened again it works"
      (let [reopened (-> switched
                         (after (actions/open-borrow-lend-modal switched :supply 0))
                         (assoc-in [:borrow-lend-ui :modal :amount] "10"))]
        (is (= :effects/api-submit-borrow-lend
               (first (last (actions/submit-borrow-lend reopened)))))))))
