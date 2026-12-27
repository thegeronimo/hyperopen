(ns hyperopen.funding.application.hyperevm-lost-answers-test
  "Moves to HyperEVM and the gas top-up when the exchange does not answer clearly, or not
  before the dialog is opened again. Actions, effects and sender are the real ones."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.funding.test-support.hyperevm-transfer :as support]
            [hyperopen.platform :as platform]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private no-answer
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private already-received
  "The exchange already has this request. It may have gone through. Check your account before sending it again.")

(def ^:private hype-to-evm
  {:transfer-from :spot :transfer-to :hyperevm :transfer-asset support/hype-index :amount-input "1"})

(def ^:private purr-to-spot
  {:transfer-from :hyperevm :transfer-to :spot :transfer-asset support/purr-index :amount-input "20"})

(defn- with-draft
  ([draft script f]
   (with-draft draft script {} f))
  ([draft script options f]
   (exchange/with-exchange
     (merge {:script script :state (support/state draft)} options)
     (fn [{:keys [store] :as world}]
       (f (merge world (clicks/user store {:refresh-spot-clearinghouse! (fn [& _] nil)
                                           :now-ms-fn #(platform/now-ms)})))))))

(defn- finish
  [promise done]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- run
  [user]
  (:transfer-evm (clicks/modal user)))

(defn- topup
  [user]
  (:transfer-gas-topup (clicks/modal user)))

(defn- press-transfer!
  [user]
  (clicks/click! user funding-actions/submit-funding-transfer))

(defn- press-topup!
  [user]
  (clicks/click! user funding-actions/submit-funding-transfer-gas-topup))

(defn- back-to-edit!
  [user]
  (clicks/click! user funding-actions/reset-funding-transfer-evm))

(deftest a-move-without-a-clear-answer-acts-once-test
  (async done
    (finish
     (exchange/in-order
      (fn [step]
        (with-draft hype-to-evm [step]
          (fn [{:keys [signatures carried-out dispatched] :as user}]
            (-> (press-transfer! user)
                (.then (fn [_]
                         (testing (name step)
                           (is (= {:phase :failed :maybe-sent? true :error no-answer}
                                  (select-keys (run user) [:phase :maybe-sent? :error])))
                           (is (= [] (funding-actions/submit-funding-transfer @(:store user)))
                               "no \"Try again\" in one click")
                           (is (some #{[:actions/load-user-data support/owner]} @dispatched)))
                         (back-to-edit! user)
                         (press-transfer! user)))
                (.then (fn [_]
                         (testing (name step)
                           (is (= 1 (count @signatures)))
                           (is (>= 1 (count @carried-out))))))))))
      [:lost :gateway-lost :bad-gateway])
     done)))

(deftest a-move-the-exchange-already-has-is-not-ready-to-be-sent-anew-test
  (async done
    (finish
     (with-draft hype-to-evm [:gateway-lost :ok]
       (fn [{:keys [carried-out] :as user}]
         (-> (press-transfer! user)
             (.then (fn [_]
                      (is (= {:phase :failed :maybe-sent? true :error already-received}
                             (select-keys (run user) [:phase :maybe-sent? :error])))
                      (back-to-edit! user)
                      (is (= "" (:amount-input (clicks/modal user))))
                      (press-transfer! user)))
             (.then (fn [_]
                      (is (= 1 (count @carried-out))))))))
     done)))

(deftest a-refused-move-can-be-tried-again-test
  (async done
    (finish
     (with-draft hype-to-evm [:refused :ok]
       (fn [{:keys [carried-out] :as user}]
         (-> (press-transfer! user)
             (.then (fn [_]
                      (is (= {:phase :failed :maybe-sent? false
                              :error "Transfer failed: Insufficient margin."}
                             (select-keys (run user) [:phase :maybe-sent? :error])))
                      (press-transfer! user)))
             (.then (fn [_]
                      (is (= :succeeded (:phase (run user))))
                      (is (= 1 (count @carried-out))))))))
     done)))

(deftest a-move-that-never-left-can-be-tried-again-test
  (async done
    (finish
     (with-draft hype-to-evm [:unsent :ok]
       (fn [{:keys [carried-out] :as user}]
         (-> (clicks/while-offline #(press-transfer! user))
             (.then (fn [_]
                      (is (= {:phase :failed :maybe-sent? false
                              :error "You are offline. Nothing was sent."}
                             (select-keys (run user) [:phase :maybe-sent? :error])))
                      (press-transfer! user)))
             (.then (fn [_]
                      (is (= :succeeded (:phase (run user))))
                      (is (= 1 (count @carried-out))))))))
     done)))

(deftest a-move-rejected-in-the-wallet-was-not-sent-test
  (async done
    (finish
     (with-draft hype-to-evm [:ok] {:wallet-says-no? true}
       (fn [{:keys [posts store] :as user}]
         (.then (press-transfer! user)
                (fn [_]
                  (is (= [] @posts))
                  (is (= {:phase :failed :maybe-sent? false
                          :error "Transfer failed: User rejected the request."}
                         (select-keys (run user) [:phase :maybe-sent? :error])))
                  (is (= "1" (:amount-input (clicks/modal user))))
                  (is (= 1 (count (clicks/sending (funding-actions/submit-funding-transfer @store))))
                      "it can be tried again at once")))))
     done)))

(def ^:private still-being-sent
  "This is still being sent. Wait for the answer.")

(def ^:private sent-already
  "The same request was sent already. This one was not sent.")

(defn- open-move!
  "Opens the Transfer dialog and fills in a move of `amount` to HyperEVM."
  [user asset-index amount]
  (doseq [step [funding-actions/open-funding-transfer-modal
                #(funding-actions/set-funding-transfer-location % :from :spot)
                #(funding-actions/set-funding-transfer-location % :to :hyperevm)
                #(funding-actions/select-funding-transfer-asset % asset-index)
                #(funding-actions/enter-funding-transfer-amount % amount)]]
    (clicks/click! user step)))

(def ^:private moves
  {"HYPE" [support/hype-index "1"]
   "USDC" [support/usdc-index "50"]})

(defn- with-open-move
  [[asset-index amount] script f]
  (with-draft {} script
    (fn [user]
      (open-move! user asset-index amount)
      (f user))))

(deftest a-reopened-dialog-does-not-send-a-move-that-is-on-its-way-test
  (async done
    (finish
     (exchange/in-order
      (fn [[symbol [asset-index amount :as move]]]
        (with-open-move move [:silent]
          (fn [{:keys [posts signatures carried-out toasts] :as user}]
            (let [sending (press-transfer! user)
                  refused (atom nil)]
              (-> (js/Promise. (fn [resolve _]
                                 (letfn [(look []
                                           (if (seq @posts) (resolve nil) (js/setImmediate look)))]
                                   (look))))
                  (.then (fn [_]
                           (clicks/close! user)
                           (open-move! user asset-index amount)
                           (press-transfer! user)))
                  (.then (fn [_]
                           (reset! refused (clicks/modal user))
                           (testing symbol
                             (is (= {:phase :failed :error still-being-sent}
                                    (select-keys (run user) [:phase :error])))
                             (is (= [] (funding-actions/submit-funding-transfer @(:store user)))
                                 "no \"Try again\" in one click")
                             (is (= "" (:amount-input (clicks/modal user)))))
                           sending))
                  (.then (fn [_]
                           (testing symbol
                             (is (= @refused (clicks/modal user))
                                 "the first answer does not touch the new dialog")
                             (is (= [(clicks/lasting-toast no-answer)] @toasts))
                             (is (= 1 (count @signatures)))
                             (is (= 1 (count @carried-out)))))))))))
      moves)
     done)))

(deftest a-reopened-dialog-sends-a-move-once-while-the-wallet-is-asked-test
  (async done
    (finish
     (exchange/in-order
      (fn [[symbol [asset-index amount :as move]]]
        (with-open-move move [:ok]
          (fn [{:keys [carried-out] :as user}]
            (let [sending (press-transfer! user)]
              (clicks/close! user)
              (open-move! user asset-index amount)
              (-> (js/Promise.all #js [sending (press-transfer! user)])
                  (.then (fn [_]
                           (testing symbol
                             (is (= 1 (count @carried-out)))
                             (is (= {:phase :failed :error sent-already}
                                    (select-keys (run user) [:phase :error])))
                             (is (= "" (:amount-input (clicks/modal user))))))))))))
      moves)
     done)))

(deftest a-top-up-without-a-clear-answer-acts-once-test
  (async done
    (finish
     (with-draft purr-to-spot [:lost]
       (fn [{:keys [signatures carried-out dispatched toasts] :as user}]
         (-> (press-topup! user)
             (.then (fn [_]
                      (is (= {:status :failed :error no-answer :maybe-sent? true}
                             (select-keys (topup user) [:status :error :maybe-sent?])))
                      (is (= [[:error no-answer]] @toasts))
                      (is (some #{[:actions/load-user-data support/owner]} @dispatched))
                      (is (some #{:actions/refresh-hyperevm-balances} (map first @dispatched)))
                      (press-topup! user)))
             (.then (fn [_]
                      (is (= 1 (count @signatures)))
                      (is (= 1 (count @carried-out))))))))
     done)))

(deftest a-top-up-without-a-clear-answer-is-told-of-when-its-dialog-is-gone-test
  (async done
    (finish
     (with-draft purr-to-spot [:lost]
       (fn [{:keys [toasts] :as user}]
         (let [sending (press-topup! user)]
           (clicks/close! user)
           (.then sending
                  (fn [_]
                    (is (= [(clicks/lasting-toast no-answer)] @toasts)))))))
     done)))

(defn- fix
  "The gas fix as the dialog shows it to someone without HYPE on HyperEVM."
  [store]
  (let [now-ms (platform/now-ms)
        state (support/with-evm-entry
               @store
               (assoc support/evm-entry
                      :native-wei "0"
                      :requested-at-ms now-ms
                      :loaded-at-ms now-ms))]
    (get-in (funding-actions/funding-modal-view-model state) [:transfer :blocked :fix])))

(deftest a-top-up-the-exchange-already-has-is-not-offered-again-test
  (async done
    (finish
     (with-draft purr-to-spot [:gateway-lost :ok]
       (fn [{:keys [store carried-out] :as user}]
         (-> (press-topup! user)
             (.then (fn [_]
                      (is (= {:status :failed :disabled? true :status-message already-received}
                             (select-keys (fix store) [:status :disabled? :status-message])))
                      (press-topup! user)))
             (.then (fn [_]
                      (is (= 1 (count @carried-out))))))))
     done)))

(defn- reopen!
  [user]
  (clicks/close! user)
  (clicks/click! user #(funding-actions/open-funding-transfer-modal
                        % nil nil {:from :hyperevm :to :spot :asset support/purr-index})))

(defn- read-hype!
  "The page reads `wei` as the HYPE that the wallet holds on HyperEVM, `later-ms` from now."
  [store wei later-ms]
  (swap! store support/with-evm-entry
         (assoc support/evm-entry
                :native-wei wei
                :loaded-at-ms (+ (platform/now-ms) later-ms))))

(deftest a-top-up-is-not-offered-again-while-it-does-not-show-test
  (async done
    (finish
     (exchange/in-order
      (fn [[step status [wei later-ms]]]
        (with-draft purr-to-spot [step :ok]
          (fn [{:keys [store carried-out] :as user}]
            (read-hype! store "1000" 0)
            (-> (press-topup! user)
                (.then (fn [_]
                         (reopen! user)
                         (read-hype! store "1000" 0)
                         (clicks/click! user #(funding-actions/enter-funding-transfer-amount % "1"))
                         (testing step
                           (is (= status (:status (fix store)))))
                         (press-topup! user)))
                (.then (fn [_]
                         (testing step
                           (is (= 1 (count @carried-out))))
                         (read-hype! store wei later-ms)
                         (press-topup! user)))
                (.then (fn [_]
                         (testing [step wei later-ms]
                           (is (= 2 (count @carried-out))))))))))
      (for [ended [[:ok :sent] [:gateway-lost :failed]]
            read [["50000000000001000" 0] ["1000" 61000]]]
        (conj ended read)))
     done)))

(deftest a-top-up-under-way-survives-a-change-of-route-test
  (doseq [status [{:status :submitting :id "topup-1"}
                  {:status :sent :id "topup-1"}
                  {:status :failed :error no-answer :maybe-sent? true :same-again? false :id "topup-1"}]
          [label change] {"another place" #(funding-actions/set-funding-transfer-location % :to :perps)
                          "the other way round" funding-actions/swap-funding-transfer-locations
                          "the direction toggle" #(funding-actions/set-funding-transfer-direction % true)}]
    (testing (str (:status status) " " label)
      (let [state (support/state (assoc purr-to-spot :transfer-gas-topup status))
            changed (clicks/after state (change state))]
        (is (not= (:funding-ui state) (:funding-ui changed)) "the route did change")
        (is (= status (get-in changed [:funding-ui :modal :transfer-gas-topup])))
        (is (= [] (funding-actions/submit-funding-transfer-gas-topup changed))))))
  (testing "one that was refused is forgotten"
    (let [state (support/state (assoc purr-to-spot :transfer-gas-topup {:status :failed :error "no"}))
          changed (clicks/after state (funding-actions/swap-funding-transfer-locations state))]
      (is (nil? (get-in changed [:funding-ui :modal :transfer-gas-topup]))))))
