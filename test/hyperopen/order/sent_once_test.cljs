(ns hyperopen.order.sent-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.account.requests :as requests]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.runtime.account-requests :as account-requests]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.trader :as trader]))

(def ^:private unknown-outcome-message
  "The exchange already has this request. It may have gone through. Check your account before sending it again.")

(def ^:private reopen-message
  (str requests/account-changed-message " Close this window and open it again."))

(defn- story!
  "Runs `f` with a trader for each of `dialogs`, one after the other."
  [done {:keys [dialogs script state]} f]
  (-> (exchange/in-order
       (fn [dialog]
         (exchange/with-exchange
          {:script script :state (merge trader/ready-to-trade state)}
          (fn [exchange*]
            (f (trader/trader exchange*) dialog))))
       dialogs)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(def ^:private every-dialog
  [:ticket :close :tpsl :margin])

(deftest a-double-press-sends-one-request-test
  (async done
    (story! done {:dialogs every-dialog :script [:ok]}
            (fn [t dialog]
              (trader/open! t dialog "BTC")
              (let [first-press (trader/submit! t dialog)
                    second-press (trader/submit! t dialog)]
                (when (contains? #{:tpsl :margin} dialog)
                  (is (nil? (trader/error-of t dialog))
                      "A dialog that says it is sending needs no more words."))
                (-> (js/Promise.all #js [first-press second-press])
                    (.then (fn [_]
                             (testing dialog
                               (is (= 1 (trader/carried-out t dialog)))
                               (is (nil? (trader/error-of t dialog))))))))))))

(deftest clicking-until-something-happens-sends-one-request-test
  (async done
    (story! done {:dialogs (for [dialog [:ticket :close]
                                 answer-takes-ms [0 900 6000]
                                 more-clicks [1 2 3 10]]
                             [dialog answer-takes-ms more-clicks])
                  :script [:ok]}
            (fn [{:keys [carried-out now] :as t} [dialog answer-takes-ms more-clicks :as story]]
              (add-watch carried-out ::under-way (fn [& _] (swap! now + answer-takes-ms)))
              (trader/open! t dialog "BTC")
              (-> (trader/submit! t dialog)
                  (.then (fn [_] (trader/click-on! t dialog more-clicks)))
                  (.then (fn [_]
                           (testing story
                             (is (= 1 (trader/carried-out t dialog)))
                             (is (= (when (< 2 more-clicks) requests/pause-message)
                                    (trader/error-of t dialog))
                                 "Whoever goes on clicking may be waiting for another one."))
                           (trader/pass-time! t)))
                  (.then (fn [_] (trader/submit! t dialog)))
                  (.then (fn [_]
                           (testing story
                             (is (= 2 (trader/carried-out t dialog))
                                 "Later it is a new decision.")
                             (is (nil? (trader/error-of t dialog)))))))))))

(deftest clicking-on-after-a-refusal-tries-again-test
  (async done
    (story! done {:dialogs [[:ticket [:ok :refused :ok]]
                            [:ticket [:refused :ok]]
                            [:close [:refused :ok]]
                            [:tpsl [:refused :ok]]]
                  :script [:ok]}
            (fn [{:keys [script] :as t} [dialog answers :as story]]
              (reset! script answers)
              (trader/open! t dialog "BTC")
              (-> (trader/submit! t dialog)
                  (.then (fn [_]
                           (is (= 0 (trader/carried-out t dialog)))
                           (trader/click-on! t dialog 1)))
                  (.then (fn [_]
                           (testing story
                             (is (= 0 (trader/carried-out t dialog))
                                 "Nobody has read the reason that soon.")
                             (is (= (not= :close dialog) (some? (trader/error-of t dialog)))
                                 "Closing tells the reason in a toast."))
                           (trader/click-on! t dialog 1)))
                  (.then (fn [_]
                           (testing story
                             (is (= 1 (trader/carried-out t dialog))
                                 "Nobody is locked out of closing a position.")
                             (is (nil? (trader/error-of t dialog)))))))))))

(deftest an-answer-that-cannot-be-shown-is-not-taken-for-a-refusal-test
  (async done
    (story! done {:dialogs [:ticket :close :tpsl :margin] :script [:ok]}
            (fn [exchange* dialog]
              (let [toast-breaks? (atom true)
                    t (trader/trader exchange* {:on-toast (fn []
                                                            (when @toast-breaks?
                                                              (throw (js/Error. "Cannot show it."))))})
                    submit! #(.catch (trader/submit! t dialog) (fn [_] nil))]
                (trader/open! t dialog "BTC")
                (-> (submit!)
                    (.then (fn [_]
                             (reset! toast-breaks? false)
                             (when (contains? #{:tpsl :margin} dialog)
                               (trader/open! t dialog "BTC"))
                             (exchange/in-order (fn [_]
                                                  (swap! (:now t) + 300)
                                                  (submit!))
                                                (range 5))))
                    (.then (fn [_]
                             (testing dialog
                               (is (= 1 (trader/carried-out t dialog)))
                               (is (= requests/unconfirmed-message
                                      (trader/error-of t dialog))))))))))))

(defn- click-on-after!
  "Presses the button of the ticket, whose order the exchange answers with `statuses`, and
  clicks on five times. `f` gets the trader."
  [done {:keys [form statuses]} f]
  (-> (exchange/with-exchange
       {:script [:ok]
        :state (update trader/ready-to-trade :order-form merge form)
        :answer (fn [{:keys [type]}]
                  {:status "ok"
                   :response {:type type
                              :data {:statuses (when (= "order" type) statuses)}}})}
       (fn [exchange*]
         (let [t (trader/trader exchange*)]
           (-> (trader/submit! t :ticket)
               (.then (fn [_] (trader/click-on! t :ticket 5)))
               (.then (fn [_] (f t)))))))
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest an-order-taken-in-part-is-not-sent-again-by-clicking-on-test
  (async done
    (click-on-after!
     done
     {:statuses [{:resting {:oid 1}} {:error "Invalid TP/SL price."}]}
     (fn [t]
       (is (= 1 (trader/carried-out t :ticket)))
       (is (= "Order 2: Invalid TP/SL price." (trader/error-of t :ticket))
           "What is missing matters more than how to send another one.")))))

(deftest a-refused-order-whose-legs-would-wait-for-it-is-not-taken-in-part-test
  (async done
    (click-on-after!
     done
     {:form {:tp {:enabled? true :trigger "130" :is-market true :limit ""}}
      :statuses [{:error "Insufficient margin to place order."} "waitingForFill"]}
     (fn [t]
       (is (= "Order 1: Insufficient margin to place order." (trader/error-of t :ticket)))
       (is (< 1 (trader/carried-out t :ticket))
           "Nothing was placed, so clicking on tries again.")))))

(deftest a-refused-order-keeps-its-reason-on-a-double-press-test
  (async done
    (story! done {:dialogs [:ticket] :script [:ok :refused]}
            (fn [t dialog]
              (-> (trader/submit! t dialog)
                  (.then (fn [_] (trader/submit! t dialog)))
                  (.then (fn [_]
                           (is (= 0 (trader/carried-out t dialog)))
                           (is (= "Insufficient margin." (trader/error-of t dialog))))))))))

(deftest an-order-does-not-go-out-after-a-night-asleep-test
  (async done
    (story! done {:dialogs [:ticket] :script [:ok]}
            (fn [{:keys [posts carried-out now] :as t} dialog]
              (add-watch carried-out ::sleep
                         (fn [_ _ _ done]
                           (when (= 1 (count done))
                             (swap! now + (* 8 60 60000)))))
              (-> (trader/submit! t dialog)
                  (.then (fn [_]
                           (is (= ["updateLeverage"] (map (comp :type :action) @posts))
                               "The computer slept while the leverage was being set.")
                           (is (= time-limit/interrupted-message (trader/error-of t dialog)))
                           (trader/pass-time! t)))
                  (.then (fn [_] (trader/submit! t dialog)))
                  (.then (fn [_]
                           (is (= 1 (trader/carried-out t dialog)) "Pressed again, it goes out.")
                           (is (nil? (trader/error-of t dialog))))))))))

(deftest after-a-lost-answer-the-next-press-asks-first-test
  (async done
    (story! done {:dialogs every-dialog :script [:ok]}
            (fn [{:keys [script posts toasts] :as t} dialog]
              (let [leverage (if (= :ticket dialog) [:ok] [])]
                (reset! script (into leverage [:lost :ok]))
                (trader/open! t dialog "BTC")
                (-> (trader/submit! t dialog)
                    (.then (fn [_]
                             (testing dialog
                               (is (= 1 (trader/carried-out t dialog)))
                               (is (= (if (= :margin dialog)
                                        (str "BTC long margin update not confirmed: "
                                             unknown-outcome-message)
                                        unknown-outcome-message)
                                      (last (last @toasts))))
                               (is (= [(get {:tpsl "TP/SL orders not confirmed"
                                             :margin "BTC long: margin update not confirmed"}
                                            dialog
                                            "Order not confirmed")
                                       unknown-outcome-message]
                                      (trader/lasting-notice t)))
                               (is (= (when-not (= :close dialog)
                                        unknown-outcome-message)
                                      (trader/error-of t dialog)))
                               (is (some #{[:actions/refresh-order-history]} @(:dispatched t))))
                             (trader/submit! t dialog)))
                    (.then (fn [_]
                             (testing dialog
                               (is (= 1 (trader/carried-out t dialog)))
                               (is (= requests/unconfirmed-message (trader/error-of t dialog))))
                             (reset! script [:ok])
                             (reset! posts [])
                             (trader/submit! t dialog)))
                    (.then (fn [_]
                             (testing dialog
                               (is (= 1 (trader/carried-out t dialog))
                                   "The second click of that press is no answer to the question.")
                               (is (= requests/unconfirmed-message (trader/error-of t dialog))))
                             (trader/pass-time! t)))
                    (.then (fn [_] (trader/submit! t dialog)))
                    (.then (fn [_]
                             (testing dialog
                               (is (= 2 (trader/carried-out t dialog))
                                   "Pressing again is allowed."))))))))))

(deftest an-unconfirmed-buy-does-not-hold-up-a-sell-or-a-close-test
  (async done
    (story! done {:dialogs [:ticket] :script [:ok :lost :ok]}
            (fn [{:keys [store script posts] :as t} _]
              (-> (trader/submit! t :ticket)
                  (.then (fn [_]
                           (reset! script [:ok])
                           (reset! posts [])
                           (trader/open! t :close "BTC")
                           (trader/submit! t :close)))
                  (.then (fn [_]
                           (is (= 2 (trader/carried-out t :close)))
                           (swap! store assoc-in [:order-form :side] :sell)
                           (trader/submit! t :ticket)))
                  (.then (fn [_]
                           (is (= 3 (trader/carried-out t :ticket))))))))))

(deftest a-reopened-dialog-does-not-send-again-while-the-answer-is-out-test
  (async done
    (story! done {:dialogs [:tpsl :margin] :script [:ok]}
            (fn [{:keys [store] :as t} dialog]
              (let [{:keys [close path]} (get trader/dialogs dialog)]
                (trader/open! t dialog "BTC")
                (let [first-press (trader/submit! t dialog)]
                  (trader/press! t close)
                  (trader/open! t dialog "BTC")
                  (trader/submit! t dialog)
                  (testing dialog
                    (is (= requests/under-way-message (trader/error-of t dialog)))
                    (is (not (get-in @store (conj path :submitting?)))))
                  (-> first-press
                      (.then (fn [_]
                               (testing dialog
                                 (is (= 1 (trader/carried-out t dialog)))
                                 (is (not (get-in @store (conj path :open?)))
                                     "It is done, so the dialog closes.")))))))))))

(deftest an-answer-leaves-the-dialog-of-another-position-alone-test
  (async done
    (-> (exchange/in-order
         (fn [answer]
           (exchange/with-exchange
            {:script [answer] :state trader/ready-to-trade}
            (fn [{:keys [store] :as exchange*}]
              (exchange/in-order
               (fn [dialog]
                 (let [t (trader/trader exchange*)
                       {:keys [path]} (get trader/dialogs dialog)]
                   (trader/open! t dialog "BTC")
                   (let [first-press (trader/submit! t dialog)
                         _ (trader/open! t dialog "ETH")
                         other-dialog (get-in @store path)]
                     (.then first-press
                            (fn [_]
                              (testing [answer dialog]
                                (is (= "ETH" (:coin other-dialog)))
                                (is (= other-dialog (get-in @store path)))))))))
               [:tpsl :margin]))))
         [:ok :refused])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest margin-added-from-outside-the-dialog-leaves-it-open-test
  (async done
    (story! done {:dialogs [:margin] :script [:ok]}
            (fn [{:keys [store handlers] :as t} dialog]
              (trader/open! t dialog "BTC")
              (let [open-dialog (get-in @store [:positions-ui :margin-modal])]
                (-> ((:effects/api-submit-position-margin handlers)
                     nil store {:action {:type "updateIsolatedMargin" :asset 0 :isBuy true :ntli 1000000}
                                :position {:coin "BTC" :dex nil :side :long}})
                    (.then (fn [_]
                             (is (= 1 (trader/carried-out t dialog)))
                             (is (= open-dialog
                                    (get-in @store [:positions-ui :margin-modal])))))))))))

(defn- add-margin-from-outside!
  [{:keys [store handlers]}]
  (let [effect-id :effects/api-submit-position-margin]
    ((account-requests/wrap-effect-handler effect-id (get handlers effect-id))
     nil store {:action {:type "updateIsolatedMargin" :asset 0 :isBuy true :ntli 1000000}
                :position {:coin "BTC" :dex nil :side :long}})))

(deftest margin-added-from-outside-the-dialog-asks-nothing-test
  (async done
    (story! done {:dialogs [:margin] :script [:lost :ok]}
            (fn [t dialog]
              (-> (add-margin-from-outside! t)
                  (.then (fn [_]
                           (is (= 1 (trader/carried-out t dialog)))
                           (add-margin-from-outside! t)))
                  (.then (fn [_]
                           (is (= 2 (trader/carried-out t dialog))))))))))

(deftest the-dialog-asks-after-margin-from-outside-it-was-not-confirmed-test
  (async done
    (story! done {:dialogs [:margin] :script [:lost :ok]}
            (fn [t dialog]
              (-> (add-margin-from-outside! t)
                  (.then (fn [_]
                           (trader/open! t dialog "BTC")
                           (trader/submit! t dialog)))
                  (.then (fn [_]
                           (is (= 1 (trader/carried-out t dialog)))
                           (is (= requests/unconfirmed-message (trader/error-of t dialog)))
                           (trader/pass-time! t)))
                  (.then (fn [_] (trader/submit! t dialog)))
                  (.then (fn [_]
                           (is (= 2 (trader/carried-out t dialog))))))))))

(deftest a-dialog-opened-for-another-account-sends-nothing-test
  (async done
    (story! done {:dialogs [:close :tpsl :margin] :script [:ok]}
            (fn [{:keys [store] :as t} dialog]
              (trader/open! t dialog "BTC")
              (trader/use-subaccount! t)
              (-> (trader/submit! t dialog)
                  (.then (fn [_]
                           (testing dialog
                             (is (= 0 (trader/carried-out t dialog)))
                             (is (= reopen-message (trader/error-of t dialog)))
                             (is (not (get-in @store (conj (:path (get trader/dialogs dialog))
                                                           :submitting?)))))
                           (trader/open! t dialog "BTC")
                           (trader/submit! t dialog)))
                  (.then (fn [_]
                           (testing dialog
                             (is (= [trader/subaccount]
                                    (map :vaultAddress @(:carried-out t))))))))))))

(deftest an-answer-is-shown-only-in-the-ticket-it-belongs-to-test
  (async done
    (-> (exchange/in-order
         (fn [move-on!]
           (exchange/with-exchange
            {:script [:ok :refused] :state trader/ready-to-trade}
            (fn [{:keys [store] :as exchange*}]
              (let [t (trader/trader exchange*)
                    press (trader/submit! t :ticket)]
                (is (true? (get-in @store [:order-form-runtime :submitting?])))
                (move-on! t)
                (.then press
                       (fn [_]
                         (is (nil? (trader/error-of t :ticket)))
                         (is (false? (get-in @store [:order-form-runtime :submitting?])))
                         (is (str/includes? (last (last @(:toasts t)))
                                            "Insufficient margin."))))))))
         [(fn [{:keys [store]}] (swap! store assoc :active-asset "ETH"))
          trader/use-subaccount!])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest an-order-does-not-leave-while-its-leverage-is-unclear-test
  (async done
    (story! done {:dialogs [:ticket] :script [:lost :ok]}
            (fn [{:keys [script posts] :as t} dialog]
              (-> (trader/submit! t dialog)
                  (.then (fn [_]
                           (is (= 0 (trader/carried-out t dialog)))
                           (is (= "The exchange did not confirm the leverage and margin mode. The order was not sent, so you can send it again."
                                  (trader/error-of t dialog)
                                  (last (last @(:toasts t)))))
                           (is (= "Order not sent" (first (trader/lasting-notice t))))
                           (trader/pass-time! t)))
                  (.then (fn [_]
                           (reset! script [:ok])
                           (reset! posts [])
                           (trader/submit! t dialog)))
                  (.then (fn [_]
                           (is (= 1 (trader/carried-out t dialog))
                               "The order never left, so nothing is asked."))))))))

(deftest a-question-that-was-asked-for-another-account-sends-nothing-test
  (async done
    (story! done {:dialogs [:ticket :close] :script [:ok]
                  :state {:trading-settings {:confirm-open-orders? true
                                             :confirm-close-position? true}}}
            (fn [{:keys [store] :as t} dialog]
              (trader/open! t dialog "BTC")
              (-> (trader/submit! t dialog)
                  (.then (fn [_]
                           (testing dialog
                             (is (true? (get-in @store [:order-submit-confirmation :open?])))
                             (is (= 0 (trader/carried-out t dialog))))
                           (trader/use-subaccount! t)
                           (trader/press! t :actions/confirm-order-submission)))
                  (.then (fn [_]
                           (testing dialog
                             (is (= 0 (trader/carried-out t dialog)))
                             (is (false? (get-in @store [:order-submit-confirmation :open?])))
                             (is (= requests/account-changed-message
                                    (trader/error-of t dialog)))))))))))

(deftest a-question-answered-twice-sends-one-order-test
  (async done
    (story! done {:dialogs [:ticket :close] :script [:ok]
                  :state {:trading-settings {:confirm-open-orders? true
                                             :confirm-close-position? true}}}
            (fn [t dialog]
              (trader/open! t dialog "BTC")
              (trader/submit! t dialog)
              (let [first-press (trader/press! t :actions/confirm-order-submission)
                    second-press (trader/press! t :actions/confirm-order-submission)]
                (-> (js/Promise.all #js [first-press second-press])
                    (.then (fn [_]
                             (testing dialog
                               (is (= 1 (trader/carried-out t dialog))))))))))))

(deftest a-cancel-without-a-clear-answer-is-not-called-failed-test
  (async done
    (story! done {:dialogs [:cancel] :script [:bad-gateway]}
            (fn [{:keys [store toasts dispatched] :as t} _]
              (-> (trader/press! t :actions/cancel-order {:coin "BTC" :oid 42 :asset-idx 0})
                  (.then (fn [_]
                           (is (= "No clear answer from the exchange. This may have gone through. Check your account before sending it again."
                                  (get-in @store [:orders :cancel-error])
                                  (last (last @toasts))))
                           (is (= "Order cancellation not confirmed"
                                  (first (trader/lasting-notice t))))
                           (is (some #{[:actions/refresh-order-history]} @dispatched))
                           (is (empty? (get-in @store [:orders :pending-cancel-oids]))))))))))
