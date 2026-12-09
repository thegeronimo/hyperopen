(ns hyperopen.account.surface-service-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-policy :as surface-policy]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.api.default :as api]
            [hyperopen.api.market-metadata.facade :as market-metadata]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.state :as runtime-state]
            [hyperopen.websocket.migration-flags :as migration-flags]
            [hyperopen.websocket.user-runtime.handlers :as handlers]
            [hyperopen.websocket.user-runtime.refresh :as refresh-runtime]
            [hyperopen.websocket.user-runtime.subscriptions :as subscriptions-runtime]))

(def ^:private address
  "0x1111111111111111111111111111111111111111")

(defn- settled
  [value]
  (let [after-then #js {:catch (fn [_] nil)}]
    #js {:then (fn [on-value]
                 (on-value value)
                 after-then)}))

(defn- expected-dex-names
  [raw-names]
  (reduce (fn [names entry]
            (let [trimmed (when (string? entry) (str/trim entry))]
              (if (or (str/blank? trimmed)
                      (some #{trimmed} names))
                names
                (conj names trimmed))))
          []
          raw-names))

(def ^:private dex-name-pool
  ["xyz" "flx" "vault" "dex-c" "dex-d"])

(def ^:private padding-gen
  (gen/elements ["" "" " " "  " "\t"]))

(def ^:private raw-dex-entry-gen
  (gen/frequency
   [[5 (gen/let [name (gen/elements dex-name-pool)
                 left padding-gen
                 right padding-gen]
         (str left name right))]
    [2 (gen/elements [nil "" " " "\t " "   "])]]))

(def ^:private raw-dex-names-gen
  (gen/vector raw-dex-entry-gen 0 8))

(def ^:private payload-shape-gen
  (gen/elements [:vector :list :dex-names-map :perp-dexs-map]))

(defn- wrap-dex-names
  [shape raw-names]
  (case shape
    :vector (vec raw-names)
    :list (apply list raw-names)
    :dex-names-map {:dex-names (vec raw-names)
                    :fee-config-by-name {"xyz" {:taker-bps 5}}}
    :perp-dexs-map {:perp-dexs (vec raw-names)}))

(def ^:private scalar-dex-payload-gen
  (gen/one-of [(gen/elements [nil true false 0 7 -3 2.5 :xyz :dex-c])
               (gen/elements ["xyz" "flx" "dex-c" " vault "])
               gen/small-integer
               gen/keyword]))

(def ^:private stage-b-payload-gen
  (gen/frequency
   [[4 (gen/let [raw-names raw-dex-names-gen
                 shape payload-shape-gen]
         [(wrap-dex-names shape raw-names) (expected-dex-names raw-names)])]
    [1 (gen/fmap (fn [payload] [payload []]) scalar-dex-payload-gen)]]))

(def ^:private transport-gen
  (gen/frequency
   [[3 (gen/return {:state :connected :freshness :live})]
    [1 (gen/let [state (gen/elements [:connected :reconnecting :disconnected])
                 freshness (gen/elements [:live :stale])]
         {:state state :freshness freshness})]]))

(def ^:private stream-status-gen
  (gen/elements [:live :n-a :idle :delayed]))

(defn- open-orders-stream-entry
  [status subscribed?]
  {["openOrders" nil address nil nil]
   {:topic "openOrders"
    :status status
    :subscribed? subscribed?
    :descriptor {:type "openOrders" :user address}}})

(defn- clearinghouse-stream-entry
  [dex status]
  {["clearinghouseState" nil address dex nil]
   {:topic "clearinghouseState"
    :status status
    :subscribed? true
    :descriptor {:type "clearinghouseState" :user address :dex dex}}})

(def ^:private post-event-state-gen
  (gen/let [ws-first? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
            transport transport-gen
            open-orders-stream? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            open-orders-status stream-status-gen
            open-orders-subscribed? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            dex-streams (gen/vector (gen/tuple (gen/elements (cons "" dex-name-pool))
                                               stream-status-gen)
                                    0 4)
            snapshot-dexes (gen/vector (gen/elements dex-name-pool) 0 3)]
    {:wallet {:address address}
     :router {:path "/trade"}
     :perp-dex-clearinghouse (zipmap snapshot-dexes (repeat {:account-value "1"}))
     :websocket {:migration-flags {:order-fill-ws-first? ws-first?}
                 :health {:transport transport
                          :streams (apply merge
                                          (if open-orders-stream?
                                            (open-orders-stream-entry open-orders-status
                                                                      open-orders-subscribed?)
                                            {})
                                          (map (fn [[dex status]]
                                                 (clearinghouse-stream-entry dex status))
                                               dex-streams))}}}))

(defn- open-orders-stream-live?
  [state]
  (boolean
   (and (migration-flags/order-fill-ws-first-enabled? state)
        (surface-policy/topic-usable-for-address? state "openOrders" address))))

(defn- immediate-timeout-recorder
  [delays]
  (fn [callback delay-ms]
    (swap! delays conj delay-ms)
    (callback)
    :timeout-id))

(defn- run-stage-b
  [dexs stagger-ms ws-first?]
  (let [store (atom {:wallet {:address address}
                     :websocket {:migration-flags {:startup-bootstrap-ws-first? ws-first?}}})
        open-orders-fetches (atom [])
        clearinghouse-fetches (atom [])
        syncs (atom [])
        delays (atom [])]
    (surface-service/stage-b-account-bootstrap!
     {:store store
      :address address
      :dexs dexs
      :per-dex-stagger-ms stagger-ms
      :sync-perp-dex-clearinghouse-subscriptions! (fn [sync-address names]
                                                    (swap! syncs conj [sync-address names]))
      :fetch-frontend-open-orders! (fn [_ fetch-address opts]
                                     (swap! open-orders-fetches conj [fetch-address opts]))
      :fetch-clearinghouse-state! (fn [_ fetch-address dex opts]
                                    (swap! clearinghouse-fetches conj [fetch-address dex opts]))
      :set-timeout-fn (immediate-timeout-recorder delays)})
    {:open-orders @open-orders-fetches
     :clearinghouse @clearinghouse-fetches
     :syncs @syncs
     :delays @delays}))

(deftest stage-b-schedules-one-staggered-low-priority-fetch-per-distinct-dex-and-none-for-scalar-payloads-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[payload names] stage-b-payload-gen
                               stagger-ms (gen/one-of [(gen/return nil) (gen/choose -20 80)])
                               ws-first? gen/boolean]
                  (let [stagger* (max 0 (or stagger-ms 0))
                        observed (run-stage-b payload stagger-ms ws-first?)]
                    (and (= (mapv (fn [dex] [address {:dex dex :priority :low}]) names)
                            (:open-orders observed))
                         (= (mapv (fn [dex] [address dex {:priority :low}]) names)
                            (:clearinghouse observed))
                         (= (mapv (fn [idx] (* stagger* (inc idx))) (range (count names)))
                            (:delays observed))
                         (= [[address names]] (:syncs observed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-account-bootstrap
  [dexs inject-stage-b?]
  (let [store (atom {:wallet {:address address}
                     :websocket {:migration-flags {:startup-bootstrap-ws-first? false}}})
        stage-b-calls (atom [])
        dex-open-orders-fetches (atom [])]
    (surface-service/bootstrap-account-surfaces!
     (cond-> {:store store
              :address address
              :ensure-perp-dexs! (fn [_ _] (settled dexs))
              :per-dex-stagger-ms 5
              :fetch-frontend-open-orders! (fn [_ fetch-address opts]
                                             (when (contains? opts :dex)
                                               (swap! dex-open-orders-fetches conj
                                                      [fetch-address (:dex opts)])))
              :set-timeout-fn (immediate-timeout-recorder (atom []))}
       inject-stage-b?
       (assoc :stage-b-account-bootstrap! (fn [stage-b-address names]
                                            (swap! stage-b-calls conj [stage-b-address names])))))
    {:stage-b-calls @stage-b-calls
     :dex-open-orders-fetches @dex-open-orders-fetches}))

(deftest account-bootstrap-hands-stage-b-normalized-dex-names-and-nothing-for-scalar-payloads-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[payload names] stage-b-payload-gen]
                  (let [injected (run-account-bootstrap payload true)
                        default (run-account-bootstrap payload false)]
                    (and (= [[address names]] (:stage-b-calls injected))
                         (vector? (second (first (:stage-b-calls injected))))
                         (= (mapv (fn [dex] [address dex]) names)
                            (:dex-open-orders-fetches default))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-post-event-refresh
  [refresh-fn state dexs extra-deps]
  (let [store (atom state)
        open-orders-refreshes (atom [])]
    (refresh-fn
     (merge {:store store
             :address address
             :ensure-perp-dexs! (fn [_ _] (settled dexs))
             :sync-perp-dex-clearinghouse-subscriptions! (fn [& _] nil)
             :refresh-open-orders! (fn [_ refresh-address dex opts]
                                     (swap! open-orders-refreshes conj [refresh-address dex opts]))
             :refresh-default-clearinghouse! (fn [& _] nil)
             :refresh-spot-clearinghouse! (fn [& _] nil)
             :refresh-perp-dex-clearinghouse! (fn [& _] nil)}
            extra-deps))
    (let [calls @open-orders-refreshes]
      {:base (filterv (fn [[_ dex _]] (nil? dex)) calls)
       :dex (filterv (fn [[_ dex _]] (some? dex)) calls)})))

(deftest generated-post-event-states-include-a-live-open-orders-stream-test
  (let [states (gen/sample post-event-state-gen 300)]
    (is (some open-orders-stream-live? states))
    (is (some (complement open-orders-stream-live?) states))))

(deftest order-mutation-refreshes-open-orders-for-every-dex-whatever-the-stream-state-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [state post-event-state-gen
                               raw-names raw-dex-names-gen
                               shape payload-shape-gen
                               refresh-spot? gen/boolean]
                  (let [names (expected-dex-names raw-names)
                        live? (open-orders-stream-live? state)
                        observed (run-post-event-refresh
                                  surface-service/refresh-after-order-mutation!
                                  state
                                  (wrap-dex-names shape raw-names)
                                  {:refresh-spot? refresh-spot?})]
                    (and (= (mapv (fn [dex] [address dex {:priority :low :force-refresh? true}])
                                  names)
                            (:dex observed))
                         (= (if live?
                              []
                              [[address nil {:priority :high :force-refresh? true}]])
                            (:base observed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest user-fill-always-refreshes-base-open-orders-unless-explicitly-deferred-to-a-live-stream-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [state post-event-state-gen
                               raw-names raw-dex-names-gen
                               shape payload-shape-gen
                               force-flag (gen/elements [:unset true false])]
                  (let [names (expected-dex-names raw-names)
                        live? (open-orders-stream-live? state)
                        observed (run-post-event-refresh
                                  surface-service/refresh-after-user-fill!
                                  state
                                  (wrap-dex-names shape raw-names)
                                  (if (= :unset force-flag)
                                    {}
                                    {:force-base-open-orders-refresh? force-flag}))
                        base-expected? (or (not (false? force-flag)) (not live?))]
                    (and (= (if base-expected?
                              [[address nil {:priority :high :force-refresh? false}]]
                              [])
                            (:base observed))
                         (= (if live?
                              []
                              (mapv (fn [dex] [address dex {:priority :low :force-refresh? false}])
                                    names))
                            (:dex observed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private open-order-gen
  (gen/let [coin (gen/elements ["BTC" "ETH" "SOL" "HYPE"])
            oid (gen/choose 1 500)]
    {:coin coin :oid oid}))

(deftest base-open-orders-refresh-replaces-rendered-open-orders-with-the-fresh-snapshot-property-test
  (let [refresh-open-orders-snapshot! @#'refresh-runtime/refresh-open-orders-snapshot!
        result (tc/quick-check
                150
                (prop/for-all [stale-rows (gen/vector open-order-gen 0 4)
                               fresh-rows (gen/vector open-order-gen 0 4)
                               dex (gen/elements [nil "" "xyz" "flx"])]
                  (let [store (atom {:wallet {:address address}
                                     :orders {:open-orders stale-rows
                                              :open-orders-snapshot stale-rows}})]
                    (with-redefs [api/request-frontend-open-orders! (fn
                                                                      ([_] (settled fresh-rows))
                                                                      ([_ _] (settled fresh-rows)))]
                      (refresh-open-orders-snapshot! store address dex {:priority :high}))
                    (let [orders (:orders @store)]
                      (if (or (nil? dex) (= "" dex))
                        (and (= fresh-rows (:open-orders-snapshot orders))
                             (= fresh-rows (:open-orders orders)))
                        (and (= fresh-rows (get-in orders [:open-orders-snapshot-by-dex dex]))
                             (= stale-rows (:open-orders orders))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- base-open-orders-requests-after
  [state trigger!]
  (let [store (atom state)
        pending (atom [])
        requests (atom [])]
    (with-redefs [runtime-state/runtime (atom (runtime-state/default-runtime-state))
                  platform/set-timeout! (fn [callback _] (swap! pending conj callback) :timeout-id)
                  platform/clear-timeout! (fn [_] nil)
                  platform/now-ms (fn [] 1000000)
                  api/request-frontend-open-orders! (fn
                                                      ([request-address]
                                                       (swap! requests conj [request-address {}])
                                                       (settled []))
                                                      ([request-address opts]
                                                       (swap! requests conj [request-address opts])
                                                       (settled [])))
                  api/request-clearinghouse-state! (fn
                                                     ([_ _] (settled nil))
                                                     ([_ _ _] (settled nil)))
                  api/request-spot-clearinghouse-state! (fn
                                                          ([_] (settled nil))
                                                          ([_ _] (settled nil)))
                  market-metadata/ensure-and-apply-perp-dex-metadata! (fn [& _] (settled []))
                  subscriptions-runtime/sync-perp-dex-clearinghouse-subscriptions! (fn [& _] nil)]
      (trigger! store)
      (doseq [callback @pending]
        (callback)))
    (filterv (fn [[_ opts]] (not (contains? opts :dex))) @requests)))

(def ^:private ledger-row-gen
  (gen/let [time-ms (gen/choose 1 100000)
            amount (gen/choose 1 1000)]
    {:time time-ms
     :hash (str "0x" time-ms)
     :delta {:type "deposit" :usdc (str amount)}}))

(deftest ledger-update-defers-base-open-orders-to-a-live-stream-while-fills-force-a-refresh-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [state post-event-state-gen
                               rows (gen/vector ledger-row-gen 1 3)]
                  (let [live? (open-orders-stream-live? state)
                        ledger-requests (base-open-orders-requests-after
                                         state
                                         (fn [store]
                                           ((handlers/user-ledger-handler store)
                                            {:channel "userNonFundingLedgerUpdates"
                                             :data {:user address
                                                    :isSnapshot false
                                                    :nonFundingLedgerUpdates rows}})))
                        fill-requests (base-open-orders-requests-after
                                       state
                                       refresh-runtime/schedule-account-surface-refresh-after-fill!)]
                    (and (= (if live? 0 1) (count ledger-requests))
                         (= 1 (count fill-requests))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
