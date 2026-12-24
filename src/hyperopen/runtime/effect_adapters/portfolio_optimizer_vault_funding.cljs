(ns hyperopen.runtime.effect-adapters.portfolio-optimizer-vault-funding
  "Interpreter for a vault-funding run: sends the run's `vaultTransfer` rows
  one at a time (withdrawals first), agent-signed, recording each outcome in
  the run as it lands. Sequential on purpose: the signer's nonce cursor is
  only saved after each response, and deposits may spend withdrawn cash.

  The amounts were worked out from holdings that another tab or device may
  have changed since. So one tab at a time sends for an account, and it reads
  the holdings again before the first transfer."
  (:require [clojure.string :as str]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.default :as api]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.order.feedback-runtime :as feedback-runtime]
            [hyperopen.platform.locks :as locks]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.portfolio.optimizer.application.vault-funding.holdings :as vault-holdings]
            [hyperopen.portfolio.optimizer.application.vault-funding.model :as model]
            [hyperopen.portfolio.optimizer.application.vault-funding.run :as run]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.runtime.effect-adapters.common :as common]
            [hyperopen.runtime.effect-adapters.vaults :as vault-adapters]
            [hyperopen.telemetry :as telemetry]
            [nexus.registry :as nxr]))

(def ^:dynamic *submit-vault-transfer!* trading-api/submit-vault-transfer!)

(def ^:dynamic *dispatch!* nxr/dispatch)

(def ^:dynamic *now-ms* (fn [] (.now js/Date)))

(def ^:dynamic *refresh-vault-equities!*
  (fn [store address]
    (vault-adapters/api-fetch-user-vault-equities-effect
     nil store address {:priority :high :force-refresh? true :skip-route-gate? true})))

(def ^:dynamic *read-vault-equities!*
  "Reads the holdings of `address` anew, past every cache and every read under way, into the
  store. Promise of the rows."
  (fn [store address]
    (vault-adapters/api-fetch-user-vault-equities-effect
     nil store address {:priority :high
                        :force-refresh? true
                        :skip-route-gate? true
                        :cache-ttl-ms 0
                        :dedupe-key [:vault-funding-holdings (js/Symbol) address]})))

(def ^:dynamic *toast!* feedback-runtime/set-order-feedback-toast!)

(def ^:dynamic *request-vault-details!* api/request-vault-details!)

(def ^:private run-path contracts/ui-vault-funding-run-path)

(defn- env
  "Seams captured by value so test rebinding survives the promise chain."
  []
  {:submit! *submit-vault-transfer!*
   :dispatch! *dispatch!*
   :now-ms *now-ms*
   :refresh-vault-equities! *refresh-vault-equities!*
   :read-vault-equities! *read-vault-equities!*
   :toast! *toast!*})

(defn- swap-run!
  "Apply `f` to the run only while it is still attempt `attempt-id`. Returns the state
  before and after."
  [store attempt-id f & args]
  (swap-vals! store update-in run-path
              (fn [current]
                (if (= attempt-id (:attempt-id current))
                  (apply f current args)
                  current))))

(defn- precheck
  "Reason the batch cannot send, re-read inside the effect (and before every
  transfer) because state can change after the confirm click: the account
  must still be the wallet the run was planned for, writable, with trading on."
  [state run-owner]
  (or (model/account-block state)
      (when (not= run-owner (model/owner state))
        "The connected wallet changed since this run was planned.")
      (when-not (= :ready (get-in state [:wallet :agent :status]))
        "Trading is not enabled. Enable trading and retry.")))

(def ^:private precheck-failed ::precheck-failed)

(def ^:private reasonless-errors
  "Refusals Hyperliquid sends without saying why."
  #{"vault transfer error"})

(defn- refusal-message
  [resp]
  (let [text (common/exchange-response-error resp)]
    (cond
      (nil? text) "Transfer refused."
      (contains? reasonless-errors (str/lower-case (str/trim text)))
      (str "Hyperliquid refused it without giving a reason (\u201c" text "\u201d). Retry it, or leave it as cash.")
      :else text)))

(defn- record-response!
  "An exchange refusal ({:status \"err\" :response text}) means the transfer
  did not happen: :failed, safe to retry. Anything else that is not \"ok\"
  (no body, an HTTP error page) leaves its fate unknown: never resent."
  [store attempt-id row-id resp]
  (cond
    (= precheck-failed resp) nil
    (and (map? resp) (= "ok" (:status resp))) (swap-run! store attempt-id run/mark-done row-id)
    (and (map? resp) (= "err" (:status resp)) (some? (:response resp)))
    (swap-run! store attempt-id run/mark-failed row-id (refusal-message resp))
    :else (swap-run! store attempt-id run/mark-unknown row-id
                     (str "No clear answer from the exchange"
                          (when-let [text (and (map? resp) (common/exchange-response-error resp))]
                            (str " (" text ")"))
                          ". Check your vault balance before sending again."))))

(defn- record-error!
  "Only a request that was not sent is safe to retry."
  [store attempt-id row-id err]
  (let [text (common/runtime-error-message err)]
    (cond
      (= :not-sent (:delivery (ex-data err)))
      (swap-run! store attempt-id run/mark-failed row-id text)

      (account-requests/outcome-unknown? err)
      (swap-run! store attempt-id run/mark-unknown row-id text)

      :else
      (swap-run! store attempt-id run/mark-unknown row-id
                 (str (str/replace text #"[.]+$" "") ". Check your vault balance before sending again.")))))

(defn- claim!
  "Atomically move the row from :queued to :sending; true when this chain
  won it, so a row is never sent twice."
  [store attempt-id row-id]
  (let [[before after] (swap-run! store attempt-id run/claim row-id)
        status-of (fn [state] (:status (run/row-by-id (get-in state run-path) row-id)))]
    (and (= :queued (status-of before)) (= :sending (status-of after)))))

(defn- send-row!
  [{:keys [submit!]} store attempt-id run-owner {:keys [row-id]}]
  (let [current (get-in @store run-path)
        row (run/row-by-id current row-id)]
    (if-not (and row (= attempt-id (:attempt-id current)))
      (js/Promise.resolve nil)
      (case (run/next-action current row)
        :pass (js/Promise.resolve nil)
        :skip-aborted (do (swap-run! store attempt-id run/mark-skipped row-id :aborted)
                          (js/Promise.resolve nil))
        :skip-halted (do (swap-run! store attempt-id run/mark-skipped row-id :halted)
                         (js/Promise.resolve nil))
        :skip-unconfirmed (do (swap-run! store attempt-id run/mark-skipped row-id :unconfirmed)
                              (js/Promise.resolve nil))
        :send
        (if-not (claim! store attempt-id row-id)
          (js/Promise.resolve nil)
          (-> (js/Promise.resolve nil)
              (.then (fn [_]
                       (if-let [reason (precheck @store run-owner)]
                         (do (swap-run! store attempt-id run/mark-failed row-id reason)
                             precheck-failed)
                         (submit! store run-owner (run/transfer-action row)))))
              (.then (fn [resp] (record-response! store attempt-id row-id resp)))
              (.catch #(record-error! store attempt-id row-id %))))))))

(defn- outcome-toast
  [{:keys [status]} {:keys [done total unknown]}]
  (cond
    (= :done status)
    [:success (str "Vault funding complete: " done (if (= 1 done) " transfer" " transfers") " sent.")]

    (pos? unknown)
    [:error (account-requests/lasting-notice
             (str done " of " total " vault transfers confirmed")
             (str unknown " could not be confirmed and may have gone through. Open the sheet for details."))]

    :else
    [:error {:headline (str done " of " total " vault transfers sent")
             :detail "Open the sheet for details."}]))

(defn- finish!
  [{:keys [now-ms toast! dispatch! refresh-vault-equities!]} store attempt-id owner]
  (swap-run! store attempt-id run/finish (now-ms))
  (let [current (get-in @store run-path)]
    (when (= attempt-id (:attempt-id current))
      (when-let [[kind message] (outcome-toast current (run/summary current))]
        (toast! store kind message))
      (when owner
        (refresh-vault-equities! store owner)
        (dispatch! store nil [[:actions/load-user-data owner]])))))

(def ^:private holdings-limit-ms 20000)

(def ^:private holdings-unread-message
  "Your vault holdings could not be checked. Try again in a moment.")

(defn- moved-elsewhere-message
  [current]
  (str "Your vaults changed since this plan was made. "
       (if (run/sent-before? current) "Nothing more was sent." "Nothing was sent.")
       " Check the amounts and send again."))

(def ^:private another-tab-message
  "Another tab is sending vault transfers for this account. Try again when it is done.")

(defn- begin!
  "True for the first who takes up the attempt."
  [store attempt-id]
  (let [[before _] (swap-run! store attempt-id run/begin)]
    (not (get-in before (conj run-path :begun?)))))

(defn- stop!
  "Ends the attempt before its first transfer. When the vaults are not as planned
  (`:plan-again?`) the sheet goes back to the plan, which is worked out anew. A closed sheet
  cannot say why, so a notice does."
  [{:keys [now-ms toast!]} store {:keys [attempt-id] :as current} {:keys [message plan-again?]}]
  (if plan-again?
    (swap! store update-in contracts/ui-vault-funding-path
           (fn [funding]
             (if (= attempt-id (get-in funding [:run :attempt-id]))
               (assoc (run/plan-again funding) :error message)
               funding)))
    (swap-run! store attempt-id run/fail-run message (now-ms)))
  (when-not (:open? (model/options @store))
    (toast! store :error {:headline (if (run/sent-before? current)
                                      "No more vault transfers sent"
                                      "No vault transfers sent")
                          :detail message}))
  nil)

(defn- held-now!
  "Promise of what the account holds in the vaults of `rows`. Rejects when that is not known."
  [{:keys [read-vault-equities!]} store owner rows]
  (-> (js/Promise.resolve nil)
      (.then (fn [_]
               (time-limit/within holdings-limit-ms holdings-unread-message
                                  (js/Promise.resolve (read-vault-equities! store owner)))))
      (.then (fn [answer]
               (let [held (vault-holdings/by-address answer)]
                 (if (and held (vault-holdings/readable? held rows))
                   held
                   (throw (js/Error. "the holdings are not readable"))))))))

(defn- obstacle!
  "Promise of why the transfers of `current` must not go out, for `stop!`, or nil. A run that
  does not know what it was planned from cannot be checked."
  [deps store {:keys [owner rows held-before] :as current}]
  (if (nil? held-before)
    (js/Promise.resolve nil)
    (-> (held-now! deps store owner rows)
        (.then (fn [held]
                 (when (vault-holdings/moved-elsewhere? current held)
                   {:message (moved-elsewhere-message current) :plan-again? true})))
        (.catch (fn [err]
                  (telemetry/log! "Error reading the holdings before funding vaults:" err)
                  {:message holdings-unread-message})))))

(defn- send-rows!
  [deps store {:keys [attempt-id owner rows]}]
  (reduce (fn [chain row]
            (.then chain (fn [_] (send-row! deps store attempt-id owner row))))
          (js/Promise.resolve nil)
          rows))

(defn- send-alone!
  "Promise of :sent once every transfer has its outcome, else nil, and the sheet says why."
  [deps store {:keys [owner] :as current}]
  (.then (locks/alone-as-far-as-known!
          (str "hyperopen:vault-funding:" owner)
          (fn []
            (.then (obstacle! deps store current)
                   (fn [obstacle]
                     (if obstacle
                       (stop! deps store current obstacle)
                       (.then (send-rows! deps store current) (constantly :sent)))))))
         (fn [{:keys [acquired? value]}]
           (if acquired?
             value
             (stop! deps store current {:message another-tab-message})))))

(defn run-vault-funding-effect
  "Walk the current run's rows. Returns a promise that always settles."
  [_ctx store]
  (let [{:keys [now-ms] :as deps} (update (env) :submit! time-limit/in-one-go *now-ms*)
        {:keys [attempt-id owner status] :as current} (get-in @store run-path)]
    (if-not (and (= :running status) (begin! store attempt-id))
      (js/Promise.resolve nil)
      (if-let [reason (precheck @store owner)]
        (js/Promise.resolve (stop! deps store current {:message reason}))
        (-> (send-alone! deps store current)
            (.then (fn [outcome]
                     (when (= :sent outcome)
                       (finish! deps store attempt-id owner)))
                   (fn [err]
                     (swap-run! store attempt-id run/fail-run
                                (common/runtime-error-message err) (now-ms))))
            (.catch (fn [err]
                      (telemetry/log! "Error reloading the account after funding vaults:" err))))))))

(def ^:private limits-path
  (conj contracts/ui-vault-funding-path :limits))

(defn fetch-vault-funding-limits-effect
  "Read each vault leg's live vaultDetails, one at a time, into the sheet's
  deposit limits (deposits on/off, leader, and the most it will take before
  the leader's share falls under 5%). A failed read leaves that vault
  unlimited: the exchange's answer then shows per step. Always settles."
  [_ctx store]
  (let [request! *request-vault-details!*
        now-ms *now-ms*
        state @store
        result (get-in state contracts/last-successful-run-result-path)
        addresses (distinct (map :address (model/targets state result)))
        wallet (some-> (get-in state [:wallet :address]) str/lower-case)
        token (str "limits_" (now-ms))
        current? #(= token (:token %))]
    (swap! store assoc-in limits-path {:status :loading :token token :by-address {}})
    (-> (reduce (fn [chain address]
                  (.then chain
                         (fn [_]
                           (-> (request! address (cond-> {:priority :high :dedupe-key [:vault-funding-limits address wallet]}
                                                  wallet (assoc :user wallet)))
                               (.then (fn [details]
                                        (swap! store update-in limits-path
                                               (fn [limits]
                                                 (if (and (current? limits) (map? details))
                                                   (assoc-in limits [:by-address address] (model/deposit-limit details wallet))
                                                   limits)))))
                               (.catch (fn [_] nil))))))
                (js/Promise.resolve nil)
                addresses)
        (.then (fn [_]
                 (swap! store update-in limits-path #(if (current? %) (assoc % :status :ready) %)))))))
