(ns hyperopen.websocket.acl.subscription-errors-surfaces-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-policy :as surface-policy]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.runtime.effect-adapters.websocket :as ws-adapters]
            [hyperopen.startup.collaborators :as startup-collaborators]
            [hyperopen.startup.runtime :as startup-runtime]
            [hyperopen.views.account-info.vm :as account-info-vm]
            [hyperopen.wallet.address-watcher :as address-watcher]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.subscription-errors :as subscription-errors]
            [hyperopen.websocket.user :as user-ws]
            [hyperopen.websocket.webdata2 :as webdata2]))

(def ^:private address
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private stream-status-gen
  (gen/elements [:live :n-a :delayed :rejected :idle]))

(def ^:private stream-spec-gen
  (gen/one-of [(gen/return nil)
               (gen/hash-map :subscribed? gen/boolean
                             :status stream-status-gen)]))

(defn- stream-entry
  [subscription {:keys [subscribed? status]}]
  [(model/subscription-key subscription)
   {:topic (:type subscription)
    :subscribed? subscribed?
    :status status
    :last-payload-at-ms 17000
    :descriptor subscription}])

(def ^:private base-clearinghouse-subscription
  {:type "clearinghouseState" :user address :dex ""})

(def ^:private named-clearinghouse-subscription
  {:type "clearinghouseState" :user address :dex "xyz"})

(def ^:private webdata2-subscription
  {:type "webData2" :user address})

(defn- health-with
  [specs]
  {:generated-at-ms 20000
   :transport {:state :connected :freshness :live}
   :streams (into {}
                  (keep (fn [[subscription spec]]
                          (when spec (stream-entry subscription spec))))
                  specs)})

(defn- usable-spec?
  [spec]
  (boolean (and spec
                (:subscribed? spec)
                (#{:live :n-a} (:status spec)))))

(deftest base-dex-topic-helpers-accept-empty-string-dex-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [base-spec stream-spec-gen
                               named-spec stream-spec-gen
                               webdata2-spec stream-spec-gen]
                  (let [state {:websocket {:health (health-with [[base-clearinghouse-subscription base-spec]
                                                                 [named-clearinghouse-subscription named-spec]
                                                                 [webdata2-subscription webdata2-spec]])}}]
                    (and (= (usable-spec? base-spec)
                            (boolean (surface-policy/topic-usable-for-address-and-dex?
                                      state "clearinghouseState" address "")))
                         (= (boolean (and base-spec (:subscribed? base-spec)))
                            (boolean (surface-policy/topic-subscribed-for-address-and-dex?
                                      state "clearinghouseState" address "")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest post-fill-refresh-skips-default-clearinghouse-rest-only-when-base-dex-stream-usable-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ws-first? gen/boolean
                               base-spec stream-spec-gen
                               named-spec stream-spec-gen
                               webdata2-spec stream-spec-gen]
                  (let [calls (atom [])
                        store (atom {:wallet {:address address}
                                     :websocket {:migration-flags {:order-fill-ws-first? ws-first?
                                                                   :auto-fallback-on-health-degrade? false}
                                                 :health (health-with [[base-clearinghouse-subscription base-spec]
                                                                       [named-clearinghouse-subscription named-spec]
                                                                       [webdata2-subscription webdata2-spec]])}})]
                    (surface-service/refresh-after-user-fill!
                     {:store store
                      :address address
                      :refresh-default-clearinghouse! (fn [_ requested-address _]
                                                        (swap! calls conj requested-address))})
                    (= (if (and ws-first? (usable-spec? base-spec)) [] [address])
                       @calls))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hex-address-gen
  (gen/fmap (fn [digits] (str "0x" (apply str digits)))
            (gen/vector (gen/elements (seq "0123456789abcdefABCDEF")) 40)))

(def ^:private visible-fetcher-keys
  [:fetch-spot-clearinghouse-state! :fetch-user-abstraction! :fetch-portfolio!
   :fetch-user-fees! :fetch-staking-delegator-summary! :fetch-borrow-lend-state!])

(deftest account-bootstrap-always-hydrates-default-clearinghouse-over-rest-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [requested-address (gen/one-of [(gen/return nil) hex-address-gen])
                               defer? gen/boolean
                               ws-first? gen/boolean
                               base-spec stream-spec-gen
                               present-fetchers (gen/set (gen/elements visible-fetcher-keys))]
                  (let [default-calls (atom [])
                        other-calls (atom [])
                        store (atom {:wallet {:address requested-address}
                                     :websocket {:migration-flags {:startup-bootstrap-ws-first? ws-first?
                                                                   :order-fill-ws-first? ws-first?}
                                                 :health (health-with [[(assoc base-clearinghouse-subscription
                                                                               :user requested-address)
                                                                        base-spec]])}})
                        deps (merge {:store store
                                     :address requested-address
                                     :defer-non-visible-account-surfaces? defer?
                                     :set-timeout-fn (fn [& _] nil)
                                     :log-fn (fn [& _] nil)
                                     :fetch-default-clearinghouse-state! (fn [& args]
                                                                           (swap! default-calls conj (vec args))
                                                                           nil)}
                                    (into {}
                                          (map (fn [k] [k (fn [& _] (swap! other-calls conj k) nil)]))
                                          present-fetchers))]
                    (surface-service/bootstrap-account-surfaces! deps)
                    (and (= (if requested-address
                              [[store requested-address {:priority :high}]]
                              [])
                            @default-calls)
                         (= (if requested-address present-fetchers #{})
                            (set @other-calls))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- position-of
  [coll item]
  (or (first (keep-indexed (fn [idx x] (when (= item x) idx)) coll)) -1))

(def ^:private startup-step-keys
  [:init-active-ctx! :init-candles! :init-orderbook! :init-trades! :init-user-ws! :init-webdata2!])

(deftest remote-stream-startup-installs-subscription-error-handler-exactly-once-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [active-asset (gen/elements [nil "BTC" "ETH" "xyz:TSLA"])
                               route (gen/elements ["/trade" "/portfolio" "/vaults"])
                               with-deferred? gen/boolean]
                  (let [calls (atom [])
                        record (fn [label] (fn [& _] (swap! calls conj label)))
                        deps (cond-> (merge (into {} (map (fn [k] [k (record k)])) startup-step-keys)
                                            {:store (atom {:active-asset active-asset :router {:path route}})
                                             :ws-url "wss://example.test/ws"
                                             :log-fn (fn [& _] nil)
                                             :init-connection! (record :init-connection!)
                                             :init-subscription-errors! (record :init-subscription-errors!)
                                             :dispatch! (fn [& _] nil)
                                             :install-address-handlers! (record :install-address-handlers!)
                                             :start-critical-bootstrap! (record :start-critical-bootstrap!)})
                               with-deferred? (assoc :schedule-deferred-bootstrap! (record :schedule-deferred-bootstrap!)))]
                    (startup-runtime/initialize-remote-data-streams! deps)
                    (and (= 1 (count (filter #{:init-subscription-errors!} @calls)))
                         (< (position-of @calls :init-connection!)
                            (position-of @calls :init-subscription-errors!)
                            (position-of @calls :install-address-handlers!))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest address-handler-install-starts-watcher-without-webdata2-subscriptions-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [sync-on-install? gen/boolean
                               handler-name (gen/elements ["startup-account-bootstrap-handler" "custom-handler"])]
                  (let [calls (atom [])
                        record (fn [label] (fn [& args] (swap! calls conj [label (vec args)]) nil))
                        store (atom {})]
                    (startup-runtime/install-address-handlers!
                     {:store store
                      :startup-runtime (atom {})
                      :bootstrap-account-data! (record :bootstrap-account-data!)
                      :stop-watching! (record :stop-watching!)
                      :start-watching! (record :start-watching!)
                      :remove-handler! (record :remove-handler!)
                      :add-handler! (record :add-handler!)
                      :sync-current-address! (record :sync-current-address!)
                      :init-with-webdata2! (record :init-with-webdata2!)
                      :subscribe-webdata2! (record :subscribe-webdata2!)
                      :unsubscribe-webdata2! (record :unsubscribe-webdata2!)
                      :create-user-handler (fn [_ _] {:kind :user-handler})
                      :subscribe-user! (record :subscribe-user!)
                      :unsubscribe-user! (record :unsubscribe-user!)
                      :address-handler-reify (fn [_ name] {:kind :address-handler :name name})
                      :sync-current-address-on-install? sync-on-install?
                      :address-handler-name handler-name})
                    (let [labels (mapv first @calls)]
                      (and (= [[:start-watching! [store]]] (filter #(= :start-watching! (first %)) @calls))
                           (< (position-of labels :stop-watching!)
                              (position-of labels :start-watching!))
                           (not-any? #{:init-with-webdata2! :subscribe-webdata2! :unsubscribe-webdata2!} labels)
                           (= 2 (count (filter #{:add-handler!} labels))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- synchronous-resolved
  [payload]
  (let [thenable #js {}]
    (set! (.-then thenable) (fn [on-success] (on-success payload) thenable))
    (set! (.-catch thenable) (fn [_] thenable))
    thenable))

(def ^:private wiring-overrides-gen
  (gen/fmap (fn [ks] (into {} (map (fn [k] [k (keyword "override" (name k))])) ks))
            (gen/set (gen/elements [:init-subscription-errors! :start-watching! :log-fn :stop-watching!]))))

(def ^:private default-wiring
  {:init-subscription-errors! subscription-errors/init!
   :start-watching! address-watcher/start-watching!
   :stop-watching! address-watcher/stop-watching!})

(deftest startup-default-clearinghouse-fetch-stores-base-book-for-current-account-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [active-address hex-address-gen
                               other-address hex-address-gen
                               current? gen/boolean
                               shout? gen/boolean
                               payload (gen/hash-map :marginSummary (gen/hash-map :accountValue gen/nat)
                                                     :assetPositions (gen/vector (gen/hash-map :coin (gen/elements ["BTC" "ETH"])
                                                                                              :szi gen/nat)
                                                                                 0 3))
                               opts (gen/elements [nil {} {:priority :high} {:priority :low}])]
                  (let [requested (cond-> (if current? active-address other-address)
                                    shout? str/upper-case)
                        requests (atom [])
                        prior-book {:marginSummary {:accountValue -1}}
                        store (atom {:wallet {:address active-address}
                                     :webdata2 {:clearinghouseState prior-book}
                                     :perp-dex-clearinghouse {"xyz" {:marginSummary {}}}})
                        before @store
                        deps (startup-collaborators/startup-base-deps
                              {:api {:request-clearinghouse-state! (fn [& args]
                                                                     (swap! requests conj (vec args))
                                                                     (synchronous-resolved payload))}})
                        fetch! (:fetch-default-clearinghouse-state! deps)
                        stores? (= (str/lower-case requested) (str/lower-case active-address))]
                    (if (nil? opts)
                      (fetch! store requested)
                      (fetch! store requested opts))
                    (and (= [[requested nil (or opts {})]] @requests)
                         (= (if stores?
                              (assoc-in before [:webdata2 :clearinghouseState] payload)
                              before)
                            @store)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- synchronous-rejected
  [err settled]
  (let [thenable #js {}]
    (set! (.-then thenable) (fn [_] thenable))
    (set! (.-catch thenable)
          (fn [on-error]
            (let [outcome (on-error err)]
              (reset! settled outcome)
              (when (instance? js/Promise outcome)
                (.catch outcome (fn [_] nil))))
            thenable))
    thenable))

(deftest startup-default-clearinghouse-fetch-records-error-only-for-current-account-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [active-address hex-address-gen
                               other-address hex-address-gen
                               current? gen/boolean
                               shout? gen/boolean
                               message (gen/fmap #(str "clearinghouse request failed " %) gen/nat)]
                  (let [requested (cond-> (if current? active-address other-address)
                                    shout? str/upper-case)
                        settled (atom ::never-handled)
                        store (atom {:wallet {:address active-address}
                                     :webdata2 {:clearinghouseState {:marginSummary {:accountValue -1}}}
                                     :perp-dex-clearinghouse {"xyz" {:marginSummary {}}}})
                        before @store
                        deps (startup-collaborators/startup-base-deps
                              {:api {:request-clearinghouse-state! (fn [& _]
                                                                     (synchronous-rejected {:message message} settled))}})
                        stores? (= (str/lower-case requested) (str/lower-case active-address))]
                    ((:fetch-default-clearinghouse-state! deps) store requested)
                    (and (instance? js/Promise @settled)
                         (= before (dissoc @store
                                           :perp-dex-clearinghouse-error
                                           :perp-dex-clearinghouse-error-category))
                         (= (when stores? message)
                            (:perp-dex-clearinghouse-error @store))
                         (= stores? (contains? @store :perp-dex-clearinghouse-error-category))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest startup-collaborators-prefer-overrides-else-wire-subscription-errors-and-watcher-without-webdata2-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [overrides wiring-overrides-gen]
                  (let [deps (startup-collaborators/startup-base-deps overrides)]
                    (and (every? (fn [[k default-fn]]
                                   (identical? (get overrides k default-fn) (get deps k)))
                                 default-wiring)
                         (fn? (:fetch-default-clearinghouse-state! deps))
                         (not-any? #(contains? deps %)
                                   [:init-with-webdata2! :subscribe-webdata2! :unsubscribe-webdata2!])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-disconnect-unsubscribes-user-streams-without-webdata2-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [disconnected-address (gen/one-of [(gen/return nil) hex-address-gen])
                               bootstrapped-address (gen/one-of [(gen/return nil) hex-address-gen])
                               via-effect-adapter? gen/boolean]
                  (let [calls (atom [])
                        record (fn [label] (fn [& args] (swap! calls conj (into [label] args)) nil))
                        store (atom {:wallet {:address disconnected-address}
                                     :webdata2 {:clearinghouseState {:marginSummary {}}}})
                        runtime (atom {:startup {:bootstrapped-address bootstrapped-address}})]
                    (with-redefs [user-ws/unsubscribe-user! (record :user)
                                  ws-adapters/unsubscribe-webdata2 (record :webdata2)
                                  webdata2/unsubscribe-webdata2! (record :webdata2)]
                      (if via-effect-adapter?
                        (effect-adapters/clear-disconnected-account-lifecycle runtime nil store disconnected-address)
                        (startup-runtime/clear-disconnected-account-state!
                         {:runtime runtime
                          :store store
                          :address disconnected-address
                          :unsubscribe-user! (record :user)
                          :unsubscribe-webdata2! (record :webdata2)})))
                    (and (= (if disconnected-address [[:user disconnected-address]] [])
                            @calls)
                         (nil? (get-in @runtime [:startup :bootstrapped-address]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-positions-freshness-cue-tracks-base-dex-clearinghouse-stream-property-test
  (let [live-spec-gen (gen/hash-map :subscribed? (gen/return true)
                                    :status (gen/elements [:live :n-a :delayed]))
        result (tc/quick-check
                100
                (prop/for-all [base-spec live-spec-gen
                               named-spec stream-spec-gen
                               webdata2-spec stream-spec-gen]
                  (account-info-vm/reset-account-info-vm-cache!)
                  (let [state {:account-info {:selected-tab :open-orders}
                               :webdata2 {}
                               :orders {:open-orders []
                                        :open-orders-snapshot []
                                        :open-orders-snapshot-by-dex {}
                                        :order-history []}
                               :spot {:meta nil :clearinghouse-state nil}
                               :perp-dex-clearinghouse {}
                               :websocket-ui {:show-surface-freshness-cues? true}
                               :wallet {:address address}
                               :websocket {:health (health-with [[base-clearinghouse-subscription base-spec]
                                                                 [named-clearinghouse-subscription named-spec]
                                                                 [webdata2-subscription webdata2-spec]])}}
                        cue (get-in (account-info-vm/account-info-vm state) [:freshness-cues :positions])]
                    (and (= "clearinghouseState" (:topic cue))
                         (= (model/subscription-key base-clearinghouse-subscription)
                            (:stream-key cue))
                         (= (:status base-spec) (:status cue))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
