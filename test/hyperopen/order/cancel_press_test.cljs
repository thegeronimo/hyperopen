(ns hyperopen.order.cancel-press-test
  "What a press on Cancel cancels. The rows move up as soon as one of them is cancelled."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.requests :as requests]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.trader :as trader]
            [hyperopen.websocket.user-runtime.handlers :as handlers]))

(def ^:private other-wallet "0x3333333333333333333333333333333333333333")

(defn- order-row
  [oid]
  {:coin "BTC" :oid oid :side "B" :sz "1" :limitPx "100"})

(defn- twap-row
  [twap-id]
  {:coin "BTC" :twap-id twap-id})

(defn- told-of-twaps!
  [{:keys [store]} states]
  ((handlers/twap-states-handler store)
   {:channel "twapStates"
    :data {:user exchange/owner-address
           :states states}}))

(defn- running!
  "The exchange tells which TWAPs are running, and how much of each is `done`."
  ([t twap-ids]
   (running! t twap-ids "0"))
  ([t twap-ids done]
   (told-of-twaps! t (mapv #(vector % {:coin "BTC" :executedSz done}) twap-ids))))

(def ^:private three-orders
  (assoc trader/ready-to-trade :orders {:open-orders (mapv order-row [1 2 3])}))

(defn- cancelled
  [{:keys [carried-out]}]
  (mapcat (fn [{:keys [action]}]
            (or (some->> (:cancels action) (map :o))
                [(:t action)]))
          @carried-out))

(defn- each!
  "Runs `f` for each of `cases`, with three orders and five TWAPs in the lists. A case
  can say what the exchange answers with `:answer`."
  [done f cases]
  (-> (exchange/in-order
       (fn [case*]
         (exchange/with-exchange
          {:script [:ok]
           :state three-orders
           :answer (some->> (:answer case*) constantly)}
          (fn [{:keys [now] :as exchange*}]
            (let [t (trader/trader exchange*)]
              (running! t [1 2 3 4 5])
              (swap! now + requests/double-press-ms)
              (testing case*
                (f t case*))))))
       cases)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- press-later!
  [{:keys [now] :as t} later-ms action-id & args]
  (swap! now + later-ms)
  (apply trader/press! t action-id args))

(defn- click-every!
  "Clicks once for each of `rows`, `gap-ms` apart, on what is under the pointer by then."
  [t gap-ms action-id rows]
  (js/Promise.all
   (into-array
    (map-indexed (fn [idx row]
                   (press-later! t (if (zero? idx) 0 gap-ms) action-id row))
                 rows))))

(deftest a-double-click-cancels-one-order-test
  (async done
    (each!
     done
     (fn [t [later-ms expected]]
       (-> (click-every! t later-ms :actions/cancel-order (map order-row [1 2]))
           (.then (fn [_]
                    (is (= expected (cancelled t)))))))
     [[0 [1]]
      [(- requests/double-press-ms 50) [1]]
      [requests/double-press-ms [1 2]]])))

(defn- terminate-every!
  [t gap-ms twap-ids]
  (click-every! t gap-ms :actions/cancel-twap (map twap-row twap-ids)))

(deftest clicking-on-until-the-twap-goes-ends-that-one-only-test
  (async done
    (each!
     done
     (fn [{:keys [posts now] :as t} [gap-ms clicks-before clicks-after]]
       (-> (terminate-every! t gap-ms (repeat clicks-before 1))
           (.then (fn [_]
                    (is (= 1 (count @posts)) "Clicking on sends nothing more.")
                    (running! t [2 3 4 5])
                    (swap! now + 30)
                    (terminate-every! t gap-ms (repeat clicks-after 2))))
           (.then (fn [_]
                    (is (= [1] (cancelled t)))
                    (press-later! t requests/double-press-ms :actions/cancel-twap (twap-row 2))))
           (.then (fn [_]
                    (testing "after a pause a click is a new decision"
                      (is (= [1 2] (cancelled t))))))))
     [[33 60 30]
      [300 4 4]
      [(- requests/double-press-ms 50) 2 2]])))

(deftest a-twap-that-the-list-calls-finished-has-left-the-table-test
  (async done
    (each!
     done
     (fn [{:keys [now] :as t} finished]
       (let [others (mapv #(vector % {:coin "BTC"}) [2 3 4 5])]
         (-> (trader/press! t :actions/cancel-twap (twap-row 1))
             (.then (fn [_]
                      (swap! now + 3000)
                      (told-of-twaps! t (into [finished] others))
                      (press-later! t 100 :actions/cancel-twap (twap-row 2))))
             (.then (fn [_]
                      (is (= [1] (cancelled t)))
                      (swap! now + requests/double-press-ms)
                      (told-of-twaps! t others)
                      (trader/press! t :actions/cancel-twap (twap-row 2))))
             (.then (fn [_]
                      (is (= [1 2] (cancelled t))
                          "No row moves when a finished one goes from the list."))))))
     [[1 {:coin "BTC" :finished true}]
      {:twapId 1 :state {:coin "BTC" :finished true}}
      {:twapId 1 :coin "BTC" :finished true}])))

(defn- twap-answer
  [status]
  {:status "ok" :response {:type "twapCancel" :data {:status status}}})

(deftest a-press-on-a-twap-that-has-just-ended-sends-nothing-more-test
  (async done
    (each!
     done
     (fn [{:keys [posts] :as t} _]
       (-> (trader/press! t :actions/cancel-twap (twap-row 1))
           (.then (fn [_] (press-later! t 300 :actions/cancel-twap (twap-row 1))))
           (.then (fn [_]
                    (is (= 1 (count @posts)) "Its row stays until the list says otherwise.")
                    (press-later! t requests/double-press-ms :actions/cancel-twap (twap-row 1))))
           (.then (fn [_]
                    (is (= 2 (count @posts)) "Whoever comes back to it can press again.")))))
     [{:answer (twap-answer "success")}
      {:answer (twap-answer {:error "TWAP was never placed, already canceled, or filled."})}])))

(deftest a-press-just-after-the-row-has-gone-ends-no-other-twap-test
  (async done
    (each!
     done
     (fn [{:keys [now] :as t} row-goes-after-ms]
       (-> (trader/press! t :actions/cancel-twap (twap-row 1))
           (.then (fn [_]
                    (swap! now + row-goes-after-ms)
                    (running! t [2 3 4 5])
                    (press-later! t 100 :actions/cancel-twap (twap-row 2))))
           (.then (fn [_]
                    (is (= [1] (cancelled t))
                        "Nothing had happened for a while, and then the rows moved.")))))
     [200 1000 6000])))

(deftest one-click-on-each-twap-ends-each-test
  (async done
    (each!
     done
     (fn [t gap-ms]
       (-> (terminate-every! t gap-ms [1 2 3 4 5])
           (.then (fn [_]
                    (is (= [1 2 3 4 5] (cancelled t))
                        "No row has moved, so each click is meant for its row.")))))
     [100 400 requests/double-press-ms])))

(deftest a-click-on-yet-another-twap-counts-after-the-rows-have-moved-test
  (async done
    (each!
     done
     (fn [t _]
       (-> (trader/press! t :actions/cancel-twap (twap-row 1))
           (.then (fn [_]
                    (running! t [2 3 4 5])
                    (terminate-every! t 200 [3 5])))
           (.then (fn [_]
                    (is (= [1 5] (cancelled t)))))))
     [:the-first-one-may-be-for-the-row-above])))

(deftest the-first-twap-of-a-list-can-be-ended-at-once-test
  (async done
    (each!
     done
     (fn [{:keys [now] :as t} _]
       (running! t [])
       (swap! now + requests/double-press-ms)
       (running! t [6])
       (-> (press-later! t 50 :actions/cancel-twap (twap-row 6))
           (.then (fn [_]
                    (is (= [6] (cancelled t)))))))
     [:no-row-was-there-before])))

(deftest a-list-that-only-reports-progress-holds-nothing-up-test
  (async done
    (each!
     done
     (fn [t _]
       (running! t [5 4 3 2 1] "0.1")
       (-> (press-later! t 100 :actions/cancel-twap (twap-row 2))
           (.then (fn [_]
                    (is (= [2] (cancelled t)))))))
     [:the-same-twaps])))

(deftest a-twap-that-could-not-be-ended-can-be-tried-again-at-once-test
  (async done
    (each!
     done
     (fn [{:keys [posts] :as t} _]
       (-> (trader/press! t :actions/cancel-twap (twap-row 1))
           (.then (fn [_] (press-later! t 300 :actions/cancel-twap (twap-row 1))))
           (.then (fn [_]
                    (is (= 2 (count @posts)))))))
     [{:answer {:status "err" :response "Must deposit before performing actions."}}
      {:answer (twap-answer {:error "Too many requests."})}])))

(deftest clicking-on-over-the-orders-takes-one-after-the-other-test
  (async done
    (each!
     done
     (fn [t [gap-ms rows expected]]
       (-> (click-every! t gap-ms :actions/cancel-order (map order-row rows))
           (.then (fn [_]
                    (is (= expected (cancelled t)))))))
     [[300 [1 2 2 3 3] [1 2 3]]
      [requests/double-press-ms [1 2 3] [1 2 3]]])))

(deftest the-click-after-cancel-all-cancels-nothing-else-test
  (async done
    (each!
     done
     (fn [t [later-ms expected]]
       (trader/press! t :actions/confirm-cancel-visible-open-orders (mapv order-row [1 2]) nil)
       (-> (js/Promise.all
            #js [(trader/press! t :actions/submit-cancel-visible-open-orders-confirmation)
                 (press-later! t later-ms :actions/cancel-order (order-row 3))])
           (.then (fn [_]
                    (is (= expected (cancelled t)))))))
     [[100 [1 2]]
      [requests/double-press-ms [1 2 3]]])))

(deftest a-row-that-comes-back-can-be-cancelled-again-at-once-test
  (async done
    (each!
     done
     (fn [t _]
       (-> (trader/press! t :actions/cancel-order (order-row 1))
           (.then (fn [_] (press-later! t 100 :actions/cancel-order (order-row 1))))
           (.then (fn [_]
                    (is (= [1 1] (cancelled t)))))))
     [:the-same-order])))

(deftest the-question-about-all-orders-is-answered-for-its-account-only-test
  (async done
    (each!
     done
     (fn [{:keys [store] :as t} [label switch!]]
       (trader/press! t :actions/confirm-cancel-visible-open-orders (mapv order-row [1 2]) nil)
       (switch! t)
       (-> (trader/press! t :actions/submit-cancel-visible-open-orders-confirmation)
           (.then (fn [_]
                    (testing label
                      (is (= [] (cancelled t)))
                      (is (= requests/account-changed-message
                             (get-in @store [:orders :cancel-error])))
                      (is (false? (get-in @store [:account-info :open-orders
                                                  :cancel-visible-confirmation :open?]))))))))
     [["a subaccount" trader/use-subaccount!]
      ["another wallet" (fn [{:keys [store]}]
                          (swap! store assoc-in [:wallet :address] other-wallet))]])))
