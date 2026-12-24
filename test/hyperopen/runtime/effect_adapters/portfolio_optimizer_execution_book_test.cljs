(ns hyperopen.runtime.effect-adapters.portfolio-optimizer-execution-book-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as optimizer-adapters]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-book :as book]
            [hyperopen.test-support.async :as async-support]))

(def ^:private account "0x1111111111111111111111111111111111111111")
(def ^:private other-account "0x2222222222222222222222222222222222222222")

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(deftest the-exchange-is-asked-anew-about-every-venue-and-all-twaps-test
  (async done
    (let [asked (atom [])
          answer! (fn answer!
                    ([body] (answer! body {}))
                    ([body opts]
                     (swap! asked conj [body (:dedupe-key opts)])
                     (js/Promise.resolve
                      (if (= "twapHistory" (get body "type"))
                        [:twaps]
                        [(get body "dex")])))
                    ([body opts _attempt] (answer! body opts)))]
      (-> (with-redefs [api-state/post-info! answer!]
            (js/Promise.all #js [(book/request-open-orders! account #{"" "xyz"})
                                 (book/request-open-orders! account #{"" "xyz"})]))
          (.then (fn [answers]
                   (is (= (repeat 2 {:twap-history [:twaps]
                                     :orders-by-venue {"" [nil] "xyz" ["xyz"]}})
                          (vec answers)))
                   (is (= {{"type" "twapHistory" "user" account} 2
                           {"type" "frontendOpenOrders" "user" account} 2
                           {"type" "frontendOpenOrders" "user" account "dex" "xyz"} 2}
                          (frequencies (map first @asked))))
                   (is (= 6 (count (set (map second @asked))))
                       "no request takes the answer of another")))
          (finally! done)))))

(deftest a-check-that-gets-no-answer-ends-test
  (async done
    (let [set-timeout! platform/set-timeout!
          limits (atom #{})]
      (set! platform/set-timeout! (fn [f ms]
                                    (swap! limits conj ms)
                                    (js/setImmediate f)))
      (-> (js/Promise.all
           (into-array
            (map (fn [request-open-orders!]
                   (book/check! request-open-orders!
                                (atom {})
                                {:state {}
                                 :account-address account
                                 :plan {:rows []}
                                 :asked-at-ms 1000}))
                 [(fn [& _] (js/Promise. (fn [_ _])))
                  (fn [& _] (throw (js/Error. "broken")))
                  (fn [& _] nil)])))
          (.then (fn [outcomes]
                   (is (= (repeat 3 {:ok? false
                                     :message "Your open orders could not be checked. No orders were sent. Try again in a moment."})
                          (vec outcomes)))
                   (is (= #{20000} @limits))))
          (.finally #(set! platform/set-timeout! set-timeout!))
          (finally! done)))))

(deftest the-tab-learns-which-twaps-are-running-test
  (async done
    (let [store (atom {:wallet {:address account}})
          noted #(get-in @store contracts/execution-working-twaps-path)
          history [{:twapId 2 :status {:status "activated"} :state {:coin "xyz:NVDA" :sz "3"}}
                   {:twapId 1 :status {:status "finished"} :state {:coin "BTC" :sz "3"}}]
          asked (atom [])
          opens-tab! (fn [answer]
                       (with-redefs [optimizer-adapters/*refresh-account-open-orders!* (fn [_] nil)
                                     optimizer-adapters/*request-twap-history!*
                                     (fn [address]
                                       (swap! asked conj address)
                                       (answer))]
                         (optimizer-adapters/refresh-portfolio-optimizer-open-orders-effect
                          nil store)))
          running {:account-address account :twaps [[2 {:coin "xyz:NVDA" :sz "3"}]]}]
      (-> (opens-tab! #(js/Promise.resolve history))
          (.then (fn []
                   (is (= running (noted)))
                   (opens-tab! #(js/Promise.reject (js/Error. "429")))))
          (.then (fn []
                   (opens-tab! #(js/Promise.resolve nil))))
          (.then (fn []
                   (is (= running (noted)) "without an answer the list stays as it is")
                   (opens-tab! (fn []
                                 (swap! store assoc-in [:wallet :address] other-account)
                                 (js/Promise.resolve [])))))
          (.then (fn []
                   (is (= running (noted)) "a late answer does not count for the next account")
                   (is (= (repeat 4 account) @asked))
                   (swap! store dissoc :wallet)
                   (testing "nobody is asked about without an account"
                     (is (nil? (opens-tab! #(throw (js/Error. "asked"))))))))
          (finally! done)))))
