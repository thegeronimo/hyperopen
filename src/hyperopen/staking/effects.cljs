(ns hyperopen.staking.effects
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.promise-effects :as promise-effects]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.staking.account-scope :as account-scope]
            [hyperopen.staking.actions :as staking-actions]
            [hyperopen.staking.submission :as submission]))

(defn- staking-route-active?
  [store]
  (staking-actions/staking-route?
   (get-in @store [:router :path] "")))

(defn- allow-route?
  [store opts]
  (or (true? (:skip-route-gate? (or opts {})))
      (staking-route-active? store)))

(defn- request-opts
  [opts]
  (dissoc (or opts {}) :skip-route-gate?))

(defn- resolve-address
  [store address]
  (or (account-context/normalize-address address)
      (account-context/native-staking-account-address @store)))

(defn api-fetch-staking-validator-summaries!
  [{:keys [store
           request-staking-validator-summaries!
           begin-staking-validator-summaries-load
           apply-staking-validator-summaries-success
           apply-staking-validator-summaries-error
           opts]}]
  (if (allow-route? store opts)
    (let [request-opts* (request-opts opts)]
      (swap! store begin-staking-validator-summaries-load)
      (-> (request-staking-validator-summaries! request-opts*)
          (.then (promise-effects/apply-success-and-return
                  store
                  apply-staking-validator-summaries-success))
          (.catch (promise-effects/apply-error-and-reject
                   store
                   apply-staking-validator-summaries-error))))
    (js/Promise.resolve nil)))

(defn- current-staking-request?
  [state address resource generation]
  (and (account-scope/current-address? state address)
       (= generation (get-in state [:staking :request-generations resource]))))

(defn- begin-current-staking-request!
  [store address resource begin-load]
  (let [generation (atom nil)]
    (swap! store
           (fn [state]
             (if (account-scope/current-address? state address)
               (let [next-generation (inc (get-in state [:staking :request-generations resource] 0))]
                 (reset! generation next-generation)
                 (-> (begin-load state)
                     (assoc-in [:staking :request-generations resource] next-generation)))
               state)))
    @generation))

(defn- apply-current-staking-success!
  [store address resource generation apply-success payload]
  (swap! store
         (fn [state]
           (if (current-staking-request? state address resource generation)
             (-> (apply-success state payload)
                 (assoc-in [:staking :loaded-for resource] address))
             state)))
  payload)

(defn- apply-current-staking-error-and-reject
  [store address resource generation apply-error]
  (fn [err]
    (swap! store
           (fn [state]
             (if (current-staking-request? state address resource generation)
               (apply-error state err)
               state)))
    (promise-effects/reject-error err)))

(defn- fetch-staking-resource!
  [resource {:keys [store address request! begin-load apply-success apply-error opts]}]
  (let [address* (resolve-address store address)]
    (if (and (allow-route? store opts) (seq address*))
      (if-let [generation (begin-current-staking-request!
                           store address* resource begin-load)]
        (-> (request! address* (request-opts opts))
            (.then (fn [payload]
                     (apply-current-staking-success!
                      store address* resource generation apply-success payload)))
            (.catch (apply-current-staking-error-and-reject
                     store address* resource generation apply-error)))
        (js/Promise.resolve nil))
      (js/Promise.resolve nil))))

(defn api-fetch-staking-delegator-summary!
  [{:keys [store address request-staking-delegator-summary!
           begin-staking-delegator-summary-load apply-staking-delegator-summary-success
           apply-staking-delegator-summary-error opts]}]
  (fetch-staking-resource!
   :delegator-summary {:store store :address address
                       :request! request-staking-delegator-summary!
                       :begin-load begin-staking-delegator-summary-load
                       :apply-success apply-staking-delegator-summary-success
                       :apply-error apply-staking-delegator-summary-error :opts opts}))

(defn api-fetch-staking-delegations!
  [{:keys [store address request-staking-delegations! begin-staking-delegations-load
           apply-staking-delegations-success apply-staking-delegations-error opts]}]
  (fetch-staking-resource!
   :delegations {:store store :address address :request! request-staking-delegations!
                 :begin-load begin-staking-delegations-load
                 :apply-success apply-staking-delegations-success
                 :apply-error apply-staking-delegations-error :opts opts}))

(defn api-fetch-staking-rewards!
  [{:keys [store address request-staking-delegator-rewards! begin-staking-rewards-load
           apply-staking-rewards-success apply-staking-rewards-error opts]}]
  (fetch-staking-resource!
   :rewards {:store store :address address :request! request-staking-delegator-rewards!
             :begin-load begin-staking-rewards-load
             :apply-success apply-staking-rewards-success
             :apply-error apply-staking-rewards-error :opts opts}))

(defn api-fetch-staking-history!
  [{:keys [store address request-staking-delegator-history! begin-staking-history-load
           apply-staking-history-success apply-staking-history-error opts]}]
  (fetch-staking-resource!
   :history {:store store :address address :request! request-staking-delegator-history!
             :begin-load begin-staking-history-load
             :apply-success apply-staking-history-success
             :apply-error apply-staking-history-error :opts opts}))

(defn api-fetch-staking-spot-state!
  [{:keys [store address request-spot-clearinghouse-state! begin-staking-spot-state-load
           apply-staking-spot-state-success apply-staking-spot-state-error opts]}]
  (fetch-staking-resource!
   :spot-state {:store store :address address :request! request-spot-clearinghouse-state!
                :begin-load begin-staking-spot-state-load
                :apply-success apply-staking-spot-state-success
                :apply-error apply-staking-spot-state-error :opts opts}))

(defn- fallback-exchange-response-error
  [resp]
  (or (:error resp)
      (:message resp)
      (:response resp)
      "Unknown exchange error"))

(defn- fallback-runtime-error-message
  [err]
  (or (some-> err .-message)
      (str err)))

(def ^:private submitting-keys-by-kind
  {:deposit :deposit?
   :withdraw :withdraw?
   :delegate :delegate?
   :undelegate :undelegate?
   :delegate? :delegate?
   :undelegate? :undelegate?
   :deposit? :deposit?
   :withdraw? :withdraw?})

(defn- submitting-key
  [kind]
  (get submitting-keys-by-kind kind :deposit?))

(defn- submit-label
  [kind]
  (case kind
    :deposit "Transfer to staking balance"
    :withdraw "Transfer to spot balance"
    :delegate "Stake"
    :undelegate "Unstake"
    "Staking action"))

(defn- set-submit-error!
  ([store show-toast! request message]
   (set-submit-error! store show-toast! request message nil))
  ([store show-toast! {:keys [kind] :as request} message err]
   (let [message* (or (not-empty (str/trim (str message)))
                      "Unable to submit staking action.")
         what (if (contains? #{:deposit :withdraw} kind) "Transfer" (submit-label kind))]
     (swap! store submission/not-carried-out (submitting-key kind) request message*)
     (show-toast! store :error (account-requests/failure-notice what message* err)))))

(defn- read-account-again!
  [store dispatch!]
  (when (fn? dispatch!)
    (let [form-error (get-in @store submission/form-error-path)]
      (dispatch! store nil [[:actions/load-staking]])
      (swap! store assoc-in submission/form-error-path form-error))))

(defn- submit-staking-action!
  [{:keys [store
           request
           dispatch!
           submit-action!
           exchange-response-error
           runtime-error-message
           show-toast!]
    :or {submit-action! trading-api/submit-token-delegate!
         exchange-response-error fallback-exchange-response-error
         runtime-error-message fallback-runtime-error-message
         show-toast! (fn [_store _kind _message] nil)}}]
  (let [state @store
        blocked-message (account-scope/mutations-blocked-message state)
        owner-address (account-context/owner-address state)
        kind (:kind request)
        action (:action request)
        label (submit-label kind)
        failure-prefix (str label " failed: ")
        reject! (partial set-submit-error! store show-toast! request)]
    (swap! store submission/note-request (submitting-key kind) request)
    (cond
      (seq blocked-message)
      (reject! blocked-message)

      (nil? owner-address)
      (reject! (str "Connect your wallet before submitting "
                    (str/lower-case label)
                    "."))

      (not (map? action))
      (reject! "Invalid staking request payload.")

      :else
      (.then (submit-action! store owner-address action)
             (fn [resp]
               (if (= "ok" (:status resp))
                 (do
                   (swap! store submission/succeeded (submitting-key kind) request)
                   (show-toast! store :success (str label " submitted."))
                   (read-account-again! store dispatch!))
                 (let [error-text (str/trim (str (exchange-response-error resp)))]
                   (reject! (str failure-prefix
                                 (if (seq error-text)
                                   error-text
                                   "Unknown exchange error")))))
               resp)
             (fn [err]
               (let [error-text (str/trim (str (runtime-error-message err)))]
                 (when (account-requests/outcome-unknown? err)
                   (read-account-again! store dispatch!))
                 (reject! (account-requests/failure-text
                           failure-prefix
                           (if (seq error-text)
                             error-text
                             "Unknown runtime error")
                           err)
                          err)))))))

(defn api-submit-staking-deposit!
  [{:keys [submit-c-deposit!]
    :as deps
    :or {submit-c-deposit! trading-api/submit-c-deposit!}}]
  (submit-staking-action!
   (assoc deps :submit-action! submit-c-deposit!)))

(defn api-submit-staking-withdraw!
  [{:keys [submit-c-withdraw!]
    :as deps
    :or {submit-c-withdraw! trading-api/submit-c-withdraw!}}]
  (submit-staking-action!
   (assoc deps :submit-action! submit-c-withdraw!)))

(defn api-submit-staking-delegate!
  [{:keys [submit-token-delegate!]
    :as deps
    :or {submit-token-delegate! trading-api/submit-token-delegate!}}]
  (submit-staking-action!
   (assoc deps :submit-action! submit-token-delegate!)))

(defn api-submit-staking-undelegate!
  [{:keys [submit-token-delegate!]
    :as deps
    :or {submit-token-delegate! trading-api/submit-token-delegate!}}]
  (submit-staking-action!
   (assoc deps :submit-action! submit-token-delegate!)))
