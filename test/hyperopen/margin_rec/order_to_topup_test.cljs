(ns hyperopen.margin-rec.order-to-topup-test
  "From an order, or a top-up by hand, to the next top-up."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.history.actions :as history-actions]
            [hyperopen.margin-rec.actions :as actions]
            [hyperopen.margin-rec.batch-plan :as batch-plan]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.margin-rec.test-support :as support :refer [btc tsm]]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.order.margin-rec-intent :as margin-rec-intent]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.runtime.effect-adapters.common :as common]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]))

(def ^:private now exchange/start-ms)

(def ^:private save-intent
  "What the places that send orders note for more TSM."
  {"the order ticket"
   (fn [state size]
     (margin-rec-intent/intent-save
      (assoc state :active-market {:coin "xyz:TSM"})
      {:margin-mode :isolated}
      {:action {:type "order"
                :orders [{:a support/tsm-asset :b true :p "20" :s (str size) :r false}]}}))
   "the optimizer"
   (fn [state size]
     (execution-actions/margin-rec-execution-intent-save
      state
      {:rows [{:status :ready :instrument-type :perp :coin "xyz:TSM"
               :side :buy :quantity size :delta-notional-usd (* 20 size)}]}))})

(defn- after-order
  "The store after `place` has sent its order for `size` more TSM, and what the passes over
  it send."
  [place size]
  (let [store (atom (assoc (support/account-at-risk now)
                           :trading-settings {:margin-rec-auto-topup? true}))
        sent (atom [])]
    (press/perform! store {} [((get save-intent place) @store size)])
    {:store store
     :sent sent
     :pass! #(press/press! store (support/recording sent %) actions/margin-rec-process-intents %)}))

(defn- filled
  [state]
  (-> state
      (support/with-account-data (+ now 1000)
        (assoc support/positions :tsm {:size 105 :margin 40}))
      (support/with-recommendations 50)))

(deftest an-order-that-has-filled-gets-one-topup-test
  (doseq [place (keys save-intent)]
    (testing place
      (let [{:keys [store sent pass!]} (after-order place 5)]
        (pass! (+ now 1000))
        (is (= [] @sent) "It has not filled yet.")
        (swap! store filled)
        (pass! (+ now 2000))
        (pass! (+ now 3000))
        (is (= [[tsm 50]] @sent))))))

(deftest a-small-order-that-did-not-fill-gets-no-topup-test
  (doseq [place (keys save-intent)]
    (testing place
      (let [{:keys [store sent pass!]} (after-order place 1)]
        (pass! (+ now 1000))
        (is (= [] @sent) "101 is expected, but the position is still the one from before the order.")
        (swap! store #(-> %
                          (support/with-account-data (+ now 2000)
                            (assoc support/positions :tsm {:size 101 :margin 40}))
                          (support/with-recommendations 50)))
        (pass! (+ now 3000))
        (is (= [[tsm 20]] @sent) "at most what the order was worth")))))

(deftest switching-the-automatic-topup-off-ends-the-pending-ones-test
  (doseq [place (keys save-intent)]
    (testing place
      (let [{:keys [store sent pass!]} (after-order place 5)
            settled {:status :submitted :position-key btc}
            switch! #(press/press! store {} actions/set-margin-rec-auto-topup %)
            intents #(get-in @store margin-rec-state/intents-path)]
        (swap! store assoc-in (conj margin-rec-state/intents-path btc) settled)
        (pass! (+ now 500))
        (switch! true)
        (is (= #{btc tsm} (set (keys (intents)))))
        (switch! false)
        (is (= {btc settled} (intents)))
        (swap! store filled)
        (pass! (+ now 2000))
        (switch! true)
        (pass! (+ now 3000))
        (is (= [] @sent) "It is not made up for either.")))))

(deftest an-order-gets-no-topup-on-another-account-test
  (doseq [place (keys save-intent)]
    (testing place
      (let [{:keys [store sent pass!]} (after-order place 5)]
        (swap! store (comp filled support/select-subaccount))
        (pass! (+ now 2000))
        (swap! store support/select-master)
        (pass! (+ now 3000))
        (is (= [] @sent))))))

(def ^:private handlers
  {:effects/api-submit-position-margin
   (partial order-effects/api-submit-position-margin
            {:dispatch! (fn [& _])
             :exchange-response-error common/exchange-response-error
             :runtime-error-message common/runtime-error-message
             :show-toast! order-adapters/show-order-feedback-toast!})})

(defn- press!
  [store action & args]
  (js/Promise.all (into-array (apply press/press! store handlers action args))))

(defn- top-up-by-hand!
  [store]
  (press! store history-actions/open-position-margin-modal
          (:position-data (first (filter (comp #{tsm} :position-key)
                                         (margin-rec-state/isolated-positions @store)))))
  (swap! store assoc-in [:positions-ui :margin-modal :amount-input] "50")
  (press! store history-actions/submit-position-margin-update))

(defn- offered
  [state]
  (mapv :position-key (:batch-candidates (batch-plan/ui-slice state))))

(deftest an-automatic-topup-that-could-not-leave-holds-nothing-back-test
  (let [{:keys [store]} (after-order "the order ticket" 5)]
    (swap! store (comp filled #(assoc-in % [:wallet :agent :status] :locked)))
    (press/press! store handlers actions/margin-rec-process-intents (+ now 2000))
    (is (= :submitted (get-in @store (conj margin-rec-state/intents-path tsm :status))))
    (is (= [tsm btc] (offered @store)))))

(defn- topped-up
  "Which positions the exchange has topped up, in order."
  [carried-out]
  (mapv #(get {support/btc-asset btc support/tsm-asset tsm} (get-in % [:action :asset]))
        @carried-out))

(defn- still-short
  "The account later on, with TSM still in need of margin."
  [state]
  (-> state
      (support/with-account-data (+ now 60000)
        (assoc support/positions :tsm {:size 100 :margin 90}))
      (support/with-recommendations 20)))

(deftest a-topup-by-hand-is-known-to-the-panel-test
  (async done
    (-> (exchange/in-order
         (fn [step]
           (exchange/with-exchange
            {:script [step :ok] :state (dissoc (support/account-at-risk now) :wallet)}
            (fn [{:keys [store carried-out]}]
              (.then (top-up-by-hand! store)
                     (fn [_]
                       (testing step
                         (is (= [tsm] (topped-up carried-out)))
                         (is (= [btc] (offered @store)))
                         (swap! store still-short)
                         (is (= [tsm btc] (offered @store)))
                         (press! store actions/toggle-margin-rec-batch-panel)
                         (.then (press! store actions/apply-margin-rec-batch)
                                (fn [_]
                                  (is (= [tsm tsm btc] (topped-up carried-out)))))))))))
         [:ok :silent])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
