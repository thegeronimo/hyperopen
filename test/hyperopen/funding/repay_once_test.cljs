(ns hyperopen.funding.repay-once-test
  "Repay in the Balances table, played through the real action, effect, guard and sender."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.funding.actions :as actions]
            [hyperopen.funding.effects :as effects]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]
            [hyperopen.test-support.trader :as trader]
            [hyperopen.wallet.agent-runtime.errors :as errors]))

(def ^:private usdh 360)

(defn- page
  [toasts & [refresh!]]
  {:effects/api-submit-funding-repay
   (fn [_ store request]
     (effects/api-submit-funding-repay!
      {:store store
       :request request
       :dispatch! (or refresh! (fn [& _] nil))
       :submit-borrow-lend! trading-api/submit-borrow-lend!
       :exchange-response-error errors/exchange-response-error
       :runtime-error-message errors/runtime-error-message
       :show-toast! (fn [_ kind message]
                      (swap! toasts conj [kind (or (:message message) message)]))}))})

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-double-click-repays-once-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [[step toast clicking-on]]
        (exchange/with-exchange
         {:script [step :refused]}
         (fn [{:keys [store posts now] :as world}]
           (let [toasts (atom [])
                 press! #(first (press/press! store (page toasts) actions/submit-funding-repay %))
                 first-click (press! usdh)]
             (is (nil? (press! usdh)))
             (-> first-click
                 (.then (fn [_]
                          (testing (str step ", the second click comes after the answer")
                            (is (nil? (press! usdh)))
                            (is (= 1 (count (distinct (map :nonce @posts)))))
                            (is (= [toast] @toasts)))
                          (swap! now + 300)
                          (press! usdh)
                          (swap! now + 300)
                          (press! usdh)))
                 (.then (fn [_]
                          (testing (str step ", clicking on and on")
                            (is (= clicking-on (count (distinct (map :nonce @posts))))))
                          (trader/pass-time! world)))
                 (.then (fn [_]
                          (testing (str step ", a later press is a new decision")
                            (press! usdh))))
                 (.then (fn [_]
                          (is (= (inc clicking-on) (count (distinct (map :nonce @posts))))))))))))
      [[:ok [:success "Repay submitted."] 1]
       [:refused [:error "Repay failed: Insufficient margin."] 2]]))))

(deftest a-repayment-that-went-through-is-not-called-failed-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok]}
      (fn [{:keys [store carried-out now]}]
        (let [toasts (atom [])
              handlers (page toasts (fn [& _] (throw (js/Error. "Cannot refresh."))))
              click! #(first (press/press! store handlers actions/submit-funding-repay usdh))]
          (-> (click!)
              (.catch (fn [err]
                        (is (= "Cannot refresh." (.-message err)))))
              (.then (fn [_]
                       (exchange/in-order (fn [_] (swap! now + 300) (click!))
                                          (range 5))))
              (.then (fn [_]
                       (is (= 1 (count @carried-out)) "Clicking on repays nothing again.")
                       (is (= [[:success "Repay submitted."]] @toasts))
                       (is (= requests/pause-message
                              (get-in @store [:ui :toast :message])))
                       (swap! store assoc-in [:ui :toast] nil)
                       (swap! now + 300)
                       (click!)))
              (.then (fn [_]
                       (is (nil? (get-in @store [:ui :toast])) "The hint comes once."))))))))))

(deftest clicking-on-after-a-lost-answer-repays-once-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:lost]}
      (fn [{:keys [store posts now] :as world}]
        (let [toasts (atom [])
              click! #(first (press/press! store (page toasts) actions/submit-funding-repay usdh))
              signed #(count (distinct (map :nonce @posts)))]
          (-> (click!)
              (.then (fn [_]
                       (exchange/in-order (fn [_] (swap! now + 300) (click!))
                                          (range 5))))
              (.then (fn [_]
                       (is (= 1 (signed)))
                       (is (= 1 (count @toasts)) "What is not known is said once.")
                       (is (not (re-find #"failed" (second (first @toasts)))))
                       (trader/pass-time! world)))
              (.then (fn [_] (click!)))
              (.then (fn [_]
                       (is (= 2 (signed)) "A later press is a new decision."))))))))))

(deftest another-token-is-not-held-up-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok]}
      (fn [{:keys [store carried-out]}]
        (let [press! #(first (press/press! store (page (atom [])) actions/submit-funding-repay %))]
          (.then (js/Promise.all #js [(press! usdh) (press! 0)])
                 (fn [_]
                   (is (= #{usdh 0} (set (map (comp :token :action) @carried-out))))))))))))
