(ns hyperopen.wallet.agent-safety
  "Open order safety: the exchange cancels the open orders of an account at a set time, and
  this page keeps moving that time ahead for as long as it runs."
  (:require [hyperopen.api.trading :as trading]
            [hyperopen.order.exchange-errors :as exchange-errors]
            [hyperopen.platform :as platform]
            [hyperopen.wallet.agent-safety-policy :as safety-policy]))

(def ^:private agent-safety-watch-key
  ::agent-safety)

(def ^:private timers-path
  "The next renewal of each account."
  [:timeouts :agent-schedule-cancel-refresh])

(def ^:private armed-path
  "The accounts for which this page has set a time and not taken it back."
  [:agent-safety :armed])

(def ^:private round-path
  [:agent-safety :round])

(defn- clear-refresh-timeouts!
  [runtime clear-timeout-fn]
  (let [timers (get-in @runtime timers-path)]
    (swap! runtime assoc-in timers-path nil)
    (run! clear-timeout-fn (vals timers))))

(defn stop-agent-safety!
  [{:keys [runtime]
    clear-timeout-fn :clear-timeout-fn
    :or {clear-timeout-fn platform/clear-timeout!
         runtime (atom {})}}]
  (clear-refresh-timeouts! runtime clear-timeout-fn)
  (swap! runtime dissoc :agent-safety)
  true)

(defn- response-text
  [resp]
  (or (:response resp)
      (:error resp)
      (:message resp)))

(defn- note-availability
  "The state after an answer about `account`. What is noted is about the account in use,
  so an answer about another one leaves it alone."
  [state account resp volume-gate]
  (cond
    (not= account (safety-policy/account-in-use state)) state
    volume-gate (assoc-in state [:wallet :agent :safety] volume-gate)
    (= "ok" (:status resp)) (update-in state [:wallet :agent] dissoc :safety)
    :else state))

(defn- handle-schedule-cancel-response!
  [store account resp]
  (let [volume-gate (exchange-errors/schedule-cancel-volume-gate (response-text resp))]
    (swap! store note-availability account resp volume-gate)
    (cond
      volume-gate :volume-gated
      (= "ok" (:status resp)) :ok
      :else :refused)))

(defn- submit-schedule-cancel!
  [store {:keys [owner-address vault-address] :as account} cancel-at-ms]
  (-> (apply trading/schedule-cancel!
             (cond-> [store owner-address cancel-at-ms]
               vault-address (conj {:vault-address vault-address})))
      (.then (partial handle-schedule-cancel-response! store account))
      (.catch (fn [_] :error))))

(defn- latest-round?
  [runtime round]
  (identical? round (get-in @runtime round-path)))

(defn- armed?
  [runtime account]
  (contains? (get-in @runtime armed-path) account))

(defn- tell-exchange!
  "Sets the time for `account` and moves it ahead again and again, or takes it back when
  the safety is off. That is repeated until the exchange agrees. Ends as soon as another
  round has begun. Each account has a timer of its own, so an answer that is slow to come
  holds up no other account."
  [{:keys [now-ms-fn policy-fn runtime set-timeout-fn store] :as deps} round account failures]
  (let [{:keys [ahead-ms enabled? refresh-ms]} (policy-fn)]
    (when enabled?
      (swap! runtime update-in armed-path (fnil conj #{}) account))
    (.then (submit-schedule-cancel! store account (when enabled? (+ (now-ms-fn) ahead-ms)))
           (fn [disposition]
             (when (latest-round? runtime round)
               (when (or (= :volume-gated disposition)
                         (and (= :ok disposition) (not enabled?)))
                 (swap! runtime update-in armed-path disj account))
               (when (armed? runtime account)
                 (let [failures* (if (= :ok disposition) 0 (inc failures))]
                   (swap! runtime assoc-in (conj timers-path account)
                          (set-timeout-fn (fn []
                                            (swap! runtime update-in timers-path dissoc account)
                                            (when (latest-round? runtime round)
                                              (tell-exchange! deps round account failures*)))
                                          (safety-policy/wait-ms refresh-ms failures*))))))))))

(defn- ensure-agent-safety!
  "Begins a new round with every account that has to be told. All of them are told at once:
  what is left of the time that was set last may be less than the wait for a renewal."
  [{:keys [clear-timeout-fn runtime store] :as deps}]
  (clear-refresh-timeouts! runtime clear-timeout-fn)
  (let [round (js-obj)]
    (swap! runtime assoc-in round-path round)
    (run! #(tell-exchange! deps round % 0)
          (safety-policy/accounts-to-tell @store (get-in @runtime armed-path)))))

(defn install-agent-safety-watch!
  [{:keys [ahead-ms
           clear-timeout-fn
           now-ms-fn
           refresh-ms
           runtime
           set-timeout-fn
           store]
    :or {ahead-ms 60000
         clear-timeout-fn platform/clear-timeout!
         now-ms-fn platform/now-ms
         refresh-ms 30000
         runtime (atom {})
         set-timeout-fn platform/set-timeout!}}]
  (let [policy-fn (fn []
                    (safety-policy/policy
                     @store
                     {:strict-ahead-ms ahead-ms
                      :strict-refresh-ms refresh-ms}))
        deps {:clear-timeout-fn clear-timeout-fn
              :now-ms-fn now-ms-fn
              :policy-fn policy-fn
              :runtime runtime
              :set-timeout-fn set-timeout-fn
              :store store}]
    (ensure-agent-safety! deps)
    (remove-watch store agent-safety-watch-key)
    (add-watch store agent-safety-watch-key
               (fn [_ _ old-state new-state]
                 (when-not (or (safety-policy/same-inputs? old-state new-state)
                               (= (safety-policy/fingerprint old-state)
                                  (safety-policy/fingerprint new-state)))
                   (ensure-agent-safety! deps))))))
