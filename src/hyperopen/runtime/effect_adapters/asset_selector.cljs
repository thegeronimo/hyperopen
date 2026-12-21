(ns hyperopen.runtime.effect-adapters.asset-selector
  (:require [hyperopen.api.default :as api]
            [hyperopen.asset-selector.active-market-cache :as active-market-cache]
            [hyperopen.asset-selector.actions :as asset-actions]
            [hyperopen.asset-selector.icon-status-runtime :as icon-status-runtime]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.asset-selector.markets-cache :as markets-cache]
            [hyperopen.asset-selector.query :as asset-selector-query]
            [hyperopen.asset-selector.outcome-subscriptions :as outcome-subscriptions]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.websocket :as websocket-adapters]
            [hyperopen.websocket.active-asset-ctx :as active-ctx]
            [hyperopen.websocket.outcome-bbo :as outcome-bbo]
            [hyperopen.websocket.subscriptions-runtime :as subscriptions-runtime]))

(defn flush-queued-asset-icon-statuses!
  [{:keys [runtime store save-many!]}]
  (icon-status-runtime/flush-queued-asset-icon-statuses!
   {:store store
    :runtime runtime
    :apply-asset-icon-status-updates-fn asset-actions/apply-asset-icon-status-updates
    :save-many! save-many!}))

(defn queue-asset-icon-status!
  [{:keys [runtime store payload schedule-animation-frame! flush-queued-asset-icon-statuses!]}]
  (icon-status-runtime/queue-asset-icon-status!
   {:store store
    :runtime runtime
    :payload payload
    :schedule-animation-frame! schedule-animation-frame!
    :flush-queued-asset-icon-statuses! flush-queued-asset-icon-statuses!}))

(defn persist-asset-selector-markets-cache!
  ([markets]
   (persist-asset-selector-markets-cache! markets {}))
  ([markets state]
   (markets-cache/persist-asset-selector-markets-cache! markets state)))

(defn- load-asset-selector-markets-cache []
  (markets-cache/load-asset-selector-markets-cache))

(defn restore-asset-selector-markets-cache!
  [{:keys [store load-cache-fn resolve-market-by-coin-fn]
    :or {load-cache-fn load-asset-selector-markets-cache
         resolve-market-by-coin-fn markets/resolve-or-infer-market-by-coin}}]
  (markets-cache/restore-asset-selector-markets-cache!
   store
   {:load-cache-fn load-cache-fn
    :resolve-market-by-coin-fn resolve-market-by-coin-fn}))

(def ^:private fallback-active-asset
  "BTC")

(defn correct-unresolved-active-asset!
  "After a full catalog load, re-select a real market when the active asset is
   not a venue coin: a bare spot-token name becomes its pair (\"KHYPE\" ->
   \"@336\"), and a coin no market matches (a stale ?market= or stored asset)
   falls back to BTC. Such coins reach the store when a spot balance row is
   clicked, or a route or stored asset restored, before the full catalog
   loaded; left alone, their l2Book subscription makes Hyperliquid close the
   websocket on every reconnect. Returns the corrected coin, or nil."
  [store dispatch!]
  (let [state @store
        market-by-key (get-in state [:asset-selector :market-by-key])
        coin (:active-asset state)]
    (when (= :full (get-in state [:asset-selector :phase]))
      (when-let [coin* (or (:coin (markets/bare-spot-token-market market-by-key coin))
                           (when (markets/unknown-market-coin? market-by-key coin)
                             fallback-active-asset))]
        (dispatch! store nil [[:actions/select-asset coin*]])
        coin*))))

(defn- active-market-display-normalize-deps []
  {:normalize-display-text markets-cache/normalize-display-text
   :normalize-market-type markets-cache/normalize-market-type
   :parse-max-leverage markets-cache/parse-max-leverage
   :parse-market-index markets-cache/parse-market-index})

(defn persist-active-market-display!
  [market]
  (active-market-cache/persist-active-market-display!
   market
   (active-market-display-normalize-deps)))

(defn load-active-market-display
  [active-asset]
  (active-market-cache/load-active-market-display
   active-asset
   (active-market-display-normalize-deps)))

(def ^:private asset-selector-active-ctx-owner
  :asset-selector)

(defonce ^:private selector-deadline
  (atom nil))

(defonce ^:private outcome-meta-refresh
  (atom {:generation 0}))

(def ^:private outcome-meta-refresh-cooldown-ms
  30000)

(def ^:private max-timeout-ms
  2147483647)

(declare sync-asset-selector-active-ctx-subscriptions)

(defn- selector-open?
  [state]
  (= :asset-selector (get-in state [:asset-selector :visible-dropdown])))

(defn- outcome-fingerprint
  [markets]
  (mapv (fn [market]
          [(:key market)
           (:coin market)
           (:outcome-clock market)
           (:clock market)
           (mapv #(select-keys % [:outcome-id :outcome-template :outcome-clock :clock])
                 (:question-options market))])
        markets))

(defn- refresh-current?
  [store generation fingerprint catalog-loaded-at-ms]
  (let [refresh @outcome-meta-refresh]
    (and (= catalog-loaded-at-ms (get-in @store [:asset-selector :loaded-at-ms]))
         (= generation (:generation refresh))
         (identical? store (:store refresh))
         (= fingerprint (:fingerprint refresh)))))

(defn- outcome-id
  [entry]
  (let [value (or (:outcome entry) (:outcomeId entry))
        parsed (cond
                 (number? value) value
                 (string? value) (js/parseInt value 10)
                 :else js/NaN)]
    (when (and (number? parsed) (not (js/isNaN parsed)))
      (js/Math.floor parsed))))

(defn- valid-outcome-coins
  [meta]
  (when (sequential? (:outcomes meta))
    (into #{}
          (mapcat (fn [entry]
                    (when-let [id (outcome-id entry)]
                      (map #(markets/outcome-coin id %)
                           (range (max 2 (count (:sideSpecs entry))))))))
          (:outcomes meta))))

(defn- revalidate-expired-outcomes!
  [store state now-ms]
  (let [catalog-loaded-at-ms (get-in state [:asset-selector :loaded-at-ms])]
    (if-not (selector-open? state)
      (swap! outcome-meta-refresh
             (fn [refresh]
               (if (and (identical? store (:store refresh))
                        (= catalog-loaded-at-ms (:catalog-loaded-at-ms refresh)))
                 refresh
                 {:generation (inc (or (:generation refresh) 0))})))
      (let [expired (asset-selector-query/expired-outcome-subscription-markets state now-ms)
            fingerprint (outcome-fingerprint expired)
            request (volatile! nil)]
        (if-not (seq expired)
          (swap! outcome-meta-refresh
                 (fn [refresh]
                   (update refresh :generation (fnil inc 0))))
          (swap! outcome-meta-refresh
                 (fn [refresh]
                   (if (and (identical? store (:store refresh))
                            (= catalog-loaded-at-ms (:catalog-loaded-at-ms refresh))
                            (= fingerprint (:fingerprint refresh))
                            (< now-ms (or (:cooldown-until-ms refresh) 0)))
                     refresh
                     (let [generation (inc (or (:generation refresh) 0))]
                       (vreset! request {:generation generation
                                         :fingerprint fingerprint})
                       {:store store
                        :fingerprint fingerprint
                        :generation generation
                        :catalog-loaded-at-ms catalog-loaded-at-ms
                        :cooldown-until-ms (+ now-ms outcome-meta-refresh-cooldown-ms)})))))
        (when-let [{:keys [generation fingerprint]} @request]
          (let [active? #(refresh-current? store generation fingerprint catalog-loaded-at-ms)
                opts {:priority :low
                      :dedupe-key :outcome-meta
                      :cache-key :outcome-meta
                      :force-refresh? true
                      :replace-response-cache-on-force? true
                      :active?-fn active?}]
            (-> (api/request-outcome-meta! opts)
                (.then (fn [meta]
                         (when-let [validated-coins (valid-outcome-coins meta)]
                           (when (active?)
                             (swap! outcome-meta-refresh
                                    (fn [refresh]
                                      (if (and (= generation (:generation refresh))
                                               (= fingerprint (:fingerprint refresh))
                                               (= catalog-loaded-at-ms
                                                  (get-in @store [:asset-selector :loaded-at-ms])))
                                        (assoc refresh :validated-coins validated-coins
                                                       :catalog-loaded-at-ms catalog-loaded-at-ms)
                                        refresh)))
                             (when (selector-open? @store)
                               (sync-asset-selector-active-ctx-subscriptions nil store))))))
                (.catch (fn [_] nil)))))))))

(defn- active-outcome-subscription-deadline-ms
  [state now-ms]
  (let [market (:active-market state)
        coin (:active-asset state)]
    (when (= :outcome (:market-type market))
      (let [deadlines (keep #(outcome-subscriptions/outcome-coin-subscription-deadline-ms
                              market % now-ms)
                            (subscriptions-runtime/active-market-subscription-coins market coin))]
        (when (seq deadlines) (apply min deadlines))))))

(defn- sync-selector-deadline!
  [store state now-ms]
  (let [deadlines (keep identity
                        [(when (selector-open? state)
                           (asset-selector-query/next-outcome-subscription-deadline-ms state now-ms))
                         (active-outcome-subscription-deadline-ms state now-ms)])
        deadline-ms (when (seq deadlines) (apply min deadlines))
        current @selector-deadline]
    (when (or (not (identical? store (:store current)))
              (not= deadline-ms (:at-ms current)))
      (when-let [timer (:timer current)]
        (platform/clear-timeout! timer))
      (if deadline-ms
        (let [timer (platform/set-timeout!
                     #(do
                        (reset! selector-deadline nil)
                        (sync-asset-selector-active-ctx-subscriptions nil store))
                     (min max-timeout-ms (max 0 (- deadline-ms now-ms))))]
          (reset! selector-deadline {:store store :at-ms deadline-ms :timer timer}))
        (reset! selector-deadline nil)))))

(defn- eligible-coins
  [store state coins now-ms]
  (let [market-by-key (get-in state [:asset-selector :market-by-key] {})]
    (into (empty coins)
          (filter (fn [coin]
                    (if-not (and (string? coin) (.startsWith coin "#"))
                      true
                      (let [refresh @outcome-meta-refresh
                            current-catalog? (= (:catalog-loaded-at-ms refresh)
                                                (get-in state [:asset-selector :loaded-at-ms]))
                            validated? (or (not (identical? store (:store refresh)))
                                           (not current-catalog?)
                                           (not (contains? refresh :validated-coins))
                                           (contains? (:validated-coins refresh) coin))]
                        (and validated?
                             (outcome-subscriptions/outcome-coin-subscription-eligible?
                              (markets/resolve-or-infer-market-by-coin market-by-key coin)
                              coin
                              now-ms)))))
          coins))))

(defn sync-asset-selector-active-ctx-subscriptions
  "Live market subscriptions of what the selector and the outcome ticket
   show: `activeAssetCtx` per visible selector row, and `bbo` (top of book) per
   outcome contract on screen — the open event's answers and the visible list
   rows, capped (`query/outcome-top-of-book-coins`). Rows that leave the
   screen, or a closed selector, drop their subscriptions here. A new `bbo`
   coin with no top of book yet is seeded once from a REST l2Book snapshot
   (the venue only pushes `bbo` on change), and quotes landing re-run this
   sync (the answers a row shows follow their quotes)."
  [_ store]
  (let [state @store
        now-ms (platform/now-ms)
        paused? (true? (get-in state [:asset-selector :live-market-subscriptions-paused?]))
        desired-coins (if paused?
                        (active-ctx/get-subscribed-coins-by-owner asset-selector-active-ctx-owner)
                        (asset-selector-query/selector-visible-market-coins state))
        desired-bbo-coins (if paused?
                            (outcome-bbo/get-subscribed-coins)
                            (asset-selector-query/outcome-top-of-book-coins state))
        desired-coins* (eligible-coins store state desired-coins now-ms)
        desired-bbo-coins* (eligible-coins store state desired-bbo-coins now-ms)]
    (websocket-adapters/unsubscribe-expired-active-outcome-market-side-streams! store)
    (active-ctx/sync-owner-subscriptions! asset-selector-active-ctx-owner desired-coins*)
    (outcome-bbo/register-hooks! {:request-snapshot! api/request-l2-book-snapshot!
                                  :resync! #(sync-asset-selector-active-ctx-subscriptions nil store)})
    (outcome-bbo/sync-subscriptions! desired-bbo-coins* state)
    (sync-selector-deadline! store state now-ms)
    (revalidate-expired-outcomes! store state now-ms)))
