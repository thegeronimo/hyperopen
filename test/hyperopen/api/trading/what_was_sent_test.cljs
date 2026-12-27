(ns hyperopen.api.trading.what-was-sent-test
  "What the sender says about a request that ended with an error, and what its answer is
  worth when something else goes wrong."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading :as trading]
            [hyperopen.api.trading.http :as http]
            [hyperopen.api.trading.nonce-coordinator :as nonce-coordinator]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.wallet.agent-session :as agent-session]))

(def ^:private order {:type "order" :orders [] :grouping "na"})

(defn- finally!
  [promise done]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- sends!
  ([world]
   (sends! world {}))
  ([{:keys [store]} options]
   (exchange/outcome-of
    (trading/submit-order! store exchange/owner-address order options))))

(defn- signs-with!
  "Signing answers with the results of `answers`, one after the other. The last one goes
  on for ever."
  [& answers]
  (let [load! trading-crypto-modules/load-trading-crypto-module!
        left (atom answers)]
    (set! trading-crypto-modules/load-trading-crypto-module!
          (fn []
            (.then (load!)
                   #(assoc % :sign-l1-action-with-private-key!
                           (fn [& _]
                             (let [answer! (first @left)]
                               (swap! left (fn [xs] (or (next xs) xs)))
                               (answer!)))))))))

(defn- signature
  []
  (js/Promise.resolve #js {:r "0x01" :s "0x02" :v 27}))

(defn- no-signature
  []
  (throw (js/Error. "Signing failed.")))

(deftest a-request-that-could-not-be-made-ready-was-not-sent-test
  (async done
    (let [reserve! nonce-coordinator/reserve-nonce!]
      (-> (exchange/in-order
           (fn [[label text options break!]]
             (exchange/with-exchange
              {:script [:ok]}
              (fn [{:keys [posts store] :as world}]
                (break! store)
                (-> (sends! world options)
                    (.then (fn [{:keys [error]}]
                             (testing label
                               (is (= text (some-> error .-message)))
                               (is (= {:delivery :not-sent :reason :not-prepared}
                                      (ex-data error)))
                               (is (= [] @posts)))))
                    (.finally #(set! nonce-coordinator/reserve-nonce! reserve!))))))
           [["locked" "Trading is locked. Unlock Trading first." {}
             (fn [store]
               (set! agent-session/load-agent-session-by-mode (fn [_ _] nil))
               (swap! store update-in [:wallet :agent] assoc
                      :storage-mode :local :local-protection-mode :passkey))]
            ["no trading key" "Agent session unavailable. Enable trading first." {}
             (fn [_] (set! agent-session/load-agent-session-by-mode (fn [_ _] nil)))]
            ["signing code cannot be loaded" "Loading failed." {}
             (fn [_] (set! trading-crypto-modules/load-trading-crypto-module!
                           (fn [] (js/Promise.reject (js/Error. "Loading failed.")))))]
            ["no nonce" "No nonce." {}
             (fn [_] (set! nonce-coordinator/reserve-nonce!
                           (fn [_] (js/Promise.reject (js/Error. "No nonce.")))))]
            ["signing fails" "Signing failed." {}
             (fn [_] (signs-with! no-signature))]
            ["testnet" "Refusing to send a testnet-signed action to the mainnet exchange."
             {:is-mainnet false}
             (fn [_] nil)]])
          (finally! done)))))

(deftest an-order-that-was-answered-stays-answered-test
  (async done
    (-> (exchange/in-order
         (fn [[label break!]]
           (exchange/with-exchange
            {:script [:ok]}
            (fn [{:keys [carried-out store] :as world}]
              (break! store)
              (-> (sends! world)
                  (.then (fn [{:keys [answer error]}]
                           (testing label
                             (is (nil? error) "nobody may take the order for one that was not sent")
                             (is (= "ok" (:status answer)))
                             (is (= 1 (count @carried-out))))))))))
         [["the key cannot be stored"
           (fn [_] (set! agent-session/persist-agent-session-by-mode!
                         (fn [& _] (throw (js/Error. "Storage is full.")))))]
          ["the page breaks when it is redrawn"
           (fn [store] (add-watch store ::breaks
                                  (fn [_ _ _ _] (throw (js/Error. "The page broke.")))))]])
        (finally! done))))

(deftest a-failure-after-the-first-post-is-not-called-unsent-test
  (async done
    (-> (exchange/in-order
         (fn [[step options]]
           (exchange/with-exchange
            {:script [step]}
            (fn [{:keys [posts] :as world}]
              (signs-with! signature no-signature)
              (-> (sends! world options)
                  (.then (fn [{:keys [error]}]
                           (testing step
                             (is (= "Signing failed." (some-> error .-message)))
                             (is (= 1 (count @posts)))
                             (is (nil? (:delivery (ex-data error)))))))))))
         [[:nonce-too-low {}]
          [:delivered-twice {:harmless-to-repeat? true}]])
        (finally! done))))

(def ^:private new-key
  {:agent-address "0x2222222222222222222222222222222222222222"
   :private-key (str "0x" (apply str (repeat 64 "b")))
   :nonce-cursor 1})

(defn- asked-about-the-key!
  "Sends an order whose answer is that the exchange does not know the trading key, and
  applies `change!` while that answer is on its way. Resolves to what was deleted."
  [change!]
  (let [fetch-user-role! http/fetch-user-role!
        clear-session! agent-session/clear-persisted-agent-session!
        deleted (atom [])]
    (-> (exchange/with-exchange
         {:script [:unknown-api-wallet]}
         (fn [{:keys [store] :as world}]
           (set! http/fetch-user-role! (fn [_]
                                         (change! store)
                                         (js/Promise.resolve {:role "missing"})))
           (set! agent-session/clear-persisted-agent-session!
                 (fn [& args] (swap! deleted conj args) true))
           (.then (sends! world)
                  (fn [{:keys [answer]}]
                    {:deleted (count @deleted)
                     :error (:error answer)
                     :agent (get-in @store [:wallet :agent])}))))
        (.finally (fn []
                    (set! http/fetch-user-role! fetch-user-role!)
                    (set! agent-session/clear-persisted-agent-session! clear-session!))))))

(deftest a-late-refusal-of-a-replaced-key-leaves-the-new-one-alone-test
  (async done
    (-> (asked-about-the-key! (fn [_] nil))
        (.then (fn [{:keys [deleted error agent]}]
                 (testing "the key is still the refused one"
                   (is (= 1 deleted))
                   (is (= http/missing-api-wallet-error-message error))
                   (is (= :error (:status agent))))
                 (asked-about-the-key!
                  (fn [store]
                    (set! agent-session/load-agent-session-by-mode (fn [_ _] new-key))
                    (swap! store update-in [:wallet :agent] merge
                           {:status :ready :agent-address (:agent-address new-key)})))))
        (.then (fn [{:keys [deleted error agent]}]
                 (testing "trading was enabled again in the meantime"
                   (is (= 0 deleted))
                   (is (= "User or API Wallet 0x1 does not exist." error))
                   (is (= [:ready (:agent-address new-key)]
                          ((juxt :status :agent-address) agent))))))
        (finally! done))))
