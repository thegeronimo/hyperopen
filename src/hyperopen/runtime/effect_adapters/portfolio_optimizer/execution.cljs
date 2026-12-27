(ns hyperopen.runtime.effect-adapters.portfolio-optimizer.execution
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.order.feedback-runtime :as feedback-runtime]
            [hyperopen.platform.locks :as locks]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-cloid :as cloid]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as recovery]
            [hyperopen.portfolio.optimizer.application.execution-workflow :as execution-workflow]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-preflight :as preflight]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-records :as execution-records]))

(defn- execution-outcome-toast
  "Plain-language summary toast for a finished run, so success/failure is announced (the toast
  region is aria-live) and stays visible for a user who tab-switched mid-run — most importantly
  for resting/limit orders, where no fill event ever fires. What went wrong is a :detail, which
  is shown whole; a :subline is cut after one line. Returns [kind message] or nil."
  [ledger]
  (let [{:keys [filled resting failed unconfirmed blocked paused]} (recovery/fill-counts (:rows ledger))
        not-placed (str/join " · "
                             (cond-> []
                               (> failed unconfirmed) (conj (str (- failed unconfirmed) " failed"))
                               (pos? unconfirmed) (conj (str unconfirmed " not confirmed"))))
        blocked-note (when (pos? blocked) (str " · " blocked " below minimum"))]
    (cond
      (some? (:message ledger))
      [:error {:headline (if (= :amend (:kind ledger)) "Order not updated" "Orders not sent")
               :detail (:message ledger)}]
      (and (pos? failed) (pos? resting))
      [:error {:headline "Execution partial"
               :detail (str filled " filled · " resting " resting · " not-placed
                            " — resting orders keep working; review from the Execution tab.")}]
      (pos? failed)
      [:error {:headline "Execution halted"
               :detail (str filled " filled · " not-placed
                            (if (pos? unconfirmed)
                              " — check your positions and open orders, then review from the Execution tab."
                              " — review and resume from the Execution tab."))}]
      (pos? paused)
      [:info {:headline "Execution paused"
              :subline (str filled " filled"
                            (when (pos? resting) (str " · " resting " resting"))
                            " · " paused " not sent — resume from the Execution tab.")}]
      (pos? resting)
      [:info {:headline "Orders resting on the book"
              :subline (str resting " resting"
                            (when (pos? filled) (str " · " filled " filled"))
                            blocked-note " — they fill as the market reaches your price.")}]
      (pos? filled)
      [:success {:headline "Execution complete"
                 :subline (str filled " order" (when (not= 1 filled) "s")
                               " filled on Hyperliquid" blocked-note ".")}]
      :else nil)))

(defn- unanswered-row
  "The row whose order request ended with `err`. Unless the request certainly was not
  sent, the order may have been placed."
  [row err]
  (if (= :not-sent (:delivery (ex-data err)))
    (recovery/not-sent row (execution-workflow/error-message err))
    (recovery/sent-order-failure row nil (execution-workflow/error-message err))))

(defn- failed-pre-action-response
  [responses]
  (some #(when-not (execution/response-ok? %) %) responses))

(defn- random-optimizer-cloid
  "A fresh magic-tagged cloid for one optimizer order. The 12-byte uniqueness suffix
  comes from crypto.getRandomValues; falls back to a time+counter hex string in the
  (test/headless) case where crypto is unavailable, since uniqueness — not
  unpredictability — is all that matters here."
  []
  (let [hex (if (and (exists? js/crypto) (.-getRandomValues js/crypto))
              (let [buf (js/Uint8Array. 12)]
                (.getRandomValues js/crypto buf)
                (->> (array-seq buf)
                     (map #(.padStart (.toString % 16) 2 "0"))
                     (apply str)))
              (.toString (js/Math.floor (* (js/Date.now) 1000000)) 16))]
    (cloid/make-cloid hex)))

(defn- fail-ready-rows
  [rows message]
  (mapv #(if (= :ready (:status %)) (recovery/not-sent % message) %) rows))

(defn- with-order-kept
  "`rows` with the row of an order that could not be replaced as the earlier run left it."
  [rows kept]
  (mapv #(if (= (:row-id kept) (:row-id %)) kept %) rows))

(def ^:private post-only-reprice-attempts
  2)

(defn- submit-with-reprice!
  "Submits one order action. If Hyperliquid rejects a post-only order because it would have
  immediately matched, reprices it to rest at the live touch carried in the rejection bbo and
  resubmits (up to `attempts-left` times). Any other outcome (ok, or a non-cross error) resolves
  as-is. This makes a passive order self-correct to the current book instead of hard-failing when
  the book moved since the plan was built."
  [submit-order! store target action attempts-left]
  (-> (preflight/submit-action! submit-order! store target action)
      (.then (fn [resp]
               (if (and (pos? attempts-left)
                        (not (execution/response-ok? resp)))
                 (if-let [bbo (execution/post-only-cross-bbo resp)]
                   (if-let [action* (execution/reprice-post-only-action action bbo)]
                     (submit-with-reprice! submit-order! store target action*
                                           (dec attempts-left))
                     (js/Promise.resolve resp))
                   (js/Promise.resolve resp))
                 (js/Promise.resolve resp))))))

(defn- settled-row
  [row resp]
  (cond
    (execution/response-ok? resp)
    (let [realized (execution/realized-fill row resp)]
      (cond-> (assoc row
                     :status (execution/settled-row-status resp)
                     :response resp)
        (some? realized) (assoc :realized realized)))

    :else
    (recovery/sent-order-failure row resp (execution-workflow/order-error-message resp))))

(defn- submit-execution-row!
  [submit-order! store target row]
  (if-not (= :ready (:status row))
    (js/Promise.resolve row)
    (do
      (swap! store execution-workflow/set-run-attempt-row-status
             (:row-id row) {:status :working})
      (let [request (:request row)
            pre-actions (->> (:pre-actions request)
                             (filter map?)
                             vec)
            action (:action request)
            result-promise
            (if-not (map? action)
              (js/Promise.resolve
               (recovery/not-sent row "Execution row is missing an order action."))
              (let [submit-promise
                    (.then (preflight/submit-actions! submit-order! store target pre-actions)
                           (fn [pre-responses]
                             (if-let [failed-pre-action (failed-pre-action-response pre-responses)]
                               (-> (recovery/not-sent row (execution-workflow/order-error-message
                                                           failed-pre-action))
                                   (assoc :pre-action-responses pre-responses))
                               (-> (submit-with-reprice! submit-order! store target action
                                                         post-only-reprice-attempts)
                                   (.then #(settled-row row %))
                                   (.catch #(unanswered-row row %))))))]
                (.catch submit-promise
                        (fn [err]
                          (recovery/not-sent row (execution-workflow/error-message err))))))]
        (.then result-promise
               (fn [result-row]
                 (swap! store execution-workflow/set-run-attempt-row-status
                        (:row-id result-row)
                        (select-keys result-row [:status :error]))
                 result-row))))))

(defn- submit-execution-rows!
  [submit-order! store target rows]
  (reduce
   (fn [promise row]
     (.then promise
            (fn [submitted-rows]
              (if (and (= :ready (:status row))
                       (get-in @store contracts/execution-abort-requested-path))
                (let [aborted (assoc row :status :skipped :reason :aborted)]
                  (swap! store execution-workflow/set-run-attempt-row-status
                         (:row-id aborted) {:status :skipped :reason :aborted})
                  (js/Promise.resolve (conj submitted-rows aborted)))
                (-> (submit-execution-row! submit-order! store target row)
                    (.then (fn [submitted-row]
                             (conj submitted-rows submitted-row))))))))
   (js/Promise.resolve [])
   rows))

(defn- refresh-after-execution!
  [{:keys [dispatch! refresh-open-orders!]} store address ledger]
  (let [rows (:rows ledger)
        unconfirmed? (some recovery/unconfirmed? rows)]
    (when (and address
               (or unconfirmed?
                   (some #(contains? #{:submitted :resting} (:status %)) rows)
                   (= :ok (get-in ledger [:cancellations :status]))
                   (some? (:message ledger))))
      (dispatch! store nil [[:actions/load-user-data address]
                            [:actions/refresh-order-history]])
      (when (and (fn? refresh-open-orders!)
                 (or unconfirmed?
                     (some #(= :resting (:status %)) rows)))
        (refresh-open-orders! store)))))

(defn- execution-mutation-target
  [state]
  (let [owner-address (or (account-context/owner-address state)
                          (get-in state [:wallet :address]))
        account-address (or (account-context/active-trading-account-address state)
                            owner-address)
        vault-address (account-context/exchange-vault-address state)]
    {:owner-address owner-address
     :account-address account-address
     :options (cond-> {}
                vault-address (assoc :vault-address vault-address))}))

(defn- not-replaced-message
  "What to say when `plan` replaces an order, which is cancelled by the time that its
  `rows` are sent, and no new one was placed for it, also when a pause held it back.
  Otherwise nil."
  [{:keys [replaces]} rows]
  (when-let [row (some #(when (= (:row-id replaces) (:row-id %)) %) rows)]
    (when (or (= :aborted (:reason row))
              (and (= :failed (:status row)) (not (recovery/unconfirmed? row))))
      (str/trim (str "The earlier order was cancelled and no new one was placed. "
                     (get-in row [:error :message]))))))

(defn- settled-rows!
  "Promise of {:rows :message :cancellations} once every order of the run was sent and
  answered, or held back."
  [{:keys [submit-order!] :as env} store {:keys [target plan rows] :as run}]
  (-> (preflight/clear-the-way! env store run)
      (.then (fn [{:keys [ok? order-gone? message cancellations]}]
               (-> (cond
                     ok? (submit-execution-rows! submit-order! store target rows)
                     order-gone? (js/Promise.resolve (with-order-kept rows (:replaces plan)))
                     :else (js/Promise.resolve (fail-ready-rows rows message)))
                   (.then (fn [rows]
                            {:rows rows
                             :message (or message (not-replaced-message plan rows))
                             :cancellations cancellations})))))))

(def ^:private another-tab-message
  "Another tab is sending orders for this account, so none were sent from here. Try again when it is done.")

(defn- alone!
  "What `send!` resolves to for the run, unless another tab is sending orders for the same
  account."
  [{:keys [target rows]} send!]
  (.then (locks/alone-as-far-as-known!
          (str "hyperopen:optimizer-run:" (:account-address target))
          send!)
         (fn [{:keys [acquired? value]}]
           (if acquired?
             value
             {:rows (fail-ready-rows rows another-tab-message)
              :message another-tab-message}))))

(defn- finish-run!
  "Notes what became of the run, says so and reads the account again. The run is over
  before it is saved, so the next one need not wait for that."
  [env store account-address attempt started-at-ms {:keys [rows message cancellations]}]
  (let [ledger (cond-> (assoc (execution-workflow/execution-ledger attempt
                                                                   started-at-ms
                                                                   ((:now-ms env))
                                                                   rows)
                              :account-address account-address)
                 (some? message) (assoc :message message)
                 (some? cancellations) (assoc :cancellations cancellations))]
    (swap! store execution-workflow/apply-execution-ledger ledger)
    (when-let [[kind toast] (execution-outcome-toast ledger)]
      (feedback-runtime/set-order-feedback-toast! store kind toast))
    (refresh-after-execution! env store account-address ledger)
    (execution-records/save! env store account-address ledger)
    ledger))

(defn- still-under-way?
  [state started-at-ms]
  (let [{:keys [status] :as execution} (get-in state contracts/execution-path)]
    (and (= :submitting status)
         (= started-at-ms (:started-at-ms execution)))))

(defn execute-portfolio-optimizer-plan-effect
  "Sends the orders of `plan`. The promise it returns holds the ledger of the run, and
  settles as soon as the next run may start."
  [env _ store plan]
  (let [state @store
        {:keys [owner-address account-address] :as target} (execution-mutation-target state)
        started-at-ms ((:now-ms env))
        env (update env :submit-order! time-limit/in-one-go (:now-ms env))
        attempt (execution/build-execution-attempt
                 {:plan plan
                  :market-by-key (get-in state [:asset-selector :market-by-key])
                  :orderbooks (:orderbooks state)
                  :cloid-fn (when-not (= :revert (:kind plan))
                              random-optimizer-cloid)})
        run {:state state
             :target target
             :plan plan
             :rows (:rows attempt)
             :started-at-ms started-at-ms}
        finish! #(finish-run! env store account-address attempt started-at-ms %)]
    (if-not owner-address
      (let [ledger (execution-workflow/execution-ledger
                    attempt
                    started-at-ms
                    ((:now-ms env))
                    (fail-ready-rows (:rows attempt) "Connect your wallet before executing."))]
        (swap! store execution-workflow/apply-execution-ledger ledger)
        (js/Promise.resolve ledger))
      (do
        (swap! store assoc-in
               contracts/execution-path
               (execution-workflow/begin-execution-state attempt started-at-ms))
        (-> (js/Promise.resolve nil)
            (.then #(alone! run (fn [] (settled-rows! env store run))))
            (.then finish!)
            (.catch (fn [err]
                      (if (still-under-way? @store started-at-ms)
                        (finish! {:rows (execution-workflow/interrupted-rows
                                         (get-in @store (conj contracts/execution-run-attempt-path
                                                              :rows)))})
                        (throw err)))))))))
