(ns hyperopen.wallet.agent-signing-flow-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.gateway.orders.commands :as commands]
            [hyperopen.api.trading.agent-actions :as agent-actions]
            [hyperopen.api.trading.http :as trading-http]
            [hyperopen.api.trading.nonce-coordinator :as nonce-coordinator]
            [hyperopen.platform :as platform]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.utils.hl-signing :as hl-signing]
            [hyperopen.wallet.agent-lockbox :as agent-lockbox]
            [hyperopen.wallet.agent-session :as agent-session]
            [hyperopen.wallet.connection-runtime :as connection-runtime]
            [hyperopen.wallet.core :as wallet]
            [hyperopen.wallet.provider-registry :as provider-registry]))

(def ^:private missing-api-wallet-message
  "Agent wallet not recognized by Hyperliquid. Enable Trading again.")

(declare sync-resolved)

(defn- thenable?
  [value]
  (and (some? value) (fn? (.-then value))))

(defn- chained
  [value]
  (if (thenable? value) value (sync-resolved value)))

(defn- sync-resolved
  [value]
  #js {:then (fn [on-value] (chained (on-value value)))
       :catch (fn [_] (sync-resolved value))})

(defn- sync-rejected
  [error]
  #js {:then (fn [_] (sync-rejected error))
       :catch (fn [on-error] (chained (on-error error)))})

(defn- settled-value
  [thenable]
  (let [settled (atom ::pending)]
    (.then thenable #(reset! settled %))
    @settled))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-char-gen 40)))

(defn- with-letter-case
  [text upper-flags]
  (apply str (map (fn [character upper?]
                    (if upper? (str/upper-case character) character))
                  text
                  (cycle upper-flags))))

(def ^:private case-flags-gen
  (gen/vector gen/boolean 1 12))

(defn- run-agent-action
  [{:keys [owner agent-address options response role-response]}]
  (let [session {:agent-address agent-address
                 :private-key (str "0x" (subs agent-address 2) "abcdefabcdefabcdefabcdef")
                 :last-approved-at 1700000000000
                 :nonce-cursor 1700000000001}
        store (atom {:wallet {:address owner
                              :agent {:status :ready
                                      :agent-address agent-address
                                      :storage-mode :session
                                      :local-protection-mode :plain
                                      :nonce-cursor 1700000000001}}})
        calls (atom [])
        record! (fn [label result]
                  (fn [& args]
                    (swap! calls conj (into [label] args))
                    result))
        crypto {:private-key->agent-address (constantly agent-address)
                :sign-l1-action-with-private-key!
                (fn [_private-key _action _nonce sign-options]
                  (swap! calls conj [:sign sign-options])
                  (sync-resolved #js {:r "0x01" :s "0x02" :v 27}))}]
    (with-redefs [trading-crypto-modules/load-trading-crypto-module! (fn [& _] (sync-resolved crypto))
                  agent-session/load-agent-session-by-mode (fn [& _] session)
                  agent-session/persist-agent-session-by-mode! (record! :persist-session true)
                  agent-session/clear-persisted-agent-session! (record! :clear-persisted-session true)
                  agent-lockbox/cache-unlocked-session! (fn [& _] nil)
                  agent-lockbox/clear-unlocked-session! (record! :clear-unlocked-session nil)
                  agent-lockbox/delete-locked-session! (record! :delete-locked-session nil)
                  nonce-coordinator/reserve-nonce! (fn [& _] (sync-resolved {:nonce 1700000000002}))
                  trading-http/post-signed-action! (fn
                                                     ([_action _nonce _signature]
                                                      (swap! calls conj [:post {}])
                                                      (sync-resolved response))
                                                     ([_action _nonce _signature post-options]
                                                      (swap! calls conj [:post post-options])
                                                      (sync-resolved response)))
                  trading-http/parse-json! identity
                  trading-http/fetch-user-role! (fn [address]
                                                  (swap! calls conj [:role-lookup address])
                                                  (sync-resolved role-response))]
      (let [result (settled-value
                    (agent-actions/sign-and-post-agent-action! store owner {:type "noop"} options))]
        {:result result
         :agent (get-in @store [:wallet :agent])
         :calls @calls}))))

(defn- calls-named
  [calls label]
  (filterv #(= label (first %)) calls))

(deftest vault-address-is-lower-cased-for-signing-and-posting-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [owner address-gen
                               agent-address address-gen
                               vault-address address-gen
                               case-flags case-flags-gen
                               vault? gen/boolean]
                  (let [submitted-vault (when vault?
                                          (str "0x" (with-letter-case (subs vault-address 2) case-flags)))
                        expected-vault (when vault? vault-address)
                        {:keys [result calls]} (run-agent-action
                                                {:owner owner
                                                 :agent-address agent-address
                                                 :options {:vault-address submitted-vault
                                                           :expires-after nil}
                                                 :response {:status "ok"}})]
                    (and (= {:status "ok"} result)
                         (= [expected-vault] (mapv (comp :vault-address second) (calls-named calls :sign)))
                         (= [expected-vault] (mapv (comp :vault-address second) (calls-named calls :post)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unknown-role-response-gen
  (gen/one-of [(gen/return {:role "missing"})
               (gen/return {:role "user"})
               (gen/fmap (fn [other-owner] {:role "agent" :data {:user other-owner}})
                         (gen/fmap #(str "0x" (apply str %)) (gen/vector (gen/elements (vec "01234567")) 39)))]))

(def ^:private missing-api-wallet-response-gen
  (gen/let [wallet address-gen
            case-flags case-flags-gen
            error-key (gen/elements [:error :response :message])]
    {:status "err"
     error-key (with-letter-case (str "User or API Wallet " wallet " does not exist.") case-flags)}))

(def ^:private unrelated-response-gen
  (gen/one-of [(gen/return {:status "ok" :response {:type "default"}})
               (gen/return {:status "err" :response "Insufficient margin to place order."})
               (gen/return {:status "err" :response "User does not have enough balance."})
               (gen/return {:status "err" :error "API wallet rate limited."})]))

(defn- session-invalidated?
  [{:keys [result agent calls]} owner]
  (and (= {:status "err" :error missing-api-wallet-message} result)
       (= :error (:status agent))
       (= missing-api-wallet-message (:error agent))
       (nil? (:agent-address agent))
       (= [owner] (mapv second (calls-named calls :clear-persisted-session)))
       (= [[:clear-unlocked-session owner]] (calls-named calls :clear-unlocked-session))
       (empty? (calls-named calls :persist-session))))

(defn- session-kept?
  [{:keys [result agent calls]} response agent-address]
  (and (= response result)
       (= :ready (:status agent))
       (= agent-address (:agent-address agent))
       (= 1700000000002 (:nonce-cursor agent))
       (= 1 (count (calls-named calls :persist-session)))
       (empty? (calls-named calls :clear-persisted-session))
       (empty? (calls-named calls :role-lookup))))

(deftest exchange-rejecting-unknown-api-wallet-invalidates-the-agent-session-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [owner (gen/fmap #(str "0x9" (subs % 3)) address-gen)
                               agent-address address-gen
                               missing-wallet? gen/boolean
                               missing-response missing-api-wallet-response-gen
                               unrelated-response unrelated-response-gen
                               role-response unknown-role-response-gen]
                  (let [response (if missing-wallet? missing-response unrelated-response)
                        outcome (run-agent-action {:owner owner
                                                   :agent-address agent-address
                                                   :options {:expires-after nil}
                                                   :response response
                                                   :role-response role-response})]
                    (if missing-wallet?
                      (session-invalidated? outcome owner)
                      (session-kept? outcome response agent-address)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private perp-context
  {:active-asset "MON"
   :asset-idx 215
   :market {:market-type :perp :szDecimals 0}})

(def ^:private whole-number-text-gen
  (gen/fmap str (gen/choose 100 50000)))

(deftest order-actions-keep-the-signed-wire-key-order-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [order-type (gen/elements [:limit :market :stop-market :stop-limit
                                                         :take-market :take-limit :scale])
                               side (gen/elements [:buy :sell])
                               size (gen/fmap str (gen/choose 10 1000))
                               price whole-number-text-gen
                               trigger whole-number-text-gen
                               leg-count (gen/choose 2 5)]
                  (let [request (commands/build-order-request
                                 perp-context
                                 {:type order-type
                                  :side side
                                  :size size
                                  :price price
                                  :trigger-px trigger
                                  :scale {:start "100" :end "90" :count leg-count :skew "1.00"}})
                        action (:action request)]
                    (and (= [:type :orders :grouping] (vec (keys action)))
                         (= "order" (:type action))
                         (= "na" (:grouping action))
                         (= (if (= :scale order-type) leg-count 1) (count (:orders action)))
                         (every? #(= [:a :b :p :s :r :t] (vec (keys %))) (:orders action))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest twap-actions-keep-the-signed-wire-key-order-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [side (gen/elements [:buy :sell])
                               size (gen/fmap str (gen/choose 10 1000))
                               hours (gen/choose 0 23)
                               minutes (gen/choose 5 59)
                               randomize gen/boolean
                               reduce-only gen/boolean]
                  (let [action (:action (commands/build-twap-action
                                         perp-context
                                         {:side side
                                          :size size
                                          :reduce-only reduce-only
                                          :twap {:hours hours :minutes minutes :randomize randomize}}))]
                    (and (= [:type :twap] (vec (take 2 (keys action))))
                         (= "twapOrder" (:type action))
                         (= [:a :b :s :r :m :t] (vec (keys (:twap action))))
                         (= [215 (= :buy side) size reduce-only (+ (* 60 hours) minutes) randomize]
                            (vec (vals (:twap action))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private persisted-session-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [agent-address]
                           {:agent-address agent-address
                            :private-key (str agent-address "abcdefabcdefabcdefabcdef")
                            :last-approved-at 1700000000000
                            :nonce-cursor 1700000000001})
                         address-gen)]))

(defn- account-provider
  [accounts]
  #js {:request (fn [payload]
                  (case (.-method payload)
                    "eth_requestAccounts" (sync-resolved (clj->js accounts))
                    "eth_chainId" (sync-resolved "0xa4b1")
                    (sync-resolved nil)))})

(defn- connect-wallet-through
  [connect! {:keys [accounts persisted-session throwing-handler?]}]
  (let [store (atom {:wallet {:connected? false
                              :address nil
                              :connecting? false
                              :error nil
                              :agent {:status :not-ready
                                      :storage-mode :session}}})
        dispatches (atom [])
        notifications (atom [])
        previous-handler (wallet/current-on-connected-handler)]
    (with-redefs [agent-lockbox/load-unlocked-session (fn [& _] persisted-session)
                  agent-session/load-persisted-agent-session-snapshot (fn [& _] nil)]
      (try
        (wallet/reset-provider-registry!)
        (wallet/set-provider-override! (account-provider accounts))
        (wallet/set-on-connected-handler!
         (fn [connected-store connected-address]
           (swap! notifications conj connected-address)
           (connection-runtime/handle-wallet-connected!
            {:store connected-store
             :connected-address connected-address
             :should-auto-enable-agent-trading? connection-runtime/should-auto-enable-agent-trading?
             :dispatch! (fn [_store _event actions]
                          (swap! dispatches conj actions))})
           (when throwing-handler?
             (throw (js/Error. "handler failed")))))
        (connect! store accounts)
        {:wallet (:wallet @store)
         :dispatches @dispatches
         :notifications @notifications}
        (finally
          (wallet/set-on-connected-handler! previous-handler)
          (wallet/reset-provider-registry!))))))

(defn- request-connection
  [store _accounts]
  (wallet/request-connection! store))

(defn- silent-account-update
  [store accounts]
  (wallet/set-connected! store (first accounts)))

(deftest connecting-a-wallet-auto-enables-trading-only-without-a-session-property-test
  (let [original-warn (.-warn js/console)
        result (try
                 (set! (.-warn js/console) (fn [& _] nil))
                 (tc/quick-check
                  150
                  (prop/for-all [account address-gen
                                 case-flags case-flags-gen
                                 other-accounts (gen/vector address-gen 0 2)
                                 persisted-session persisted-session-gen
                                 throwing-handler? gen/boolean
                                 user-initiated? gen/boolean]
                    (let [reported-account (str "0x" (with-letter-case (subs account 2) case-flags))
                          {:keys [wallet dispatches notifications]}
                          (connect-wallet-through
                           (if user-initiated? request-connection silent-account-update)
                           {:accounts (into [reported-account] other-accounts)
                            :persisted-session persisted-session
                            :throwing-handler? throwing-handler?})]
                      (and (true? (:connected? wallet))
                           (= reported-account (:address wallet))
                           (= (if persisted-session :ready :not-ready) (get-in wallet [:agent :status]))
                           (= (if user-initiated? [reported-account] []) notifications)
                           (= (if (and user-initiated? (nil? persisted-session))
                                [[[:actions/enable-agent-trading]]]
                                [])
                              dispatches)))))
                 (finally
                   (set! (.-warn js/console) original-warn)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest auto-enable-requires-the-connected-address-to-match-a-not-ready-wallet-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [wallet-address address-gen
                               other-address address-gen
                               case-flags case-flags-gen
                               same-address? gen/boolean
                               connected? (gen/elements [true false nil])
                               status (gen/elements [:not-ready :ready :approving :error :locked :unlocking])]
                  (let [connected-address (if same-address?
                                            (str "0x" (with-letter-case (subs wallet-address 2) case-flags))
                                            other-address)
                        store (atom {:wallet {:connected? connected?
                                              :address wallet-address
                                              :agent {:status status}}})
                        dispatches (atom [])]
                    (connection-runtime/handle-wallet-connected!
                     {:store store
                      :connected-address connected-address
                      :should-auto-enable-agent-trading? connection-runtime/should-auto-enable-agent-trading?
                      :dispatch! (fn [_store _event actions]
                                   (swap! dispatches conj actions))})
                    (= (if (and (true? connected?)
                                (= :not-ready status)
                                (or same-address? (= wallet-address other-address)))
                         [[[:actions/enable-agent-trading]]]
                         [])
                       @dispatches))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private signing-attempt-order
  [["eth_signTypedData_v4" :json-text]
   ["eth_signTypedData_v4" :object]
   ["eth_signTypedData" :object]])

(def ^:private valid-signature
  (str "0x" (apply str (repeat 64 "1")) (apply str (repeat 64 "2")) "1b"))

(def ^:private unsupported-request-message-gen
  (gen/let [phrase (gen/elements ["Method not found" "Unsupported method" "Request not supported"
                                  "Invalid parameters" "Must provide an Ethereum address"
                                  "Invalid message" "Invalid params"])
            case-flags case-flags-gen
            prefix (gen/elements ["" "RPC Error: " "MetaMask - "])]
    (str prefix (with-letter-case phrase case-flags) ".")))

(def ^:private final-request-message-gen
  (gen/elements ["User rejected the request." "User denied message signature"
                 "Ledger device locked" "Internal JSON-RPC error."]))

(defn- wallet-error
  [shape message]
  (case shape
    :error (js/Error. message)
    :message #js {:message message}
    :data #js {:data #js {:message message}}
    #js {:error #js {:message message}}))

(def ^:private signing-step-gen
  (gen/one-of [(gen/return {:kind :signed})
               (gen/let [message unsupported-request-message-gen
                         shape (gen/elements [:error :message :data :nested-error])]
                 {:kind :unsupported :message message :shape shape})
               (gen/let [message final-request-message-gen
                         shape (gen/elements [:error :message :data :nested-error])]
                 {:kind :refused :message message :shape shape})]))

(defn- expected-attempt-count
  [steps]
  (let [leading-unsupported (count (take-while #(= :unsupported (:kind %)) steps))]
    (min (count steps) (inc leading-unsupported))))

(defn- request-shape
  [address [method [signer typed-data]]]
  [method
   (= address signer)
   (cond
     (and (string? typed-data)
          (= "HyperliquidTransaction:ApproveAgent" (aget (js/JSON.parse typed-data) "primaryType")))
     :json-text

     (and (object? typed-data)
          (= "HyperliquidTransaction:ApproveAgent" (aget typed-data "primaryType")))
     :object

     :else :unknown)])

(defn- sign-approval-against-wallet
  [address steps]
  (let [requests (atom [])
        timers (atom [])
        remaining (atom steps)]
    (with-redefs [provider-registry/provider (fn [] #js {})
                  platform/set-timeout! (fn [_callback delay-ms]
                                          (swap! timers conj delay-ms)
                                          nil)
                  hl-signing/request-signature!
                  (fn [_provider method params]
                    (let [{:keys [kind shape message]} (first @remaining)]
                      (swap! remaining rest)
                      (swap! requests conj [method params])
                      (if (= :signed kind)
                        (sync-resolved valid-signature)
                        (sync-rejected (wallet-error shape message)))))]
      (.catch (hl-signing/sign-approve-agent-action!
               address
               (agent-session/build-approve-agent-action address 1700000000000))
              (fn [_] nil)))
    {:requests (mapv #(request-shape address %) @requests)
     :timers @timers}))

(deftest typed-data-signing-falls-back-through-wallet-methods-under-a-timeout-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [address address-gen
                               steps (gen/vector signing-step-gen 3)]
                  (let [{:keys [requests timers]} (sign-approval-against-wallet address steps)]
                    (and (= (mapv (fn [[method payload-kind]] [method true payload-kind])
                                  (take (expected-attempt-count steps) signing-attempt-order))
                            requests)
                         (= 1 (count timers))
                         (every? #(and (number? %) (pos? %)) timers)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
