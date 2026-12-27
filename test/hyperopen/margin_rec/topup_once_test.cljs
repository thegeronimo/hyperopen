(ns hyperopen.margin-rec.topup-once-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.history.actions :as history-actions]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.actions :as actions]
            [hyperopen.margin-rec.batch-plan :as batch-plan]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.margin-rec.test-support :as support :refer [btc tsm]]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.runtime.collaborators.margin-rec :as collaborators]
            [hyperopen.runtime.effect-adapters.common :as common]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.test-support.press :as press]
            [hyperopen.test-support.trader :as trader]
            [hyperopen.views.account-info.margin-recommendation-panel :as recommendation-panel]
            [hyperopen.views.trade-view :as trade-view]))

(def ^:private now 1700000000000)

(def ^:private open-panel actions/toggle-margin-rec-batch-panel)

(defn- open-panel!
  [store & unticked]
  (press/press! store {} open-panel)
  (doseq [position-key unticked]
    (press/press! store {} actions/toggle-margin-rec-batch-selection position-key)))

(defn- apply!
  [store handlers]
  (press/press! store handlers actions/apply-margin-rec-batch))

(defn- offered
  [state]
  (mapv :position-key (:batch-candidates (batch-plan/ui-slice state))))

(defn- topped-up
  "The account right after a top-up of TSM was sent and answered."
  []
  (let [store (atom (support/account-at-risk now))]
    (open-panel! store btc)
    (apply! store (support/recording (atom [])))
    @store))

(deftest a-second-apply-in-the-same-frame-adds-nothing-test
  (let [store (atom (support/account-at-risk now))
        sent (atom [])]
    (open-panel! store btc)
    (apply! store (support/recording sent))
    (apply! store (support/recording sent))
    (is (= [[tsm 50]] @sent) "BTC was not ticked.")))

(deftest a-panel-opened-again-leaves-out-what-was-just-topped-up-test
  (let [store (atom (support/account-at-risk now))
        sent (atom [])]
    (open-panel! store btc)
    (apply! store (support/recording sent))
    (is (= [btc] (offered @store)))
    (open-panel! store)
    (apply! store (support/recording sent (+ now 1000)))
    (is (= [[tsm 50] [btc 50]] @sent))
    (is (= [] (offered @store)))))

(deftest only-data-from-after-the-request-offer-the-position-again-test
  (let [new-price {:btc {:size 100 :margin 59} :tsm {:size 100 :margin 39}}
        data-at (fn [ms]
                  (-> (topped-up)
                      (support/with-account-data (+ now ms) new-price)
                      (support/with-recommendations 50)))]
    (testing "a new price is no answer"
      (is (= [btc] (offered (data-at 2000))))
      (is (= [btc] (offered (data-at 15000)))))
    (testing "neither is new data from another dex"
      (is (= [btc] (offered (assoc-in (data-at 2000)
                                      [:webdata2 :clearinghouseState :time]
                                      (+ now 60000))))))
    (testing "a position that still needs margin after that is offered again"
      (is (= [tsm btc] (offered (data-at 60000)))))))

(deftest data-without-a-time-offer-the-position-again-with-another-size-or-margin-test
  (let [untimed #(support/with-recommendations
                  (support/with-account-data (topped-up) nil (assoc support/positions :tsm %))
                  50)]
    (is (= [btc] (offered (untimed {:size 100 :margin 40}))))
    (is (= [tsm btc] (offered (untimed {:size 100 :margin 70}))))
    (is (= [tsm btc] (offered (untimed {:size 90 :margin 40}))))))

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(def ^:private send-to-the-exchange
  {:effects/api-submit-position-margin
   (partial order-effects/api-submit-position-margin
            {:dispatch! (fn [& _])
             :exchange-response-error common/exchange-response-error
             :runtime-error-message common/runtime-error-message
             :show-toast! order-adapters/show-order-feedback-toast!})})

(deftest a-lost-answer-counts-as-sent-until-the-request-has-expired-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [[account vault state]]
        (exchange/with-exchange
         {:script [:silent :ok] :state (dissoc state :wallet)}
         (fn [{:keys [store posts]}]
           (open-panel! store)
           (let [apply-batch (:apply-margin-rec-batch (collaborators/action-deps))
                 runs (press/press! store send-to-the-exchange apply-batch)]
             (.then (js/Promise.all (into-array (map exchange/outcome-of runs)))
                    (fn [_]
                      (testing account
                        (is (= #{support/btc-asset support/tsm-asset}
                               (set (map #(get-in % [:action :asset]) @posts))))
                        (is (every? #(= vault (:vaultAddress %)) @posts))
                        (doseq [{:keys [expiresAfter]} @posts]
                          (is (number? expiresAfter))
                          (is (= [] (offered (support/at-time @store expiresAfter)))))
                        (is (= [tsm btc]
                               (offered (support/at-time
                                         @store
                                         (+ 5001 (apply max (map :expiresAfter @posts))))))))))))))
      [["the master account" nil (support/account-at-risk now)]
       ["a subaccount" support/subaccount
        (support/select-subaccount (support/account-at-risk now))]]))))

(defn- offers-in-the-table
  [state position-key]
  (let [{:keys [recs risk-mode]} (batch-plan/ui-slice state)
        panel (recommendation-panel/margin-recommendation-panel
               {:position-key position-key
                :rec (get recs position-key)
                :row-vm {:row-data {} :coin-label position-key}
                :risk-mode risk-mode})]
    {:hint (:additional (margin-rec-state/modal-hint recs position-key risk-mode))
     :apply? (some? (hiccup/find-by-data-role panel "margin-rec-apply"))
     :custom? (some? (hiccup/find-by-data-role panel "margin-rec-custom"))
     :note (some-> (hiccup/find-by-data-role panel "margin-rec-topup-sent")
                   hiccup/node-text)}))

(def ^:private on-offer
  {:hint 50 :apply? true :custom? true :note nil})

(deftest a-topup-that-came-to-nothing-holds-nothing-back-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [[label script break-it!]]
        (exchange/with-exchange
         {:script script :state (dissoc (support/account-at-risk now) :wallet)}
         (fn [{:keys [store carried-out]}]
           (when break-it! (break-it!))
           (open-panel! store)
           (let [runs (apply! store send-to-the-exchange)]
             (is (= [] (offered @store)) "while it is under way")
             (.then (js/Promise.all (into-array runs))
                    (fn [_]
                      (testing label
                        (is (= [] @carried-out))
                        (is (= [tsm btc] (offered @store)))
                        (is (= on-offer (offers-in-the-table @store tsm))))))))))
      [["the exchange refused it" [:refused] nil]
       ["it never left" [:ok] exchange/signing-code-fails!]]))))

(defn- top-up-by-hand!
  [store amount]
  (press/press! store {} history-actions/open-position-margin-modal
                (:position-data (first (filter (comp #{tsm} :position-key)
                                               (margin-rec-state/isolated-positions @store)))))
  (press/press! store {} history-actions/set-position-margin-modal-field [:amount-input] amount)
  (first (press/press! store send-to-the-exchange history-actions/submit-position-margin-update)))

(deftest a-refused-topup-does-not-free-a-position-from-the-one-before-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok :refused :ok] :state (dissoc (support/account-at-risk now) :wallet)}
      (fn [{:keys [store carried-out] :as world}]
        (-> (top-up-by-hand! store "50")
            (.then (fn [_]
                     (is (= [btc] (offered @store)))
                     (trader/pass-time! world)))
            (.then (fn [_] (top-up-by-hand! store "7")))
            (.then (fn [_]
                     (is (= 1 (count @carried-out)))
                     (is (= "7" (get-in @store [:positions-ui :margin-modal :amount-input])))
                     (is (= [btc] (offered @store))
                         "The account data do not include the first one yet.")
                     (is (= [btc] (offered (support/at-time @store (+ now 20000)))))
                     (is (= [tsm btc] (offered (support/at-time @store (+ now 60000)))))))))))))

(deftest another-account-is-not-held-up-test
  (let [state (topped-up)]
    (is (= [btc] (offered state)))
    (is (= [tsm btc] (offered (support/select-subaccount state))))
    (is (= [btc] (offered (-> state support/select-subaccount support/select-master))))))

(deftest the-panel-of-another-account-is-closed-test
  (let [store (atom (support/account-at-risk now))
        sent (atom [])]
    (open-panel! store btc)
    (swap! store support/select-subaccount)
    (is (false? (get-in (batch-plan/ui-slice @store) [:batch :open?])))
    (apply! store (support/recording sent))
    (is (= [] @sent))
    (open-panel! store)
    (apply! store (support/recording sent))
    (is (= [[tsm 50] [btc 50]] @sent))))

(defn- manual-topup-under-way
  []
  (account-requests/begin (support/account-at-risk now) :margin support/tsm-asset
                          {:token :manual :since-ms now}))

(deftest a-position-with-a-margin-request-under-way-is-skipped-test
  (let [store (atom (manual-topup-under-way))
        sent (atom [])]
    (open-panel! store)
    (is (= {:fundable-count 1 :covered 50 :skipped-count 1 :unsubmittable-count 1}
           (dissoc (:batch-coverage (batch-plan/ui-slice @store)) :total)))
    (apply! store (support/recording sent))
    (is (= [[btc 50]] @sent))
    (swap! store account-requests/finish :manual)
    (is (= [tsm] (offered @store)) "The batch sent nothing for it.")))

(deftest the-trade-page-shows-what-the-button-sends-test
  (let [page-data @#'trade-view/account-info-view-state]
    (doseq [state [(manual-topup-under-way) (topped-up)]
            :let [store (atom state)]]
      (open-panel! store)
      (is (= (batch-plan/ui-slice @store)
             (batch-plan/ui-slice (page-data @store)))))))

(defn- unlocking
  [sent queue]
  (assoc (support/recording sent)
         :effects/unlock-agent-trading (fn [_ _ payload] (swap! queue conj payload) nil)))

(defn- locked-account
  []
  (assoc-in (support/account-at-risk now) [:wallet :agent :status] :locked))

(deftest unlocking-sends-what-is-ticked-once-test
  (let [store (atom (locked-account))
        sent (atom [])
        queue (atom [])]
    (open-panel! store btc)
    (apply! store (unlocking sent queue))
    (apply! store (unlocking sent queue))
    (is (= [{:after-success-actions [[:actions/apply-margin-rec-batch]]}] @queue))
    (is (= [] @sent))
    (swap! store assoc-in [:wallet :agent :status] :ready)
    (apply! store (unlocking sent queue))
    (apply! store (unlocking sent queue))
    (is (= [[tsm 50]] @sent))))

(deftest margin-that-could-not-leave-holds-nothing-back-test
  (let [store (atom (locked-account))
        request (-> (support/account-at-risk now) batch-plan/plan :submits first :request)
        send! (:effects/api-submit-position-margin send-to-the-exchange)]
    (is (= [btc] (offered (batch-plan/note-sent @store request now))))
    (send! nil store request)
    (is (= [tsm btc] (offered @store)))))

(deftest a-panel-closed-while-unlocking-sends-nothing-test
  (let [store (atom (locked-account))
        sent (atom [])]
    (open-panel! store btc)
    (apply! store (unlocking sent (atom [])))
    (press/press! store {} actions/close-margin-rec-batch-panel)
    (swap! store assoc-in [:wallet :agent :status] :ready)
    (apply! store (support/recording sent))
    (is (= [] @sent))))

(deftest nothing-is-sent-while-another-account-is-looked-at-test
  (let [store (atom (support/account-at-risk now))
        sent (atom [])]
    (open-panel! store)
    (swap! store support/spectate true)
    (apply! store (support/recording sent))
    (is (= [] @sent))))

(deftest the-table-does-not-recommend-a-topup-that-was-just-sent-test
  (let [state (topped-up)]
    (is (= {:hint nil :apply? false :custom? true
            :note "A top-up was just sent. This is checked again once your account data include it."}
           (offers-in-the-table state tsm)))
    (is (= on-offer (offers-in-the-table state btc)))
    (is (= on-offer (offers-in-the-table (support/at-time state (+ now 60000)) tsm)))))

(deftest the-end-of-a-wait-starts-another-look-test
  (let [state (topped-up)
        fingerprint margin-rec-state/watch-fingerprint]
    (is (= (fingerprint state) (fingerprint (support/at-time state (+ now 2000)))))
    (is (not= (fingerprint state) (fingerprint (support/at-time state (+ now 60000)))))
    (is (not= (fingerprint state)
              (fingerprint (account-requests/begin state :margin support/tsm-asset
                                                   {:token :manual :since-ms now}))))))
