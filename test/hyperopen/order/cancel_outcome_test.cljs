(ns hyperopen.order.cancel-outcome-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.order.effects.cancel :as cancel]
            [hyperopen.platform :as platform]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.trader :as trader]))

(def ^:private gone
  {:error "Order was never placed, already canceled, or filled. asset=0"})

(defn- order-row
  [oid]
  {:coin "BTC" :oid oid :side "B" :sz "1" :limitPx "100"})

(defn- with-orders!
  "Runs `f` with a trader who sees the orders `shown`, of which only those in `on-the-book`
  are still open. The exchange refuses to cancel those in `kept`."
  [{:keys [script shown on-the-book kept]} f]
  (let [book (atom (set on-the-book))
        cancel-one! (fn [{:keys [o]}]
                      (cond
                        (contains? (set kept) o) {:error "Cannot cancel now."}
                        (contains? @book o) (do (swap! book disj o) "success")
                        :else gone))]
    (exchange/with-exchange
     {:script script
      :state (assoc trader/ready-to-trade :orders {:open-orders (mapv order-row shown)})
      :answer (fn [{:keys [cancels]}]
                {:status "ok"
                 :response {:type "cancel" :data {:statuses (mapv cancel-one! cancels)}}})}
     (fn [exchange*]
       (f (assoc (trader/trader exchange*) :book book))))))

(defn- shown-oids
  [{:keys [store]}]
  (mapv :oid (get-in @store [:orders :open-orders])))

(defn- hidden-oids
  [{:keys [store]}]
  (get-in @store [:orders :pending-cancel-oids]))

(defn- cancel-orders!
  [t & oids]
  (trader/press! t :actions/cancel-visible-open-orders (mapv order-row oids)))

(defn- finish
  [promise done]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-cancel-whose-first-answer-is-lost-is-not-reported-as-failed-test
  (async done
    (finish
     (with-orders!
      {:script [:lost :ok] :shown [42 43] :on-the-book [42 43]}
      (fn [{:keys [store book toasts dispatched] :as t}]
        (-> (cancel-orders! t 42)
            (.then (fn [_]
                     (is (= #{43} @book))
                     (is (nil? (get-in @store [:orders :cancel-error])))
                     (is (= [[:info "The order was already filled or canceled."]] @toasts))
                     (is (= [43] (shown-oids t)))
                     (is (nil? (hidden-oids t)))
                     (is (= [[:actions/refresh-order-history]] @dispatched)))))))
     done)))

(deftest each-order-of-a-cancel-is-reported-as-what-it-is-test
  (async done
    (finish
     (exchange/in-order
      (fn [[on-the-book kept expected-toast expected-shown expected-error]]
        (with-orders!
         {:script [:ok] :shown [1 2 3] :on-the-book on-the-book :kept kept}
         (fn [{:keys [store toasts] :as t}]
           (.then (cancel-orders! t 1 2 3)
                  (fn [_]
                    (testing [on-the-book kept]
                      (is (= [expected-toast] @toasts))
                      (is (= expected-shown (shown-oids t)))
                      (is (= expected-error (get-in @store [:orders :cancel-error])))))))))
      [[[1 2 3] [] [:success "3 orders canceled."] [] nil]
       [[1 3] [] [:success "2 orders canceled. 1 was already filled or canceled."] [] nil]
       [[1] [] [:success "Order canceled. 2 were already filled or canceled."] [] nil]
       [[] [] [:info "The orders were already filled or canceled."] [] nil]
       [[1 3] [3]
        [:error "Order cancellation partially failed: Order 3: Cannot cancel now."] [3]
        "Order 3: Cannot cancel now."]
       [[1 2 3] [1 2 3]
        [:error (str "Order cancellation failed: Order 1: Cannot cancel now.; "
                     "Order 2: Cannot cancel now.; Order 3: Cannot cancel now.")]
        [1 2 3]
        "Order 1: Cannot cancel now.; Order 2: Cannot cancel now.; Order 3: Cannot cancel now."]])
     done)))

(deftest an-order-that-is-gone-does-not-come-back-with-an-older-answer-test
  (async done
    (finish
     (with-orders!
      {:script [:ok] :shown [42] :on-the-book []}
      (fn [{:keys [store] :as t}]
        (.then (cancel-orders! t 42)
               (fn [_]
                 (is (= #{42} (get-in @store [:orders :recently-canceled-oids])))))))
     done)))

(deftest an-order-is-shown-again-while-its-cancel-has-no-answer-test
  (async done
    (finish
     (exchange/in-order
      (fn [step]
        (with-orders!
         {:script [step] :shown [42] :on-the-book [42]}
         (fn [{:keys [store now toasts] :as t}]
           (let [pressed-at @now
                 shown-again-after (atom nil)
                 press (cancel-orders! t 42)]
             (is (= #{42} (hidden-oids t)) "It is hidden at once.")
             (add-watch store ::shown-again
                        (fn [_ _ _ state]
                          (when (and (nil? @shown-again-after)
                                     (nil? (get-in state [:orders :pending-cancel-oids])))
                            (reset! shown-again-after (- @now pressed-at)))))
             (.then press
                    (fn [_]
                      (testing step
                        (is (<= cancel/longest-hidden-ms
                                @shown-again-after
                                (+ cancel/longest-hidden-ms 200)))
                        (is (= [:info "Still canceling. The exchange has not answered yet."]
                               (first @toasts)))
                        (is (= [:error 2] [(first (last @toasts)) (count @toasts)]))
                        (is (nil? (hidden-oids t))))))))))
      [:unsent :silent :busy])
     done)))

(deftest an-order-whose-cancel-did-not-leave-is-shown-again-at-once-test
  (async done
    (finish
     (with-orders!
      {:script [:ok] :shown [42] :on-the-book [42]}
      (fn [{:keys [book toasts now] :as t}]
        (exchange/signing-code-fails!)
        (let [press (cancel-orders! t 42)]
          (is (= #{42} (hidden-oids t)))
          (.then press
                 (fn [_]
                   (is (= #{42} @book))
                   (is (nil? (hidden-oids t)))
                   (is (= [:error 1] [(first (first @toasts)) (count @toasts)]))
                   (is (< @now (+ exchange/start-ms cancel/longest-hidden-ms))))))))
     done)))

(deftest an-answered-cancel-says-nothing-more-later-test
  (async done
    (finish
     (with-orders!
      {:script [:ok] :shown [42 43] :on-the-book [42 43]}
      (fn [{:keys [toasts now] :as t}]
        (-> (cancel-orders! t 42)
            (.then (fn [_]
                     (js/Promise. (fn [resolve _]
                                    (platform/set-timeout!
                                     resolve (* 2 cancel/longest-hidden-ms))))))
            (.then (fn [_]
                     (is (< (+ exchange/start-ms cancel/longest-hidden-ms) @now))
                     (is (= [[:success "Order canceled."]] @toasts)))))))
     done)))

(deftest a-twap-that-has-ended-is-not-reported-as-a-failed-termination-test
  (async done
    (finish
     (exchange/in-order
      (fn [[status expected-toast expected-error refreshed?]]
        (exchange/with-exchange
         {:script [:ok]
          :state trader/ready-to-trade
          :answer (constantly {:status "ok" :response {:type "twapCancel" :data {:status status}}})}
         (fn [{:keys [store] :as exchange*}]
           (let [{:keys [toasts dispatched] :as t} (trader/trader exchange*)]
             (.then (trader/press! t :actions/cancel-twap {:coin "BTC" :twapId 7})
                    (fn [_]
                      (testing status
                        (is (= [expected-toast] @toasts))
                        (is (= expected-error (get-in @store [:orders :cancel-error])))
                        (is (= refreshed? (boolean (seq @dispatched)))))))))))
      [["success" [:success "TWAP terminated."] nil true]
       [{:error "TWAP was never placed, already canceled, or filled."}
        [:info "The TWAP had already ended."] nil true]
       [{:error "Cannot cancel now."}
        [:error "TWAP termination failed: Cannot cancel now."] "Cannot cancel now." false]])
     done)))
