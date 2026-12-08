(ns hyperopen.strategies.infrastructure.executor
  "Sends Strategies orders through the shared agent delivery path
  (HO-SPEC-015 section 6, Milestone 4).

  Collaborators are injected as `deps`:

  - :post-info!       shared info request function (reads)
  - :send!            (fn [action opts] -> Promise), the
                      `delivery/sign-and-post-with-delivery!` contract: it
                      reserves the nonce, refuses degraded coordination,
                      commits the attempt before HTTP and never retries
  - :live!            (fn [] -> {:execution-enabled? :read-only? :agent-ready?
                      :owner-address :subaccounts #{address}})
  - :commit-attempt!  (fn [attempt] -> Promise) committed journal write
  - :now-ms!

  The refusal seam runs before any read and again immediately before HTTP.
  Opening orders need the execution gate; reduce-only closes, trims, cancels
  and flatten do not. Delivery `:not-sent` leaves the intents unattempted so
  a later pass may send them; `:unknown` marks them unknown so nothing is
  ever re-sent without a venue read."
  (:require [clojure.string :as str]
            [hyperopen.api.endpoints.account.portfolio :as portfolio-endpoints]
            [hyperopen.api.endpoints.orders :as order-endpoints]
            [hyperopen.api.trading.order-result :as order-result]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.orders :as orders]
            [hyperopen.strategies.infrastructure.reads :as reads]
            [hyperopen.strategies.infrastructure.wire :as wire]))

(def action-deadline-ms 30000)

(defn- now [deps] ((:now-ms! deps)))

(defn error-text [e]
  (cond (instance? js/Error e) (.-message e) (some? e) (str e) :else "unknown error"))

(defn- lower [x] (some-> x str str/trim str/lower-case not-empty))

(defn refusal
  "Why nothing may be sent now, or nil. `reduce-only?` sends skip the gate."
  [live account reduce-only?]
  (let [address (lower (:address account))
        owner (lower (:owner-address live))]
    (cond
      (and (not reduce-only?) (not (:execution-enabled? live))) :gate/off
      (:read-only? live) :capability/read-only
      (not (:agent-ready? live)) :signer/agent-not-ready
      (nil? address) :account/missing
      (not (or (= address owner) (contains? (set (map lower (:subaccounts live))) address))) :account/not-owned
      :else nil)))

(defn closes-only?
  "The gate is skipped only when the caller says so and every intent is in
  fact reduce-only."
  [reduce-only? intents]
  (and (true? reduce-only?) (seq intents) (every? :reduce-only? intents) true))

(defn entry-guard
  "Why `intents` must not be sent for the run as the journal holds it right
  now, or nil: the run is gone or no longer entering, or a cloid already has
  an order record or a committed send attempt."
  [{:keys [run attempted-cloids]} intents]
  (cond
    (nil? run) :run/missing
    (not (contains? #{:entry-approved :entering} (:state run))) :run/stale
    (:flatten-requested? run) :run/flattening
    (some #(or (contains? (:orders run) (:cloid %))
               (contains? (or attempted-cloids #{}) (:cloid %)))
          intents) :run/already-sent
    :else nil))

(defn- barrier [deps request-kind]
  {:cache-ttl-ms 0 :priority :high :dedupe-key [:strategies-executor request-kind (now deps)]})

(defn- field [m k] (or (get m k) (get m (name k))))

(defn- number-of [x]
  (let [n (cond (number? x) x (string? x) (js/Number x))]
    (when (and (number? n) (js/isFinite n)) n)))

(defn- full-coin [coin dex]
  (let [c (str coin)]
    (if (or (str/blank? dex) (str/includes? c ":")) c (str dex ":" c))))

(defn positions-of
  "`{coin signed-size}` from a `clearinghouseState` payload."
  [payload dex]
  (into {}
        (keep (fn [entry]
                (let [position (field entry :position)
                      coin (field position :coin)
                      szi (number-of (field position :szi))]
                  (when (and coin szi (not (zero? szi)))
                    [(full-coin coin dex) szi]))))
        (field payload :assetPositions)))

(defn open-orders-of
  "`[{:coin :oid :cloid :side :size}]` from a `frontendOpenOrders` payload."
  [payload dex]
  (into []
        (keep (fn [o]
                (when-let [coin (field o :coin)]
                  {:coin (full-coin coin dex)
                   :oid (field o :oid)
                   :cloid (field o :cloid)
                   :side (if (= "B" (field o :side)) :buy :sell)
                   :size (number-of (field o :sz))})))
        (when (sequential? payload) payload)))

(defn read-account!
  "Promise of `{:positions {coin size} :open-orders [...]}` for the account on the dex."
  [deps address dex]
  (-> (js/Promise.all
       #js [(portfolio-endpoints/request-clearinghouse-state! (:post-info! deps) address dex (barrier deps :clearinghouse))
            (order-endpoints/request-frontend-open-orders! (:post-info! deps) address dex (barrier deps :open-orders))])
      (.then (fn [arr]
               (let [[clearinghouse open] (array-seq arr)]
                 {:positions (positions-of clearinghouse dex)
                  :open-orders (open-orders-of open dex)})))))

(defn read-books!
  "Promise of `{:markets :snapshots}` for `coins` on `dex` (fresh l2 books)."
  [deps {:keys [dex coins depth-window-bps run-id step-id]}]
  (reads/read-step! (:post-info! deps)
                    {:run-id run-id :step-id (or step-id :execute) :kind :snapshot :mode :live
                     :dex dex :coins coins :depth-window-bps (or depth-window-bps 10)
                     :at-ms (now deps)}))

(defn read-dex-index!
  [deps dex]
  (-> ((:post-info! deps) {"type" "perpDexs"} (barrier deps :perp-dexs))
      (.then (fn [payload] (wire/dex-index payload dex)))))

(defn reprice
  "`intents` with the limit moved to `cap-bps` from the fresh mid in `books`.
  An intent whose coin has no fresh mid is dropped (never sent blind)."
  [intents books cap-bps markets]
  (into []
        (keep (fn [{:keys [coin side] :as intent}]
                (let [mid (get-in books [coin :mid])
                      sz-decimals (get-in markets [coin :sz-decimals])
                      px (when (and (number? mid) (pos? mid))
                           (orders/legal-limit-price mid cap-bps side sz-decimals))]
                  (when px (assoc intent :limit-px px :mid-at-send mid)))))
        intents))

(defn- leg->outcome [intent leg at-ms]
  (let [state (:order-state leg)]
    (merge {:cloid (:cloid intent) :sent-at-ms at-ms :mid-at-send (:mid-at-send intent) :oid (:oid leg)
            :delivery :response}
           (case (:placement-state leg)
             :accepted (if (= :filled state)
                         {:status :filled
                          :filled-size (or (number-of (:filled-base leg)) 0)
                          :avg-px (number-of (:avg-px leg))}
                         {:status :resting :filled-size 0})
             :rejected {:status :rejected :filled-size 0 :error (:reason leg)}
             {:status :unknown :filled-size 0 :error (some-> (:reason leg) name)}))))

(defn- outcomes-for [intents {:keys [delivery body error nonce http-status]} at-ms]
  (case delivery
    :response (let [{:keys [leg-results]} (order-result/normalize-order-response intents body)]
                (mapv (fn [intent leg] (assoc (leg->outcome intent leg at-ms) :nonce nonce :http-status http-status))
                      intents leg-results))
    :unknown (mapv (fn [intent] {:cloid (:cloid intent) :status :unknown :filled-size 0 :error error
                                 :sent-at-ms at-ms :mid-at-send (:mid-at-send intent) :nonce nonce
                                 :delivery :unknown})
                   intents)
    []))

(defn send-intents!
  "Send one order action for `intents` and resolve to `{:delivery :outcomes
  :error :phase}`. `:refused` names a refusal found before or during the
  send; refused and not-sent intents get no outcome."
  [deps {:keys [intents asset-ids account reduce-only? run-id kind]}]
  (let [live ((:live! deps))
        reduce-only? (closes-only? reduce-only? intents)
        action (wire/order-action asset-ids intents)]
    (cond
      (refusal live account reduce-only?)
      (js/Promise.resolve {:delivery :not-sent :refused (refusal live account reduce-only?) :outcomes []})

      (nil? action)
      (js/Promise.resolve {:delivery :not-sent :refused :wire/invalid :outcomes []})

      :else
      (let [expires-after (+ (now deps) action-deadline-ms)]
        (-> ((:send! deps)
             action
             {:expires-after expires-after
              :vault-address (:vault-address account)
              :on-send-attempt! (fn [{:keys [nonce]}]
                                  ((:commit-attempt! deps)
                                   {:run-id run-id :kind kind :nonce nonce :expires-after-ms expires-after
                                    :cloids (mapv :cloid intents) :at-ms (now deps)}))
              :before-send! (fn [_] (js/Promise.resolve (nil? (refusal ((:live! deps)) account reduce-only?))))})
            (.then (fn [{:keys [delivery error phase] :as result}]
                     {:delivery delivery
                      :error error
                      :phase phase
                      :outcomes (outcomes-for intents result (now deps))}))
            (.catch (fn [e] {:delivery :not-sent :error (error-text e) :outcomes []})))))))

(defn execute-entry!
  "Price `intents` from fresh books and send them. Resolves to
  `{:outcomes :books :markets :delivery :refused :error}`."
  [deps {:keys [intents account dex cap-bps depth-window-bps run-id kind reduce-only?]}]
  (let [live ((:live! deps))
        reduce-only? (closes-only? reduce-only? intents)
        refused (refusal live account reduce-only?)]
    (if refused
      (js/Promise.resolve {:delivery :not-sent :refused refused :outcomes []})
      (let [coins (vec (distinct (map :coin intents)))]
        (-> (js/Promise.all
             #js [(read-books! deps {:dex dex :coins coins :depth-window-bps depth-window-bps :run-id run-id :step-id kind})
                  (read-dex-index! deps dex)])
            (.then (fn [arr]
                     (let [[{:keys [markets snapshots]} dex-index] (array-seq arr)
                           priced (reprice intents snapshots cap-bps markets)
                           asset-ids (wire/asset-ids dex-index markets)]
                       (-> (send-intents! deps {:intents priced :asset-ids asset-ids :account account
                                                :reduce-only? reduce-only? :run-id run-id :kind kind})
                           (.then (fn [sent]
                                    (assoc sent :books snapshots :markets markets
                                           :unpriced (vec (remove (set (map :coin priced)) coins)))))))))
            (.catch (fn [e] {:delivery :not-sent :error (error-text e) :outcomes []})))))))

(defn- read-after-send
  "The fresh account read that follows a send. When it fails the send's
  outcomes are still returned, with `:read nil` and the failure under
  `:read-error`, so nothing sent is ever forgotten."
  [deps sent intents address dex snapshots]
  (-> (read-account! deps address dex)
      (.then (fn [after] (assoc sent :intents intents :read (assoc after :books snapshots))))
      (.catch (fn [e] (assoc sent :intents intents :read nil :read-error (error-text e))))))

(defn execute-exit!
  "One closing pass: read the account, size reduce-only closes from the
  venue's positions at the widened cap, send, then read the account again.
  Resolves to `{:intents :outcomes :read {:positions :open-orders :books}
  :refused :error}`."
  [deps {:keys [document run account dex depth-window-bps now-ms]}]
  (let [live ((:live! deps))
        refused (refusal live account true)
        address (:address account)
        coins (vec (keys (:markets run)))]
    (if refused
      (js/Promise.resolve {:refused refused :intents [] :outcomes []})
      (-> (js/Promise.all
           #js [(read-account! deps address dex)
                (read-books! deps {:dex dex :coins coins :depth-window-bps depth-window-bps
                                   :run-id (:id run) :step-id :exit})
                (read-dex-index! deps dex)])
          (.then (fn [arr]
                   (let [[{:keys [positions]} {:keys [markets snapshots]} dex-index] (array-seq arr)
                         run* (update run :markets merge markets)
                         intents (live-cycle/exit-intents document run* positions snapshots (or now-ms (now deps)))
                         intents (mapv #(assoc % :mid-at-send (get-in snapshots [(:coin %) :mid])) intents)
                         asset-ids (wire/asset-ids dex-index markets)]
                     (-> (if (seq intents)
                           (send-intents! deps {:intents intents :asset-ids asset-ids :account account
                                                :reduce-only? true :run-id (:id run) :kind :exit})
                           (js/Promise.resolve {:delivery :not-sent :outcomes []}))
                         (.then (fn [sent] (read-after-send deps sent intents address dex snapshots)))))))
          (.catch (fn [e] {:error (error-text e) :intents [] :outcomes []}))))))

(defn flatten!
  "Kill switch: cancel every working order of the account on the dex, then
  send reduce-only closes for every position in the run's markets at
  `cap-bps`. Never consults the execution gate. Resolves to `{:cancelled
  :intents :outcomes :read :refused :error}`."
  [deps {:keys [run account dex cap-bps depth-window-bps now-ms]}]
  (let [live ((:live! deps))
        refused (refusal live account true)
        address (:address account)
        coins (vec (keys (:markets run)))]
    (if refused
      (js/Promise.resolve {:refused refused :intents [] :outcomes []})
      (-> (js/Promise.all
           #js [(read-account! deps address dex)
                (read-books! deps {:dex dex :coins coins :depth-window-bps depth-window-bps
                                   :run-id (:id run) :step-id :flatten})
                (read-dex-index! deps dex)])
          (.then (fn [arr]
                   (let [[{:keys [positions open-orders]} {:keys [markets snapshots]} dex-index] (array-seq arr)
                         asset-ids (wire/asset-ids dex-index markets)
                         cancel (wire/cancel-action asset-ids open-orders)
                         closes (orders/exit-intents (live-cycle/universe-positions (update run :markets merge markets) positions)
                                                     snapshots {:slippage-cap-bps cap-bps :depth-cap-fraction 1}
                                                     0 {:now-ms (or now-ms (now deps)) :run-id (:id run)})
                         closes (mapv #(assoc % :kind :flatten :mid-at-send (get-in snapshots [(:coin %) :mid])
                                              :cloid (orders/cloid (:id run) (:coin %) :flatten (:child-index %) (or now-ms (now deps))))
                                      closes)]
                     (-> (if cancel
                           ((:send! deps) cancel {:expires-after (+ (now deps) action-deadline-ms)
                                                  :vault-address (:vault-address account)
                                                  :on-send-attempt! (fn [{:keys [nonce]}]
                                                                      ((:commit-attempt! deps)
                                                                       {:run-id (:id run) :kind :cancel :nonce nonce
                                                                        :oids (mapv :oid open-orders) :at-ms (now deps)}))})
                           (js/Promise.resolve {:delivery :not-sent}))
                         (.then (fn [cancel-result]
                                  (-> (if (seq closes)
                                        (send-intents! deps {:intents closes :asset-ids asset-ids :account account
                                                             :reduce-only? true :run-id (:id run) :kind :flatten})
                                        (js/Promise.resolve {:delivery :not-sent :outcomes []}))
                                      (.then (fn [sent]
                                               (read-after-send deps (assoc sent :cancelled (:delivery cancel-result))
                                                                closes address dex snapshots))))))))))
          (.catch (fn [e] {:error (error-text e) :intents [] :outcomes []}))))))

(defn- fill-of [row dex]
  {:coin (full-coin (field row :coin) dex)
   :px (number-of (field row :px))
   :size (number-of (field row :sz))
   :usd (* (or (number-of (field row :px)) 0) (or (number-of (field row :sz)) 0))
   :side (if (= "B" (field row :side)) :buy :sell)
   :time-ms (number-of (field row :time))
   :closed-pnl (or (number-of (field row :closedPnl)) 0)
   :fee (or (number-of (field row :fee)) 0)
   :cloid (field row :cloid)
   :oid (field row :oid)
   :dir (field row :dir)})

(defn read-fills!
  "Promise of the account's fills between `start-ms` and `end-ms`, newest
  last, as `{:coin :px :size :usd :side :time-ms :closed-pnl :fee :cloid}`."
  [deps {:keys [address dex start-ms end-ms]}]
  (-> (order-endpoints/request-user-fills-by-time! (:post-info! deps) address
                                                   {:start-ms start-ms :end-ms end-ms :aggregate? false}
                                                   (barrier deps :fills))
      (.then (fn [payload]
               (->> (when (sequential? payload) payload)
                    (mapv #(fill-of % dex))
                    (sort-by :time-ms)
                    vec)))))
