(ns hyperopen.test-support.exchange
  "A stand-in for the exchange that keeps its nonce and expiry rules, on a clock that
  jumps to the next timer.

  Each post is handled by the next step of `:script`; the last step goes on for ever.

  :ok              carried out and answered
  :refused         answered with a refusal, not carried out
  :nonce-too-low   answered with a nonce error, not carried out
  :unknown-api-wallet answered that the agent key is not known, not carried out
  :lost            carried out, the connection breaks
  :unsent          never arrives, the connection breaks
  :late            the connection breaks, arrives after the next post
  :bad-gateway     never arrives, 502 with a page
  :gateway-lost    carried out, 502 with a page
  :cut             carried out, 200 with an unreadable body
  :busy            never arrives, 429
  :forbidden       never arrives, 403 with a page
  :silent          carried out, no answer ever
  :delivered-twice the browser delivers it twice and shows the second answer"
  (:require [clojure.string :as str]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.api.service :as api-service]
            [hyperopen.api.trading.nonce-coordinator :as nonce-coordinator]
            [hyperopen.api.trading.wallet-requests :as wallet-requests]
            [hyperopen.platform :as platform]
            [hyperopen.platform.locks :as locks]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.wallet.agent-session :as agent-session]
            [hyperopen.wallet.provider-registry :as provider-registry]))

(def owner-address "0x1111111111111111111111111111111111111111")
(def agent-address "0x8fd379246834eac74b8419ffda202cf8051f7a03")
(def start-ms 1700000000000)

(def every-step
  [:ok :refused :nonce-too-low :lost :unsent :late :bad-gateway :gateway-lost :cut :busy
   :forbidden :silent :delivered-twice])

(defn- install-clock!
  []
  (let [now (atom start-ms)
        timers (atom {})
        next-id (atom 0)
        running? (atom true)
        original-now platform/now-ms
        original-set platform/set-timeout!
        original-clear platform/clear-timeout!]
    (letfn [(tick! [idle]
              (when @running?
                (js/setImmediate
                 (fn []
                   (if (and (>= idle 2) (seq @timers))
                     (let [[id {:keys [at-ms f]}] (apply min-key (comp :at-ms val) @timers)]
                       (swap! timers dissoc id)
                       (swap! now max at-ms)
                       (f)
                       (tick! 0))
                     (tick! (inc idle)))))))]
      (set! platform/now-ms (fn [] (swap! now inc)))
      (set! platform/set-timeout! (fn [f ms]
                                    (let [id (swap! next-id inc)]
                                      (swap! timers assoc id {:at-ms (+ @now ms) :f f})
                                      id)))
      (set! platform/clear-timeout! (fn [id] (swap! timers dissoc id) nil))
      (tick! 0)
      {:now now
       :restore! (fn []
                   (reset! running? false)
                   (set! platform/now-ms original-now)
                   (set! platform/set-timeout! original-set)
                   (set! platform/clear-timeout! original-clear))})))

(defn- json-answer
  [payload]
  #js {:ok true
       :status 200
       :text (fn [] (js/Promise.resolve (js/JSON.stringify (clj->js payload))))})

(defn- page-answer
  [status text]
  #js {:ok false
       :status status
       :text (fn [] (js/Promise.resolve text))})

(defn- plain-ok
  [action]
  {:status "ok" :response {:type "default"} :action-type (:type action)})

(defn- connection-error
  []
  (js/Promise.reject (js/TypeError. "Failed to fetch")))

(defn- receive!
  [{:keys [nonces carried-out now answer]} {:keys [action nonce expiresAfter] :as payload}]
  (cond
    (contains? @nonces nonce)
    {:status "err" :response (str "Invalid nonce: duplicate nonce " nonce)}

    (and expiresAfter (> @now expiresAfter))
    {:status "err" :response "Action expired"}

    :else
    (do
      (swap! nonces conj nonce)
      (swap! carried-out conj (select-keys payload [:action :nonce :vaultAddress]))
      (answer action))))

(defn- never-answered
  [signal]
  (js/Promise.
   (fn [_ reject]
     (when signal
       (.addEventListener signal "abort"
                          #(reject (js/DOMException. "The operation was aborted." "AbortError")))))))

(defn- handle-post!
  [{:keys [late] :as exchange} step payload signal]
  (let [waiting @late
        answer (case step
                 :ok (js/Promise.resolve (json-answer (receive! exchange payload)))
                 :refused (js/Promise.resolve
                           (json-answer {:status "err" :response "Insufficient margin."}))
                 :nonce-too-low (js/Promise.resolve
                                 (json-answer {:status "err" :response "nonce too low"}))
                 :unknown-api-wallet (js/Promise.resolve
                                      (json-answer {:status "err"
                                                    :response "User or API Wallet 0x1 does not exist."}))
                 :lost (do (receive! exchange payload) (connection-error))
                 :unsent (connection-error)
                 :late (do (swap! late conj payload) (connection-error))
                 :bad-gateway (js/Promise.resolve (page-answer 502 "<html>Bad gateway</html>"))
                 :gateway-lost (do (receive! exchange payload)
                                   (js/Promise.resolve (page-answer 502 "<html>Bad gateway</html>")))
                 :cut (do (receive! exchange payload)
                          (js/Promise.resolve #js {:ok true
                                                   :status 200
                                                   :text (fn [] (js/Promise.resolve "{\"status\":"))}))
                 :busy (js/Promise.resolve (page-answer 429 "Too many requests"))
                 :forbidden (js/Promise.resolve (page-answer 403 "<html>Forbidden</html>"))
                 :silent (do (receive! exchange payload) (never-answered signal))
                 :delivered-twice (do (receive! exchange payload)
                                      (js/Promise.resolve
                                       (json-answer (receive! exchange payload)))))]
    (when (seq waiting)
      (swap! late subvec (count waiting))
      (doseq [payload* waiting] (receive! exchange payload*)))
    answer))

(defn- silent-reads
  "Reads that are never answered. The app's own client would keep them in its queue and
  send them to the real exchange once the stand-in is gone."
  []
  (api-service/make-service
   {:info-client-instance {:request-info! (fn [& _] (js/Promise. (fn [_ _])))
                           :get-request-stats (constantly {})
                           :reset! (constantly nil)}}))

(defn- step-at
  [script index]
  (nth script index (peek script)))

(defn- wallet-rejection
  [& _]
  (js/Promise.reject #js {:code 4001 :message "User rejected the request."}))

(defn with-exchange
  "Runs `f` with {:store :posts :signatures :carried-out :script :now} and returns its
  promise. Everything it replaces is put back when that promise settles. `answer` gives
  the answer to an action that is carried out. With `wallet-says-no?` the user rejects
  whatever the wallet is asked to sign. What the app reads is not answered."
  [{:keys [script state answer wallet-says-no?]} f]
  (let [{:keys [now restore!]} (install-clock!)
        posts (atom [])
        signatures (atom [])
        script* (atom (vec script))
        exchange {:nonces (atom #{}) :carried-out (atom []) :late (atom []) :now now
                  :answer (or answer plain-ok)}
        sign! (fn [_address action & _]
                (swap! signatures conj action)
                (js/Promise.resolve #js {:r "0x01" :s "0x02" :v 27}))
        originals {:fetch (.-fetch js/globalThis)
                   :service (api-state/active-api-service)
                   :crypto trading-crypto-modules/load-trading-crypto-module!
                   :load agent-session/load-agent-session-by-mode
                   :persist agent-session/persist-agent-session-by-mode!
                   :provider provider-registry/provider}
        store (atom (merge {:wallet {:address owner-address
                                     :connected? true
                                     :chain-id "0xa4b1"
                                     :agent {:status :ready
                                             :storage-mode :session
                                             :agent-address agent-address
                                             :nonce-cursor (dec start-ms)}}}
                           state))]
    (nonce-coordinator/reset-memory-cursors!)
    (locks/reset-in-tab-state!)
    (wallet-requests/reset-requests!)
    (api-state/install-api-service! (silent-reads))
    (set! (.-fetch js/globalThis)
          (fn [url opts]
            (if (str/ends-with? (str url) "/exchange")
              (let [payload (js->clj (js/JSON.parse (.-body opts)) :keywordize-keys true)
                    step (step-at @script* (count @posts))]
                (swap! posts conj payload)
                (handle-post! exchange step payload (.-signal opts)))
              (js/Promise. (fn [_ _])))))
    (set! trading-crypto-modules/load-trading-crypto-module!
          (fn []
            (js/Promise.resolve
             (merge (zipmap [:sign-usd-class-transfer-action! :sign-send-asset-action!
                             :sign-c-deposit-action! :sign-c-withdraw-action!
                             :sign-token-delegate-action! :sign-withdraw3-action!]
                            (repeat (if wallet-says-no? wallet-rejection sign!)))
                    {:private-key->agent-address (constantly agent-address)
                     :sign-l1-action-with-private-key! sign!}))))
    (set! agent-session/load-agent-session-by-mode
          (fn [_ _] {:agent-address agent-address
                     :private-key "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                     :nonce-cursor (dec start-ms)}))
    (set! agent-session/persist-agent-session-by-mode! (fn [& _] true))
    (set! provider-registry/provider (fn [] nil))
    (-> (js/Promise.resolve nil)
        (.then (fn [_]
                 (f {:store store
                     :posts posts
                     :signatures signatures
                     :script script*
                     :carried-out (:carried-out exchange)
                     :now now})))
        (.finally (fn []
                    (restore!)
                    (wallet-requests/reset-requests!)
                    (nonce-coordinator/reset-memory-cursors!)
                    (api-state/install-api-service! (:service originals))
                    (set! (.-fetch js/globalThis) (:fetch originals))
                    (set! trading-crypto-modules/load-trading-crypto-module! (:crypto originals))
                    (set! agent-session/load-agent-session-by-mode (:load originals))
                    (set! agent-session/persist-agent-session-by-mode! (:persist originals))
                    (set! provider-registry/provider (:provider originals)))))))

(defn signing-code-fails!
  "From here to the end of `with-exchange` the signing code cannot be loaded."
  []
  (set! trading-crypto-modules/load-trading-crypto-module!
        (fn [] (js/Promise.reject (js/Error. "Failed to load the module.")))))

(defn outcome-of
  "Resolves to {:answer body} or {:error err}, never rejects."
  [promise]
  (-> promise
      (.then (fn [body] {:answer body}))
      (.catch (fn [err] {:error err}))))

(defn in-order
  "Runs `f` on each of `xs`, one after the other."
  [f xs]
  (reduce (fn [chain x] (.then chain (fn [_] (f x))))
          (js/Promise.resolve nil)
          xs))
