(ns hyperopen.runtime.account-requests-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.set :as set]
            [hyperopen.account.guarded-effects :as guarded-effects]
            [hyperopen.account.requests :as requests]
            [hyperopen.route-modules :as route-modules]
            [hyperopen.runtime.account-requests :as account-requests]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.runtime.effect-adapters.borrow-lend :as borrow-lend-adapters]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.runtime.effect-adapters.outcome-merge :as outcome-merge-adapters]
            [hyperopen.runtime.effect-adapters.vaults :as vault-adapters]
            [hyperopen.schema.runtime-registration-catalog :as catalog]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]))

(def ^:private subaccount "0x2222222222222222222222222222222222222222")
(def ^:private vault "0x3333333333333333333333333333333333333333")

(def ^:private order-guard {:kind :order :subject [0 false]})

(defn- settle-later
  []
  (let [settle (atom nil)
        promise (js/Promise. (fn [resolve reject]
                               (reset! settle {:resolve! resolve :reject! reject})))]
    (assoc @settle :promise promise)))

(defn- toast-text
  [store]
  (get-in @store [:ui :toast :message]))

(deftest every-effect-that-changes-an-account-is-classified-test
  (let [changes-an-account? #(re-find #"/(api-submit|confirm-api-submit|api-cancel|api-create|api-transfer|api-rename|api-set-|api-register|api-claim|api-authorize|api-remove|enable-agent|execute-|run-.*funding|vol-range-execute|strategies-io)"
                                      (str %))
        sending (set (filter changes-an-account? (catalog/effect-ids)))
        guarded (set (keys guarded-effects/guarded-effects))
        repeatable (set (keys guarded-effects/repeatable-effects))]
    (is (= sending (set/union guarded repeatable)))
    (is (empty? (set/intersection guarded repeatable)))
    (is (every? seq (vals guarded-effects/repeatable-effects)))))

(deftest a-request-is-not-started-again-until-it-has-an-answer-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store]}]
           (let [started (atom 0)
                 {:keys [promise resolve!]} (settle-later)
                 start! #(account-requests/run-once! store order-guard
                                                     (fn [] (swap! started inc) promise))
                 first-run (start!)]
             (is (nil? (start!)))
             (is (= 1 @started))
             (is (requests/under-way? @store :order [0 false]))
             (is (nil? (toast-text store)) "A quick double press needs no words.")
             (resolve! :answer)
             (.then first-run
                    (fn [answer]
                      (is (= :answer answer))
                      (is (not (requests/under-way? @store :order [0 false])))
                      (start!)
                      (is (= 2 @started)))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(defn- first-that-starts!
  "Which of `clicks`, in ms after an `answer` that took three seconds, starts the next
  request. Resolves to nil when none does."
  [answer clicks]
  (exchange/with-exchange
   {:script [:ok]}
   (fn [{:keys [store now]}]
     (let [started (atom [])
           click! (fn [click promise]
                    (account-requests/run-once! store
                                                (assoc order-guard :stays-filled-in? true)
                                                (fn [] (swap! started conj click) promise)))
           {:keys [promise resolve!]} (press/answer-later)
           first-run (click! :first promise)
           answered-at-ms (+ @now 3000)]
       (reset! now answered-at-ms)
       (resolve! answer)
       (.then first-run
              (fn [_]
                (doseq [click clicks]
                  (reset! now (+ answered-at-ms click))
                  (click! click (js/Promise. (fn [_ _]))))
                (second @started)))))))

(deftest clicks-that-follow-each-other-fast-are-one-press-test
  (async done
    (let [every-300-ms (range 100 5000 300)]
      (-> (exchange/in-order
           (fn [[answer clicks starts]]
             (.then (first-that-starts! answer clicks)
                    (fn [click]
                      (testing [answer clicks]
                        (is (= starts click))))))
           [[requests/carried-out [490] nil]
            [requests/carried-out [510] 510]
            [requests/carried-out every-300-ms nil]
            [requests/carried-out [100 400 890 1410] 1410]
            [:refused [490] nil]
            [:refused every-300-ms 700]
            [requests/unconfirmed every-300-ms nil]
            [requests/unconfirmed [900 1390] nil]
            [requests/unconfirmed [900 1390 1910] 1910]])
          (.then (fn [_] (done)))
          (.catch (async-support/unexpected-error done))))))

(defn- press-again
  "What a click does that follows on the end of the last request, sent under `guard` by
  `send!`, and what a press does a second later. A timer that was left running has fired
  by then."
  [guard send!]
  (exchange/with-exchange
   {:script [:ok]}
   (fn [{:keys [store now]}]
     (let [started (atom 0)
           press! (fn []
                    (account-requests/run-once! store guard
                                                (fn [] (swap! started inc) (js/Promise. (fn [_ _]))))
                    (if (pos? @started)
                      :sent
                      (get-in @store [:ui :toast :headline] :nothing)))
           ended? #(not (requests/under-way? @store (:kind guard) (:subject guard)))]
       (try
         (some-> (account-requests/run-once! store guard send!)
                 (.catch (fn [_] nil)))
         (catch :default _ nil))
       (-> (press/soon ended?)
           (.then (fn [ended]
                    (is (true? ended))
                    (let [ended-at @now
                          press-at! (fn [ms]
                                      (reset! now (+ ended-at ms))
                                      (press!))]
                      (.then (press/soon (constantly false))
                             (fn [_] [(press-at! 100) (press-at! 1100)]))))))))))

(deftest every-end-of-a-request-has-its-own-next-press-test
  (async done
    (let [form (assoc order-guard :stays-filled-in? true)
          asking-form (assoc form :asks-again? true)
          answer #(fn [] (js/Promise.resolve %))
          breaks-off (fn [] (js/Promise.reject (js/Error. "Cannot show it.")))
          never-answered (fn [] (js/Promise. (fn [_ _])))
          nothing-sent (fn [] nil)]
      (-> (exchange/in-order
           (fn [[title guard send! expected]]
             (.then (press-again guard send!)
                    (fn [seen]
                      (testing title
                        (is (= expected seen))))))
           [["carried out" asking-form (answer requests/carried-out) [:nothing :sent]]
            ["refused" asking-form (answer :refused) [:nothing :sent]]
            ["not confirmed" asking-form (answer requests/unconfirmed) ["Nothing was sent" :sent]]
            ["broken off, so it may have gone out" asking-form breaks-off ["Nothing was sent" :sent]]
            ["no answer in two minutes" asking-form never-answered ["Nothing was sent" :sent]]
            ["nothing was sent" asking-form nothing-sent [:sent :sent]]
            ["broken off in a form that does not ask" form breaks-off [:nothing :sent]]
            ["no answer in two minutes in a form that does not ask" form never-answered [:sent :sent]]
            ["broken off outside a form" order-guard breaks-off [:sent :sent]]])
          (.then (fn [_] (done)))
          (.catch (async-support/unexpected-error done))))))

(deftest a-later-press-is-told-that-the-request-is-still-being-sent-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store now]}]
           (account-requests/run-once! store order-guard (fn [] (js/Promise. (fn [_ _]))))
           (swap! now + 1500)
           (is (nil? (account-requests/run-once! store order-guard (fn [] (is false "Sent twice.")))))
           (is (= requests/under-way-message (toast-text store)))
           nil))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-start-after-an-unclear-outcome-is-held-back-once-and-says-why-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store now]}]
           (let [started (atom 0)
                 toast #(select-keys (get-in @store [:ui :toast])
                                     [:headline :detail :message :auto-timeout?])
                 start! (fn []
                          (account-requests/run-once! store order-guard
                                                      (fn []
                                                        (swap! started inc)
                                                        (js/Promise.resolve requests/unconfirmed))))]
             (-> (start!)
                 (.then (fn [_]
                          (is (nil? (start!)))
                          (is (= 1 @started))
                          (is (= (requests/lasting-notice "Nothing was sent"
                                                          requests/unconfirmed-message)
                                 (toast)))
                          (swap! store assoc :ui nil)
                          (swap! now + 400)
                          (is (nil? (start!)) "The second click belongs to the same press.")
                          (is (= 1 @started))
                          (is (= {} (toast)))
                          (swap! now + 500)
                          (start!)))
                 (.then (fn [_]
                          (is (= 2 @started))
                          (is (nil? (start!)) "It asks again after the next one.")
                          (is (= 2 @started))
                          (testing "a clock that is set back does not lock anyone out"
                            (swap! now - 60000)
                            (start!)
                            (is (= 3 @started)))
                          nil))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest another-subject-kind-or-account-is-not-held-up-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store]}]
           (let [started (atom [])
                 start! (fn [guard]
                          (account-requests/run-once! store guard
                                                      (fn []
                                                        (swap! started conj guard)
                                                        (js/Promise. (fn [_ _])))))]
             (start! order-guard)
             (start! {:kind :order :subject [1 false]})
             (start! {:kind :order :subject [0 true]})
             (start! {:kind :margin :subject [0 false]})
             (is (= 4 (count @started)))
             (swap! store assoc :account-context
                    {:subaccounts {:selected-address subaccount
                                   :rows [{:sub-account-user subaccount
                                           :master exchange/owner-address}]}})
             (start! order-guard)
             (is (= 5 (count @started)))
             nil)))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-failed-start-leaves-no-note-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store]}]
           (is (thrown? js/Error
                        (account-requests/run-once! store order-guard
                                                    (fn [] (throw (js/Error. "boom"))))))
           (is (not (requests/under-way? @store :order [0 false])))
           (account-requests/run-once! store order-guard (fn [] nil))
           (is (not (requests/under-way? @store :order [0 false])))
           (-> (account-requests/run-once! store order-guard
                                           (fn [] (js/Promise.reject (js/Error. "lost"))))
               exchange/outcome-of
               (.then (fn [{:keys [error]}]
                        (is (= "lost" (.-message error)))
                        (is (not (requests/under-way? @store :order [0 false]))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-note-without-an-answer-does-not-lock-the-user-out-test
  (async done
    (-> (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store]}]
           (let [old-request (settle-later)
                 old-run (account-requests/run-once! store order-guard (fn [] (:promise old-request)))]
             (account-requests/run-once! store {:kind :optimizer-run :subject nil :may-take-long? true}
                                         (fn [] (js/Promise. (fn [_ _]))))
             (-> (js/Promise. (fn [resolve _]
                                ((fn poll []
                                   (if (requests/under-way? @store :order [0 false])
                                     (js/setImmediate poll)
                                     (resolve nil))))))
                 (.then (fn [_]
                          (is (requests/under-way? @store :optimizer-run))
                          (account-requests/run-once! store order-guard
                                                      (fn [] (js/Promise. (fn [_ _]))))
                          ((:resolve! old-request) :late)
                          old-run))
                 (.then (fn [_]
                          (is (requests/under-way? @store :order [0 false])
                              "A late answer removes only its own note.")))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(def ^:private order-request
  {:action {:type "order" :orders [{:a 0 :b true :p "1" :s "1" :r false}] :grouping "na"}})

(def ^:private sending-adapters
  {:effects/api-submit-order
   [order-adapters/api-submit-order order-request]
   :effects/api-submit-position-tpsl
   [order-adapters/api-submit-position-tpsl order-request]
   :effects/api-submit-position-margin
   [order-adapters/api-submit-position-margin
    {:action {:type "updateIsolatedMargin" :asset 0 :isBuy true :ntli 1000000}}]
   :effects/api-submit-outcome-merge
   [outcome-merge-adapters/api-submit-outcome-merge-effect
    {:kind :merge :pairs 5
     :action {:type "userOutcome" :mergeOutcome {:outcome 7 :amount "5"}}}]
   :effects/api-submit-vault-transfer
   [vault-adapters/api-submit-vault-transfer-effect
    {:vault-address vault
     :action {:type "vaultTransfer" :vaultAddress vault :isDeposit true :usd 1000000}}]
   :effects/api-submit-borrow-lend
   [borrow-lend-adapters/api-submit-borrow-lend-effect
    {:kind :supply
     :action {:type "borrowLend" :operation "supply" :token 0 :amount "10"}}]
   :effects/api-create-subaccount
   [effect-adapters/api-create-subaccount-effect {:name "Desk"}]
   :effects/api-transfer-subaccount
   [effect-adapters/api-transfer-subaccount-effect
    {:sub-account-user subaccount :is-deposit true :usd 1000000}]
   :effects/api-rename-subaccount
   [effect-adapters/api-rename-subaccount-effect {:sub-account-user subaccount :name "Desk"}]
   :effects/api-set-referrer
   [effect-adapters/api-set-referrer-effect {:owner exchange/owner-address :code "ABC"}]
   :effects/api-register-referrer
   [effect-adapters/api-register-referrer-effect {:owner exchange/owner-address :code "ABC"}]
   :effects/api-claim-referral-rewards
   [effect-adapters/api-claim-referral-rewards-effect {:owner exchange/owner-address}]})

(deftest two-presses-before-the-page-is-redrawn-send-one-request-test
  (async done
    (let [dispatch-after-load! route-modules/dispatch-route-actions-after-load!]
      (set! route-modules/dispatch-route-actions-after-load! (fn [& _] nil))
      (-> (exchange/in-order
         (fn [[effect-id [handler request]]]
           (exchange/with-exchange
            {:script [:unsent :ok]}
            (fn [{:keys [store carried-out]}]
              (let [guarded (account-requests/wrap-effect-handler effect-id handler)
                    first-press (guarded nil store request)
                    second-press (guarded nil store request)]
                (testing effect-id
                  (is (fn? (some-> first-press .-then)) "The note needs the promise.")
                  (is (nil? second-press)))
                (-> (js/Promise. (fn [resolve _]
                                   ((fn poll [tries]
                                      (if (or (seq @carried-out) (> tries 200))
                                        (resolve nil)
                                        (js/setImmediate #(poll (inc tries)))))
                                    0)))
                    (.then (fn [_]
                             (testing effect-id
                               (is (= 1 (count @carried-out)))))))))))
           sending-adapters)
          (.finally (fn []
                      (set! route-modules/dispatch-route-actions-after-load!
                            dispatch-after-load!)))
          (.then (fn [_] (done)))
          (.catch (async-support/unexpected-error done))))))
