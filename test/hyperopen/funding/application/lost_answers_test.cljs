(ns hyperopen.funding.application.lost-answers-test
  "What the funding dialogs say and send when the exchange does not answer clearly.
  Actions, effects and sender are the real ones."
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.funding.application.hyperunit-submit :as hyperunit-submit]
            [hyperopen.funding.effects :as funding-effects]
            [hyperopen.funding.effects.common :as common]
            [hyperopen.funding.effects.transport-runtime :as transport-runtime]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private no-answer
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private already-received
  "The exchange already has this request. It may have gone through. Check your account before sending it again.")

(def ^:private offline
  "You are offline. Nothing was sent.")

(def ^:private protocol-address
  "0x4444444444444444444444444444444444444444")

(defn- withdraw-through-hyperunit!
  [lookup!]
  (fn [store owner-address action submit-send-asset!]
    (hyperunit-submit/submit-hyperunit-send-asset-withdraw-request!
     {:normalize-address common/normalize-address
      :non-blank-text common/non-blank-text
      :resolve-hyperunit-base-urls common/resolve-hyperunit-base-urls
      :fetch-hyperunit-address-with-source-fallbacks! lookup!
      :fallback-exchange-response-error common/fallback-exchange-response-error
      :hyperunit-request-error-message transport-runtime/hyperunit-request-error-message}
     store owner-address action submit-send-asset!)))

(def ^:private deps
  {:submit-hyperunit-send-asset-withdraw-request-fn
   (withdraw-through-hyperunit! (fn [& _] (js/Promise.resolve {:address protocol-address})))
   :request-hyperunit-operations! (fn [_] (js/Promise. (fn [_ _])))
   :request-hyperunit-withdrawal-queue! (fn [_] (js/Promise. (fn [_ _])))})

(def ^:private wallet-signed
  [:send :transfer :withdraw :withdraw-btc])

(defn- with-dialog
  [id script f]
  (exchange/with-exchange
    {:script script
     :state (dissoc clicks/funded-state :wallet)}
    (fn [{:keys [store] :as world}]
      (f (merge world (clicks/open-filled! (clicks/user store deps) id))))))

(defn- run-each
  [f xs done]
  (-> (exchange/in-order f xs)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-lost-answer-is-not-called-a-failure-and-the-account-is-read-again-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:lost]
         (fn [{:keys [toasts dispatched] :as user}]
           (-> (clicks/submit! user id)
               (.then (fn [_]
                        (testing (name id)
                          (is (= no-answer (:error (clicks/modal user))))
                          (is (= [[:error no-answer]] @toasts))
                          (is (= [[:actions/load-user-data clicks/owner]] @dispatched))
                          (is (false? (:submitting? (clicks/modal user)))))))))))
     wallet-signed
     done)))

(deftest pressing-again-after-a-lost-answer-acts-once-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:lost]
         (fn [{:keys [signatures carried-out] :as user}]
           (-> (clicks/submit! user id)
               (.then (fn [_] (clicks/submit! user id)))
               (.then (fn [_]
                        (testing (name id)
                          (is (= 1 (count @signatures)) "the wallet is asked once")
                          (is (= 1 (count @carried-out))))))))))
     wallet-signed
     done)))

(deftest a-request-the-exchange-already-has-is-not-ready-to-be-sent-anew-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:gateway-lost :ok]
         (fn [{:keys [carried-out] :as user}]
           (-> (clicks/submit! user id)
               (.then (fn [_]
                        (testing (name id)
                          (is (= already-received (:error (clicks/modal user))))
                          (is (= "" (:amount-input (clicks/modal user)))))
                        (clicks/submit! user id)))
               (.then (fn [_]
                        (testing (name id)
                          (is (= 1 (count @carried-out))))))))))
     wallet-signed
     done)))

(deftest a-refusal-is-called-a-failure-and-keeps-the-form-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:refused]
         (fn [{:keys [dispatched] :as user}]
           (let [amount (:amount-input (clicks/modal user))]
             (-> (clicks/submit! user id)
                 (.then (fn [_]
                          (testing (name id)
                            (is (str/includes? (:error (clicks/modal user))
                                               "failed: Insufficient margin."))
                            (is (= amount (:amount-input (clicks/modal user))))
                            (is (= [] @dispatched))))))))))
     wallet-signed
     done)))

(deftest a-request-that-never-left-keeps-its-form-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:unsent :ok]
         (fn [{:keys [dispatched carried-out] :as user}]
           (let [amount (:amount-input (clicks/modal user))]
             (-> (clicks/while-offline #(clicks/submit! user id))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= offline (:error (clicks/modal user))))
                            (is (= amount (:amount-input (clicks/modal user))))
                            (is (= [] @dispatched)))
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= 1 (count @carried-out)))))))))))
     wallet-signed
     done)))

(defn- with-new-address-each-time
  "Runs `f` with someone who has filled in a withdrawal of BTC, and with the number of
  addresses that HyperUnit was asked for. It never gives the same one twice."
  [script f]
  (let [lookups (atom 0)
        lookup! (fn [& _]
                  (js/Promise.resolve
                   {:address (str "0x" (.padStart (str (swap! lookups inc)) 40 "4"))}))]
    (with-dialog :withdraw-btc script
      (fn [user]
        (f (-> user
               (assoc :lookups lookups)
               (assoc-in [:deps :submit-hyperunit-send-asset-withdraw-request-fn]
                         (withdraw-through-hyperunit! lookup!))))))))

(deftest a-withdrawal-without-an-answer-goes-to-the-same-address-again-test
  (async done
    (-> (with-new-address-each-time [:lost]
          (fn [{:keys [lookups signatures carried-out] :as user}]
            (-> (clicks/submit! user :withdraw-btc)
                (.then (fn [_] (clicks/submit! user :withdraw-btc)))
                (.then (fn [_]
                         (is (= 1 @lookups))
                         (is (= 1 (count @signatures)))
                         (is (= 1 (count @carried-out))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-withdrawal-asks-for-its-address-anew-once-the-last-one-is-answered-test
  (async done
    (-> (with-new-address-each-time [:unsent]
          (fn [{:keys [script lookups carried-out] :as user}]
            (-> (clicks/submit! user :withdraw-btc)
                (.then (fn [_]
                         (reset! script [:ok])
                         (clicks/submit! user :withdraw-btc)))
                (.then (fn [_]
                         (is (= [1 1] [@lookups (count @carried-out)]))
                         (clicks/open-filled! user :withdraw-btc)
                         (clicks/submit! user :withdraw-btc)))
                (.then (fn [_]
                         (is (= [2 2] [@lookups (count @carried-out)])))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-withdrawal-that-was-accepted-is-not-ready-to-be-sent-again-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:ok]
         (fn [{:keys [toasts carried-out] :as user}]
           (-> (clicks/submit! user id)
               (.then (fn [_]
                        (is (= [[:success "Withdrawal submitted."]] @toasts))
                        (is (true? (:open? (clicks/modal user))) "the dialog follows the withdrawal")
                        (is (= protocol-address (:withdraw-generated-address (clicks/modal user))))
                        (is (= "" (:amount-input (clicks/modal user))))
                        (is (false? (:submitting? (clicks/modal user))))
                        (clicks/submit! user id)))
               (.then (fn [_]
                        (is (= 1 (count @carried-out)))))))))
     [:withdraw-btc]
     done)))

(deftest a-failed-address-lookup-sends-nothing-and-keeps-its-own-words-test
  (async done
    (exchange/with-exchange
      {:script [:ok]
       :state (dissoc clicks/funded-state :wallet)}
      (fn [{:keys [store posts]}]
        (let [user (clicks/open-filled!
                    (clicks/user store
                                 {:submit-hyperunit-send-asset-withdraw-request-fn
                                  (withdraw-through-hyperunit!
                                   (fn [& _] (js/Promise.reject (js/TypeError. "Failed to fetch"))))})
                    :withdraw-btc)]
          (-> (clicks/submit! user :withdraw-btc)
              (.then (fn [_]
                       (is (= [] @posts))
                       (is (str/starts-with? (:error (clicks/modal user))
                                             "Withdrawal failed: Unable to reach HyperUnit"))
                       (is (= [] @(:dispatched user)))
                       (done)))
              (.catch (async-support/unexpected-error done))))))))

(deftest a-repay-without-an-answer-is-not-called-a-failure-test
  (async done
    (-> (exchange/with-exchange
          {:script [:lost]}
          (fn [{:keys [store]}]
            (let [toasts (atom [])
                  dispatched (atom [])]
              (-> (funding-effects/api-submit-funding-repay!
                   {:store store
                    :request {:action {:type "borrowLend" :operation "repay" :token 0 :amount nil}}
                    :submit-borrow-lend! trading-api/submit-borrow-lend!
                    :dispatch! (fn [_ _ actions] (swap! dispatched into actions))
                    :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))})
                  (.then (fn [_]
                           (is (= [(clicks/lasting-toast no-answer)] @toasts))
                           (is (= [[:actions/load-user-data clicks/owner]] @dispatched))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
