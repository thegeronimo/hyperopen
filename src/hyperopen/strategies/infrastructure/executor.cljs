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
  and flatten do not. Delivery `:not-sent` leaves the intents without an
  outcome, so a later pass may send them, unless their attempt was already
  written down (a refusal at the final guard, or a deadline that elapsed
  after signing): then they are recorded as `:not-sent` and never tried
  again. `:unknown` marks them unknown so nothing is ever re-sent without a
  venue read."
  (:require [clojure.string :as str]
            [hyperopen.api.endpoints.account.portfolio :as portfolio-endpoints]
            [hyperopen.api.endpoints.orders :as order-endpoints]
            [hyperopen.api.trading.order-result :as order-result]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.holdings :as holdings]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.orders :as orders]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.strategies.domain.settlement :as settlement]
            [hyperopen.strategies.infrastructure.info-budget :as budget]
            [hyperopen.strategies.infrastructure.reads :as reads]
            [hyperopen.strategies.infrastructure.wire :as wire]))

(def action-deadline-ms settlement/order-lifetime-ms)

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

(defn- lateness-check
  "A question for right before a send: whether the pass that began at
  `began-at-ms`, else now, took so long that its numbers are too old to send
  by. The answer is the refusal, or nil."
  [deps began-at-ms]
  (let [since-ms (or began-at-ms (now deps))]
    #(when (time-limit/interrupted? since-ms (now deps)) :run/too-late)))

(defn closes-only?
  "The gate is skipped only when the caller says so and every intent is in
  fact reduce-only."
  [reduce-only? intents]
  (and (true? reduce-only?) (seq intents) (every? :reduce-only? intents) true))

(defn entry-send-guard
  "Why an entry or trim must not leave for the run as the journal holds it
  right now, or nil. Asked right before HTTP: by then delivery has committed
  this send's own attempt row, so only the run's state, the flatten latch,
  attempts that cannot be read, every copy of the settings under `:sleeves`
  (given for orders that open positions) and, when `now-ms` is given, the
  window of the `intents` of `kind` are judged."
  ([{:keys [run unreadable-attempts sleeves]}]
   (cond
     (nil? run) :run/missing
     (not (contains? #{:entry-approved :entering} (:state run))) :run/stale
     (live-cycle/flatten-latched? run) :run/flattening
     (pos? (or unreadable-attempts 0)) :run/unreadable
     :else (some settings/entry-refusal sleeves)))
  ([{:keys [run] :as journaled} kind intents now-ms]
   (or (entry-send-guard journaled)
       (when-not (live-cycle/sendable? run kind intents now-ms) :run/too-late))))

(defn entry-guard
  "Why `intents` must not be sent for the run as the journal holds it right
  now, or nil: what `entry-send-guard` refuses, or a cloid that already has an
  order record or a committed send attempt."
  ([{:keys [run attempted-cloids] :as journaled} intents]
   (or (entry-send-guard journaled)
       (when (some #(or (contains? (:orders run) (:cloid %))
                        (contains? (or attempted-cloids #{}) (:cloid %)))
                   intents)
         :run/already-sent)))
  ([journaled kind intents now-ms]
   (or (entry-guard journaled intents)
       (entry-send-guard journaled kind intents now-ms))))

(defn exit-guard
  "Why no closing pass may be sent for the run as the journal holds it right
  now, or nil. A run that never sent an entry order has nothing to close."
  [{:keys [run]}]
  (cond
    (nil? run) :run/missing
    (not= :exit-submitted (:state run)) :run/stale
    (some? (:held-step run)) :run/held
    (not (holdings/entry-sent? run)) :run/nothing-entered
    :else nil))

(defn flatten-guard
  "Why no flatten pass may be sent for the run as the journal holds it right
  now, or nil."
  [{:keys [run]}]
  (cond
    (nil? run) :run/missing
    (contracts/terminal-run-state? (:state run)) :run/ended
    (not (live-cycle/flatten-latched? run)) :run/not-requested
    (not (holdings/flatten-may-close? run)) :run/nothing-held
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
  "`{coin signed-size}` from a `clearinghouseState` payload. Throws when the
  payload has no position list, so a malformed answer reads as a failed read
  and never as a flat account."
  [payload dex]
  (let [entries (field payload :assetPositions)]
    (when-not (sequential? entries)
      (throw (ex-info "clearinghouseState without assetPositions" {:payload payload})))
    (into {}
          (keep (fn [entry]
                  (let [position (field entry :position)
                        coin (field position :coin)
                        szi (number-of (field position :szi))]
                    (when (and coin szi (not (zero? szi)))
                      [(full-coin coin dex) szi]))))
          entries)))

(defn open-orders-of
  "`[{:coin :oid :cloid :side :size}]` from a `frontendOpenOrders` payload.
  Throws when the payload is not a list, for the same reason as
  `positions-of`."
  [payload dex]
  (when-not (sequential? payload)
    (throw (ex-info "frontendOpenOrders is not a list" {:payload payload})))
  (into []
        (keep (fn [o]
                (when-let [coin (field o :coin)]
                  {:coin (full-coin coin dex)
                   :oid (field o :oid)
                   :cloid (field o :cloid)
                   :side (if (= "B" (field o :side)) :buy :sell)
                   :size (number-of (field o :sz))})))
        payload))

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
  "Promise of `{:markets :snapshots}` for `coins` on `dex` (fresh l2 books
  only: pricing an order needs no trade read, and books cost a tenth of the
  weight). An order waits for them, so they go before the reads of replays."
  [deps {:keys [dex coins depth-window-bps run-id step-id]}]
  (reads/read-step! (:post-info! deps)
                    {:run-id run-id :step-id (or step-id :execute) :kind :snapshot :mode :live
                     :dex dex :coins coins :depth-window-bps (or depth-window-bps 10)
                     :books-only? true
                     :acquire! budget/acquire-first!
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

(defn- same-outcome [intents status {:keys [delivery error nonce]} at-ms]
  (mapv (fn [intent] {:cloid (:cloid intent) :status status :filled-size 0 :error error
                      :sent-at-ms at-ms :mid-at-send (:mid-at-send intent) :nonce nonce
                      :delivery delivery})
        intents))

(defn- outcomes-for [intents {:keys [delivery body nonce http-status] :as result} recorded? at-ms]
  (case delivery
    :response (let [{:keys [leg-results]} (order-result/normalize-order-response intents body)]
                (mapv (fn [intent leg] (assoc (leg->outcome intent leg at-ms) :nonce nonce :http-status http-status))
                      intents leg-results))
    :unknown (same-outcome intents :unknown result at-ms)
    :not-sent (if recorded? (same-outcome intents :not-sent result at-ms) [])
    []))

(defn send-intents!
  "Send one order action for `intents` and resolve to `{:delivery :outcomes
  :error :phase}`. `:refused` names a refusal found before or during the
  send; intents that did not leave get an outcome only when their attempt was
  written down. `:before-send-guard!`, when given, is asked once more right
  before HTTP (a Promise of a refusal reason or nil) so a journal change
  during the reads still stops the send. `:too-late` is the `lateness-check` of
  the pass, asked at the same moment."
  [deps {:keys [intents asset-ids account reduce-only? run-id kind before-send-guard! too-late]}]
  (let [live ((:live! deps))
        too-late (or too-late (lateness-check deps nil))
        reduce-only? (closes-only? reduce-only? intents)
        action (wire/order-action asset-ids intents)
        guard! (or before-send-guard! (fn [] (js/Promise.resolve nil)))]
    (cond
      (refusal live account reduce-only?)
      (js/Promise.resolve {:delivery :not-sent :refused (refusal live account reduce-only?) :outcomes []})

      (nil? action)
      (js/Promise.resolve {:delivery :not-sent :refused :wire/invalid :outcomes []})

      :else
      (let [expires-after (+ (now deps) action-deadline-ms)
            stopped-by (atom nil)
            recorded? (atom false)]
        (-> ((:send! deps)
             action
             {:expires-after expires-after
              :vault-address (:vault-address account)
              :on-send-attempt! (fn [{:keys [nonce]}]
                                  (reset! recorded? true)
                                  (-> ((:commit-attempt! deps)
                                       {:run-id run-id :kind kind :nonce nonce :expires-after-ms expires-after
                                        :cloids (mapv :cloid intents)
                                        :orders (mapv #(select-keys % [:cloid :coin :side :size :reduce-only?]) intents)
                                        :at-ms (now deps)})
                                      (.catch (fn [e] (reset! recorded? false) (throw e)))))
              :before-send! (fn [_]
                              (-> (guard!)
                                  (.then (fn [guarded]
                                           (reset! stopped-by (or guarded (too-late) (refusal ((:live! deps)) account reduce-only?)))
                                           (nil? @stopped-by)))))})
            (.then (fn [{:keys [delivery error phase] :as result}]
                     {:delivery delivery
                      :refused @stopped-by
                      :error error
                      :phase phase
                      :outcomes (outcomes-for intents result @recorded? (now deps))}))
            (.catch (fn [e] {:delivery :not-sent :error (error-text e) :outcomes []})))))))

(defn execute-entry!
  "Price `intents` from fresh books and send them. Resolves to
  `{:outcomes :books :markets :delivery :refused :error}`."
  [deps {:keys [intents account dex cap-bps depth-window-bps run-id kind reduce-only? before-send-guard!]}]
  (let [too-late (lateness-check deps nil)
        live ((:live! deps))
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
                                                :reduce-only? reduce-only? :run-id run-id :kind kind
                                                :before-send-guard! before-send-guard! :too-late too-late})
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
  "One closing pass: read the account, close what the run opened as far as
  the venue still shows it, reduce-only at the widened cap, then read the
  account again.
  Resolves to `{:intents :outcomes :read {:positions :open-orders :books}
  :refused :error}`."
  [deps {:keys [document run account dex depth-window-bps now-ms began-at-ms]}]
  (let [too-late (lateness-check deps began-at-ms)
        live ((:live! deps))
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
                                                :reduce-only? true :run-id (:id run) :kind :exit
                                                :too-late too-late})
                           (js/Promise.resolve {:delivery :not-sent :outcomes []}))
                         (.then (fn [sent] (read-after-send deps sent intents address dex snapshots)))))))
          (.catch (fn [e] {:error (error-text e) :intents [] :outcomes []}))))))

(defn flatten!
  "Kill switch: cancel every working order of the account on the dex, then
  send reduce-only closes for every position in the run's markets at
  `cap-bps`, with cloids derived from `cloid-index` (the count of committed
  flatten attempts, else the run's pass count) so a repeated pass never
  reuses one. Never consults the execution gate. Resolves to
  `{:cancelled :intents :outcomes :read :refused :error}`."
  [deps {:keys [run account dex cap-bps depth-window-bps now-ms cloid-index began-at-ms]}]
  (let [too-late (lateness-check deps began-at-ms)
        live ((:live! deps))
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
                         pass (or cloid-index (:flatten-passes run) 0)
                         closes (mapv #(assoc % :kind :flatten :mid-at-send (get-in snapshots [(:coin %) :mid])
                                              :cloid (orders/cloid (:id run) (:coin %) :flatten (:child-index %) pass))
                                      closes)]
                     (-> (if cancel
                           ((:send! deps) cancel {:expires-after (+ (now deps) action-deadline-ms)
                                                  :vault-address (:vault-address account)
                                                  :before-send! (fn [_] (js/Promise.resolve (nil? (too-late))))
                                                  :on-send-attempt! (fn [{:keys [nonce]}]
                                                                      ((:commit-attempt! deps)
                                                                       {:run-id (:id run) :kind :cancel :nonce nonce
                                                                        :oids (mapv :oid open-orders) :at-ms (now deps)}))})
                           (js/Promise.resolve {:delivery :not-sent}))
                         (.then (fn [cancel-result]
                                  (-> (if (seq closes)
                                        (send-intents! deps {:intents closes :asset-ids asset-ids :account account
                                                             :reduce-only? true :run-id (:id run) :kind :flatten
                                                             :too-late too-late})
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

(def ^:private incomplete-fills-text "the list of fills is not complete")

(defn fills-lost?
  "True for the error of a read that will never tell what the orders did,
  because the exchange no longer has their fills."
  [err]
  (true? (:fills-lost? (ex-data err))))

(defn- read-fill-rows!
  "Promise of every row of the account's fills from `start-ms` to `end-ms`. The
  exchange answers with the oldest ones, `settlement/fills-per-read` at most, so
  reading goes on from the time of the last one until an answer is not full.
  Rejects when the list cannot be read in full."
  [deps address {:keys [start-ms end-ms]}]
  (let [time-of #(number-of (field % :time))]
    (letfn [(read-from! [earlier from-ms]
              (-> (order-endpoints/request-user-fills-by-time! (:post-info! deps) address
                                                               {:start-ms from-ms :end-ms end-ms :aggregate? false}
                                                               (barrier deps [:fills from-ms end-ms]))
                  (.then (fn [rows]
                           (when-not (sequential? rows)
                             (throw (js/Error. "the answer is not a list of fills")))
                           (let [last-ms (transduce (keep time-of) max from-ms rows)]
                             (cond
                               (< (count rows) settlement/fills-per-read) (into earlier rows)
                               (= from-ms last-ms) (throw (js/Error. incomplete-fills-text))
                               :else (read-from! (into earlier (remove #(= last-ms (time-of %))) rows) last-ms)))))))]
      (read-from! [] start-ms))))

(defn read-fills!
  "Promise of the account's fills between `start-ms` and `end-ms`, newest
  last, as `{:coin :px :size :usd :side :time-ms :closed-pnl :fee :cloid}`."
  [deps {:keys [address dex] :as params}]
  (.then (read-fill-rows! deps address params)
         (fn [rows] (vec (sort-by :time-ms (map #(fill-of % dex) rows))))))

(defn- settled-by-fills!
  "Reads on to the present: when there are as many fills since the orders as the
  exchange keeps, the ones of the orders may be gone."
  [deps {:keys [address dex]} [window orders]]
  (.then (read-fill-rows! deps address (update window :end-ms max (now deps)))
         (fn [rows]
           (when (>= (count rows) settlement/fills-kept)
             (throw (ex-info incomplete-fills-text {:fills-lost? true})))
           (settlement/records orders (mapv #(fill-of % dex) rows)))))

(defn read-settled!
  "Promise of a record for each of the `unsettled` orders of the account at
  `address`, from its fills. Rejects when these cannot be read in full."
  [deps {:keys [unsettled] :as params}]
  (-> (js/Promise.all (into-array (map #(settled-by-fills! deps params %) (settlement/by-window unsettled))))
      (.then (fn [answers] (into [] cat (array-seq answers))))
      (.catch (fn [e]
                (throw (ex-info (str "It is not certain what the last orders did, their fills could not be read ("
                                     (error-text e) ")")
                                (or (ex-data e) {})))))))
