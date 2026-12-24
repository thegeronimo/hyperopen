(ns hyperopen.runtime.effect-adapters.portfolio-optimizer-execution-preflight-test
  "Any doubt about the account holds new orders back."
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.api.default :as api]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution :as execution-adapter]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-preflight :as preflight]
            [hyperopen.test-support.async :as async-support]))

(def ^:private account
  "0x1111111111111111111111111111111111111111")

(deftest every-check-asks-the-exchange-anew-test
  (let [asked (atom [])
        note! (fn [opts]
                (swap! asked conj opts)
                (js/Promise.resolve {}))
        answer (fn
                 ([_ opts] (note! opts))
                 ([_ _ opts] (note! opts)))]
    (with-redefs [api/request-clearinghouse-state! answer
                  api/request-spot-clearinghouse-state! answer]
      (dotimes [_ 2]
        (preflight/request-holdings! account {:venues #{"" "xyz"} :spot? true})))
    (is (= [0 0 0 0 0 0] (map :cache-ttl-ms @asked)))
    (is (= 6 (count (set (map :dedupe-key @asked))))
        "no request takes the answer of another")))

(deftest an-old-order-that-cannot-be-cancelled-holds-the-new-ones-back-test
  (async done
    (let [sent (atom [])
          env {:submit-order! (fn [& args]
                                (swap! sent conj args)
                                (js/Promise.resolve {:status "ok"}))
               :request-open-orders! fixtures/nothing-open!
               :request-holdings! (fn [& _] (js/Promise.resolve {}))}]
      (-> (preflight/clear-the-way! env
                                    (atom {})
                                    {:state {}
                                     :target {:owner-address account :account-address account}
                                     :plan {:cancel-orders [{:coin "GONE" :oid 7}]}
                                     :rows []
                                     :started-at-ms 1000})
          (.then (fn [{:keys [ok? message]}]
                   (is (false? ok?))
                   (is (= (str "Couldn't cancel 1 resting order — no new orders were sent "
                               "(couldn't resolve their market ids). Cancel it from the trade "
                               "ticket, then resume.")
                          message))
                   (is (= [] @sent))))
          (.catch (async-support/unexpected-error (fn [])))
          (.then (fn [_] (done)))))))

(defn- send-row!
  "Sends the order in `row`. Resolves to what is known about it, and how many orders left."
  [row answer-by-type]
  (let [orders (atom 0)]
    (-> (#'execution-adapter/submit-execution-row!
         (fn [_store _address {:keys [type]} & _]
           (when (= "order" type)
             (swap! orders inc))
           ((get answer-by-type type)))
         (atom {})
         {:owner-address account :options {}}
         (merge {:row-id "perp:BTC" :status :ready} row))
        (.then (fn [{:keys [status submit-outcome]}]
                 [status submit-outcome @orders])))))

(deftest an-order-whose-first-step-fails-is-known-as-not-sent-test
  (async done
    (let [row {:request {:pre-actions [{:type "updateLeverage" :asset 0}]
                         :action {:type "order" :orders [{:a 0 :b true :p "100" :s "1"}]}}}
          refuses #(js/Promise.resolve {:status "err" :response "Too many requests."})
          loses-answer #(js/Promise.reject (ex-info "No answer." {:delivery :unknown}))]
      (-> (js/Promise.all
           #js [(send-row! row {"updateLeverage" refuses})
                (send-row! row {"updateLeverage" loses-answer})
                (send-row! {:request {}} {})
                (send-row! row {"updateLeverage" #(js/Promise.resolve {:status "ok"})
                                "order" loses-answer})])
          (.then (fn [outcomes]
                   (is (= [[:failed :not-sent 0]
                           [:failed :not-sent 0]
                           [:failed :not-sent 0]
                           [:failed :unknown 1]]
                          (vec outcomes)))))
          (.catch (async-support/unexpected-error (fn [])))
          (.then (fn [_] (done)))))))
