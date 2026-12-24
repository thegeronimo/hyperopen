(ns hyperopen.referrals.submit-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.referrals.actions :as actions]
            [hyperopen.referrals.effects :as effects]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]))

(def ^:private unknown-outcome-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private dialogs
  [{:modal :enter-code :kind :set-referrer :label "Set referrer"
    :submit actions/submit-set-referrer
    :effect-id :effects/api-set-referrer
    :send! trading-api/set-referrer!}
   {:modal :create-code :kind :register-referrer :label "Register referral code"
    :submit actions/submit-register-referrer
    :effect-id :effects/api-register-referrer
    :send! trading-api/register-referrer!}
   {:modal :claim-rewards :kind :claim-rewards :label "Claim rewards"
    :submit actions/submit-claim-rewards
    :effect-id :effects/api-claim-referral-rewards
    :send! trading-api/claim-rewards!}])

(def ^:private filled-in
  {:referrals-ui {:form {:code "FRIEND" :new-code "MINE"}}})

(defn- handlers
  [{:keys [kind effect-id send!]} toasts reads]
  {effect-id
   (fn [_ store request]
     (effects/api-submit-referral-mutation!
      {:store store
       :request request
       :submit-kind kind
       :submit! send!
       :show-toast! (fn [_ toast message] (swap! toasts conj [toast message]))
       :dispatch! (fn [_ _ [[read]]] (swap! reads conj read))}))})

(defn- ui
  [store k]
  (get-in @store [:referrals-ui k]))

(defn- in-each-dialog
  "Runs `f` with {:press! :dialog :store :carried-out :toasts :reads} on each dialog, one
  after the other, against an exchange that follows `script`."
  [done script f]
  (-> (exchange/in-order
       (fn [{:keys [modal submit] :as dialog}]
         (exchange/with-exchange
          {:script script :state filled-in}
          (fn [{:keys [store] :as exchange*}]
            (let [toasts (atom [])
                  reads (atom [])
                  handlers* (handlers dialog toasts reads)]
              (press/press! store {} actions/open-referrals-modal modal)
              (f (assoc exchange*
                        :dialog dialog
                        :toasts toasts
                        :reads reads
                        :press! #(first (press/press! store handlers* submit))))))))
       dialogs)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-double-click-sends-once-and-shows-the-success-test
  (async done
    (in-each-dialog
     done [:ok :refused]
     (fn [{:keys [press! dialog store carried-out posts toasts]}]
       (let [run (press!)]
         (is (nil? (press!)))
         (.then run
                (fn [_]
                  (testing (:label dialog)
                    (is (= 1 (count @posts) (count @carried-out)))
                    (is (= [:success] (map first @toasts)))
                    (is (nil? (ui store :active-modal)))
                    (is (nil? (ui store :last-error)))
                    (is (nil? (ui store :submitting?)))))))))))

(deftest a-lost-answer-is-not-called-failed-and-reads-the-account-again-test
  (async done
    (in-each-dialog
     done [:lost]
     (fn [{:keys [press! dialog store carried-out toasts reads]}]
       (.then (press!)
              (fn [_]
                (testing (:label dialog)
                  (is (= 1 (count @carried-out)))
                  (is (= unknown-outcome-message (ui store :last-error)))
                  (is (= [[:error (requests/unconfirmed-notice (:label dialog)
                                                               unknown-outcome-message)]]
                         @toasts))
                  (is (= [:effects/api-fetch-referral] @reads))
                  (is (nil? (ui store :submitting?))))))))))

(deftest a-refusal-says-why-and-can-be-pressed-again-test
  (async done
    (in-each-dialog
     done [:refused :ok]
     (fn [{:keys [press! dialog store carried-out reads]}]
       (-> (press!)
           (.then (fn [_]
                    (testing (:label dialog)
                      (is (= (str (:label dialog) " failed: Insufficient margin.")
                             (ui store :last-error)))
                      (is (= [] @reads)))
                    (press!)))
           (.then (fn [_]
                    (testing (:label dialog)
                      (is (= 1 (count @carried-out)))
                      (is (nil? (ui store :last-error)))))))))))
