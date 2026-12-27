(ns hyperopen.staking.submit-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.account.requests :as requests]
            [hyperopen.staking.actions :as actions]
            [hyperopen.staking.effects :as effects]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]))

(def ^:private validator "0x3333333333333333333333333333333333333333")

(def ^:private unknown-outcome-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private forms
  [{:form :deposit? :popover :transfer :amount :deposit-amount
    :submit actions/submit-staking-deposit
    :effect-id :effects/api-submit-staking-deposit
    :send! effects/api-submit-staking-deposit!}
   {:form :withdraw? :popover :transfer :amount :withdraw-amount
    :submit actions/submit-staking-withdraw
    :effect-id :effects/api-submit-staking-withdraw
    :send! effects/api-submit-staking-withdraw!}
   {:form :delegate? :popover :stake :amount :delegate-amount
    :submit actions/submit-staking-delegate
    :effect-id :effects/api-submit-staking-delegate
    :send! effects/api-submit-staking-delegate!}
   {:form :undelegate? :popover :unstake :amount :undelegate-amount
    :submit actions/submit-staking-undelegate
    :effect-id :effects/api-submit-staking-undelegate
    :send! effects/api-submit-staking-undelegate!}])

(def ^:private loaded-staking
  {:account-address exchange/owner-address
   :loaded-for {:spot-state exchange/owner-address
                :delegator-summary exchange/owner-address
                :delegations exchange/owner-address}
   :spot-state {:balances [{:coin "HYPE" :available 100}]}
   :delegator-summary {:undelegated 50}
   :delegations [{:validator validator :amount 40}]})

(def ^:private filled-in
  {:staking loaded-staking
   :staking-ui {:deposit-amount "1"
                :withdraw-amount "2"
                :delegate-amount "3"
                :undelegate-amount "4"
                :selected-validator validator}})

(defn- handlers
  ([toasts reloads]
   (handlers toasts reloads {}))
  ([toasts reloads deps]
   (into {}
         (map (fn [{:keys [effect-id send!]}]
                [effect-id
                 (fn [_ store request]
                   (send! (merge {:store store
                                  :request request
                                  :show-toast! (fn [_ kind message]
                                                 (swap! toasts conj [kind message]))
                                  :dispatch! (fn [store* _ [[action-id]]]
                                               (swap! reloads conj action-id)
                                               (press/press! store* {} actions/load-staking))}
                                 deps)))]))
         forms)))

(defn- ui
  [store k]
  (get-in @store [:staking-ui k]))

(defn- waiting?
  [store form]
  (true? (get-in @store [:staking-ui :submitting form])))

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-second-press-does-not-ask-the-wallet-again-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [{:keys [form submit]}]
        (exchange/with-exchange
         {:script [:ok] :state filled-in}
         (fn [{:keys [store signatures carried-out]}]
           (let [handlers* (handlers (atom []) (atom []))
                 [first-run] (press/press! store handlers* submit)]
             (testing (str form)
               (is (waiting? store form))
               (is (= [] (submit @store)))
               (press/press! store handlers* submit)
               (.then first-run
                      (fn [_]
                        (is (= 1 (count @signatures)))
                        (is (= 1 (count @carried-out)))
                        (is (not (waiting? store form))))))))))
      forms))))

(deftest a-lost-answer-is-not-called-failed-and-the-account-is-read-again-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [{:keys [form amount submit]}]
        (exchange/with-exchange
         {:script [:lost] :state filled-in}
         (fn [{:keys [store script carried-out]}]
           (let [toasts (atom [])
                 reloads (atom [])
                 handlers* (handlers toasts reloads)
                 typed (ui store amount)
                 [run] (press/press! store handlers* submit)]
             (.then run
                    (fn [_]
                      (testing (str form)
                        (is (= [[:error (requests/unconfirmed-notice
                                         (get {:delegate? "Stake" :undelegate? "Unstake"} form "Transfer")
                                         unknown-outcome-message)]]
                               @toasts))
                        (is (= unknown-outcome-message (ui store :form-error))
                            "Reading the account again does not take the sentence away.")
                        (is (= [:actions/load-staking] @reloads))
                        (is (not (waiting? store form)))
                        (is (= typed (ui store amount)))
                        (reset! script [:ok])
                        (swap! store assoc :staking loaded-staking)
                        (.then (first (press/press! store handlers* submit))
                               (fn [_]
                                 (is (= 1 (count @carried-out))
                                     "Pressing again carries nothing out twice.")))))))))
        )
      forms))))

(deftest a-refusal-is-called-failed-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:refused] :state filled-in}
      (fn [{:keys [store]}]
        (let [toasts (atom [])
              reloads (atom [])]
          (.then (first (press/press! store (handlers toasts reloads) actions/submit-staking-delegate))
                 (fn [_]
                   (is (= [[:error "Stake failed: Insufficient margin."]] @toasts))
                   (is (= "Stake failed: Insufficient margin." (ui store :form-error)))
                   (is (= [] @reloads))))))))))

(deftest a-request-that-is-still-on-its-way-is-not-called-failed-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state filled-in}
      (fn [{:keys [store]}]
        (let [message "This is still being sent. Wait for the answer."
              toasts (atom [])
              on-its-way (fn [& _]
                           (js/Promise.reject (ex-info message {:delivery :not-sent :reason :sending})))]
          (.then (first (press/press! store
                                      (handlers toasts (atom []) {:submit-token-delegate! on-its-way})
                                      actions/submit-staking-delegate))
                 (fn [_]
                   (is (= [[:error message]] @toasts))
                   (is (= message (ui store :form-error)))))))))))

(deftest an-error-after-the-success-does-not-call-the-request-failed-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [{:keys [form submit]}]
        (exchange/with-exchange
         {:script [:ok] :state filled-in}
         (fn [{:keys [store]}]
           (let [toasts (atom [])
                 handlers* (handlers toasts (atom [])
                                     {:dispatch! (fn [& _] (throw (js/Error. "boom")))})
                 [run] (press/press! store handlers* submit)]
             (.then (exchange/outcome-of run)
                    (fn [_]
                      (testing (str form)
                        (is (= [:success] (map first @toasts)))
                        (is (nil? (ui store :form-error)))
                        (is (not (waiting? store form))))))))))
      forms))))

(deftest one-answer-leaves-the-other-forms-alone-test
  (async done
    (let [deposit (press/answer-later)
          toasts (atom [])
          handlers* (handlers toasts (atom [])
                              {:submit-c-deposit! (fn [& _] (:promise deposit))
                               :submit-token-delegate! (fn [& _] (js/Promise. (fn [_ _])))})
          store (atom (merge {:wallet {:address exchange/owner-address}} filled-in))
          [deposit-run] (press/press! store handlers* actions/submit-staking-deposit)]
      (press/press! store handlers* actions/open-staking-action-popover :unstake)
      (press/press! store handlers* actions/submit-staking-undelegate)
      (press/press! store handlers* actions/set-staking-form-field :undelegate-amount "5")
      (swap! store assoc-in [:staking-ui :form-error] "Unstake has a problem.")
      ((:resolve! deposit) {:status "ok"})
      (finish
       done
       (.then deposit-run
              (fn [_]
                (is (not (waiting? store :deposit?)))
                (is (= "" (ui store :deposit-amount)))
                (is (waiting? store :undelegate?))
                (is (= "5" (ui store :undelegate-amount)))
                (is (= "Unstake has a problem." (ui store :form-error)))
                (is (= [[:success "Transfer to staking balance submitted."]] @toasts))))))))

(deftest a-failure-is-not-shown-in-the-form-of-another-request-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [[reopened shown]]
        (let [stake (press/answer-later)
              toasts (atom [])
              handlers* (handlers toasts (atom [])
                                  {:submit-token-delegate! (fn [& _] (:promise stake))})
              store (atom (merge {:wallet {:address exchange/owner-address}} filled-in))]
          (press/press! store handlers* actions/open-staking-action-popover :stake)
          (let [[run] (press/press! store handlers* actions/submit-staking-delegate)]
            (press/press! store handlers* actions/close-staking-action-popover)
            (when reopened
              (press/press! store handlers* actions/open-staking-action-popover reopened))
            ((:resolve! stake) {:status "err" :response "Too late."})
            (.then run
                   (fn [_]
                     (testing (str "opened since then: " reopened)
                       (is (= shown (ui store :form-error)))
                       (is (= [[:error "Stake failed: Too late."]] @toasts))
                       (is (not (waiting? store :delegate?)))))))))
      [[:unstake nil]
       [:stake nil]
       [nil "Stake failed: Too late."]]))))

(deftest a-wallet-prompt-without-an-answer-does-not-block-the-form-for-good-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [{:keys [form popover amount submit]}]
        (let [first-answer (press/answer-later)
              second-answer (press/answer-later)
              answers (atom [first-answer second-answer])
              send! (fn [& _]
                      (let [answer (first @answers)]
                        (swap! answers rest)
                        (:promise answer)))
              handlers* (handlers (atom []) (atom [])
                                  {:submit-c-deposit! send!
                                   :submit-c-withdraw! send!
                                   :submit-token-delegate! send!})
              store (atom (merge {:wallet {:address exchange/owner-address}} filled-in))]
          (press/press! store handlers* actions/open-staking-action-popover popover)
          (let [[first-run] (press/press! store handlers* submit)]
            (testing (str form)
              (is (waiting? store form))
              (press/press! store handlers* actions/close-staking-action-popover)
              (press/press! store handlers* actions/open-staking-action-popover popover)
              (is (not (waiting? store form)) "Opening the form again frees it.")
              (is (= "" (ui store amount)))
              (press/press! store handlers* actions/set-staking-form-field amount "1.5")
              (press/press! store handlers* submit)
              (is (waiting? store form))
              ((:resolve! first-answer) {:status "ok"})
              (.then first-run
                     (fn [_]
                       (is (waiting? store form)
                           "The answer to the first request does not free the second one.")
                       (is (= "1.5" (ui store amount)))))))))
      forms))))

(deftest opening-another-form-does-not-free-one-that-waits-test
  (let [store (atom (assoc-in filled-in [:staking-ui :submitting :deposit?] true))]
    (press/press! store {} actions/open-staking-action-popover :stake)
    (is (waiting? store :deposit?))
    (is (= "1" (ui store :deposit-amount)))
    (is (= "3" (ui store :delegate-amount)))
    (is (not (str/blank? (ui store :undelegate-amount))))))
