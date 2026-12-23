(ns hyperopen.startup.visible-account-surfaces-test
  (:require [cljs.test :refer-macros [async deftest is testing use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.context :as account-context]
            [hyperopen.platform :as platform]
            [hyperopen.startup.runtime :as startup-runtime]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.wallet.address-watcher :as watcher]
            [hyperopen.websocket.user-runtime.subscriptions :as user-subscriptions]))

(def ^:private address-a
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private address-b
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(defn- reset-watcher-state! []
  (reset! @#'hyperopen.wallet.address-watcher/address-watcher-state
          {:handlers []
           :current-address nil
           :watching? false
           :pending-subscription nil
           :ws-connected? false
           :ws-connected-before? false}))

(use-fixtures
  :each
  {:before reset-watcher-state!
   :after reset-watcher-state!})

(def ^:private surface-by-request
  {:fetch-portfolio! :portfolio
   :fetch-spot-clearinghouse-state! :spot
   :fetch-default-clearinghouse-state! :clearinghouse
   :fetch-user-vault-equities! :vault-equities
   :fetch-user-abstraction! :abstraction
   :fetch-borrow-lend-state! :lending
   :fetch-user-fees! :fees
   :fetch-staking-delegator-summary! :staking})

(def ^:private portfolio-page-order
  [:portfolio :spot :clearinghouse :abstraction :vault-equities :lending :fees :staking])

(def ^:private other-page-order
  [:spot :clearinghouse :abstraction :portfolio :fees :vault-equities :staking :lending])

(defn- shown-account
  [{:keys [store]}]
  (account-context/effective-account-address @store))

(defn- start-app!
  "The real address watcher and startup functions. Requests are recorded;
   `respond` returns what each one gives back; the scheduled repeats wait in
   `:repeats` as `[surface failures ask-again!]`. `saved-subaccounts` are the
   ones the browser remembers, by wallet. `dispatch!` gets what the page asks
   for itself."
  [{:keys [address path tab respond set-timeout-fn saved-subaccounts account-context dispatch!]
    :or {path "/portfolio"
         tab :performance-metrics
         respond (constantly nil)}}]
  (let [store (atom {:wallet {:address address}
                     :account-context account-context
                     :router {:path path}
                     :portfolio-ui {:account-info-tab tab}})
        requests (atom [])
        repeats (atom [])
        storage (update-keys saved-subaccounts subaccounts-actions/selected-subaccount-storage-key)
        deps (merge {:store store
                     :dispatch! dispatch!
                     :local-storage-get #(get storage %)
                     :startup-runtime (atom (startup-runtime/default-startup-runtime-state))
                     :log-fn (fn [& _] nil)
                     :start-watching! watcher/start-watching!
                     :stop-watching! watcher/stop-watching!
                     :add-handler! watcher/add-handler!
                     :remove-handler! watcher/remove-handler!
                     :sync-current-address! watcher/sync-current-address!
                     :create-user-handler (fn [& _]
                                            (user-subscriptions/create-user-handler
                                             (fn [_] nil) (fn [_] nil)))
                     :schedule-surface-retry! (fn [& repeat] (swap! repeats conj (vec repeat)))
                     :cancel-surface-retries! #(reset! repeats [])
                     :fetch-historical-orders! (fn [& _]
                                                 (swap! requests conj [:order-history
                                                                       (account-context/effective-account-address @store)])
                                                 nil)}
                    (into {}
                          (map (fn [[request surface]]
                                 [request (fn [_store requested & _]
                                            (swap! requests conj [surface requested])
                                            (respond surface requested))]))
                          surface-by-request))
        with-address #(assoc deps :address %)]
    (startup-runtime/install-address-handlers!
     (assoc deps
            :bootstrap-account-data! #(startup-runtime/bootstrap-account-data!
                                       (cond-> (with-address %)
                                         set-timeout-fn (assoc :set-timeout-fn set-timeout-fn)))
            :start-visible-account-surfaces! #(startup-runtime/start-visible-account-surfaces! (with-address %))))
    {:store store
     :deps deps
     :requests requests
     :repeats repeats}))

(defn- take-requests!
  [{:keys [requests]}]
  (let [sent @requests]
    (reset! requests [])
    sent))

(defn- choose-account!
  [{:keys [store]} address]
  (swap! store assoc-in [:wallet :address] address))

(defn- open-page!
  [{:keys [store]} path]
  (swap! store assoc-in [:router :path] path))

(defn- sign-out!
  "Leaves the wallet's account. The account data is cleared at once when that
   leaves no account to show, as at the end of a spectated visit."
  [{:keys [deps] :as app}]
  (let [address (shown-account app)]
    (choose-account! app nil)
    (when (nil? (shown-account app))
      (startup-runtime/clear-disconnected-account-state! (assoc deps :address address)))))

(defn- answer!
  [{:keys [store] :as app} address]
  (when (= address (shown-account app))
    (swap! store assoc-in [:portfolio :summary-by-key] {:day {:owner address}})))

(defn- shown-owner
  [{:keys [store]}]
  (get-in @store [:portfolio :summary-by-key :day :owner]))

(defn- requests-for
  [address surfaces]
  (mapv #(vector % address) surfaces))

(defn- with-recorded-timers
  [f]
  (let [timers (atom [])]
    (with-redefs [platform/set-timeout! (fn [_callback delay-ms]
                                          (swap! timers conj delay-ms)
                                          :timer)]
      (f timers))))

(deftest portfolio-asks-for-the-account-before-the-websocket-connects-test
  (with-recorded-timers
    (fn [timers]
      (let [app (start-app! {:address address-a})]
        (is (= (requests-for address-a portfolio-page-order) (take-requests! app)))
        (is (= [] @timers) "stream-backed data waits for the connection")
        (answer! app address-a)
        (watcher/on-websocket-connected!)
        (is (= [] (take-requests! app)))
        (is (= 1 (count @timers)) "the hidden surfaces follow the connection")
        (is (= address-a (shown-owner app)) "connecting keeps what has loaded")))))

(deftest a-wallet-that-answers-late-is-not-held-up-by-the-websocket-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {})]
        (is (= [] (take-requests! app)))
        (choose-account! app address-a)
        (is (= (requests-for address-a portfolio-page-order) (take-requests! app)))
        (watcher/on-websocket-connected!)
        (is (= [] (take-requests! app)))
        (choose-account! app address-b)
        (is (= (requests-for address-b portfolio-page-order) (take-requests! app))
            "a connected page loads the next account in full")))))

(deftest every-portfolio-tab-starts-early-and-completes-on-connection-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:address address-a :tab :open-orders})]
        (is (= (requests-for address-a portfolio-page-order) (take-requests! app)))
        (watcher/on-websocket-connected!)
        (is (= [[:order-history address-a]] (take-requests! app)))))))

(deftest other-pages-wait-for-the-websocket-test
  (doseq [path ["/trade" "/portfolio/optimize" "/vaults"]]
    (testing path
      (reset-watcher-state!)
      (with-recorded-timers
        (fn [_timers]
          (let [app (start-app! {:address address-a :path path})]
            (answer! app address-a)
            (choose-account! app nil)
            (is (= address-a (shown-owner app)) "nothing is cleared before the connection")
            (choose-account! app address-a)
            (is (= [] (take-requests! app)))
            (watcher/on-websocket-connected!)
            (is (= (into [[:order-history address-a]]
                         (requests-for address-a other-page-order))
                   (take-requests! app)))
            (is (nil? (shown-owner app)))))))))

(deftest leaving-an-account-before-the-connection-drops-its-data-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:address address-a})]
        (answer! app address-a)
        (is (= address-a (shown-owner app)))
        (open-page! app "/trade")
        (choose-account! app nil)
        (is (nil? (shown-owner app)))
        (choose-account! app address-a)
        (answer! app address-a)
        (choose-account! app address-b)
        (is (nil? (shown-owner app)) "an answer that arrives late is dropped as well")
        (take-requests! app)
        (watcher/on-websocket-connected!)
        (is (= (into [[:order-history address-b]]
                     (requests-for address-b other-page-order))
               (take-requests! app)))))))

(deftest an-outage-keeps-the-account-until-the-connection-returns-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:address address-a})]
        (watcher/on-websocket-connected!)
        (answer! app address-a)
        (watcher/on-websocket-disconnected!)
        (take-requests! app)
        (choose-account! app address-b)
        (is (= [] (take-requests! app)))
        (is (= address-a (shown-owner app)))
        (watcher/on-websocket-connected!)
        (is (= (requests-for address-b portfolio-page-order) (take-requests! app)))
        (is (nil? (shown-owner app)))))))

(deftest an-account-shown-again-after-an-outage-is-loaded-in-full-test
  (doseq [in-between [address-b nil]]
    (testing (or in-between "no account")
      (reset-watcher-state!)
      (with-recorded-timers
        (fn [_timers]
          (let [app (start-app! {:address address-a})]
            (watcher/on-websocket-connected!)
            (watcher/on-websocket-disconnected!)
            (choose-account! app in-between)
            (take-requests! app)
            (choose-account! app address-a)
            (is (= [] (take-requests! app)))
            (watcher/on-websocket-connected!)
            (is (= (requests-for address-a portfolio-page-order) (take-requests! app))
                "answers that arrived in between were dropped")))))))

(deftest an-answer-that-arrives-during-an-outage-does-not-stay-under-another-account-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:address address-a})]
        (watcher/on-websocket-connected!)
        (choose-account! app address-b)
        (watcher/on-websocket-disconnected!)
        (choose-account! app address-a)
        (answer! app address-a)
        (choose-account! app address-b)
        (take-requests! app)
        (watcher/on-websocket-connected!)
        (is (= (requests-for address-b portfolio-page-order) (take-requests! app)))
        (is (nil? (shown-owner app)))))))

(defn- failing
  [failures]
  (fn [surface address]
    (if (contains? failures [surface address])
      (js/Promise.reject (js/Error. "offline"))
      (js/Promise.resolve nil))))

(deftest failed-early-requests-are-repeated-on-connection-test
  (async done
    (let [app (start-app! {:address address-a
                           :respond (failing #{[:fees address-a]
                                               [:vault-equities address-a]
                                               [:abstraction address-a]})
                           :set-timeout-fn (fn [& _] nil)})]
      (is (= (requests-for address-a portfolio-page-order) (take-requests! app)))
      (js/setTimeout
       (fn []
         (watcher/on-websocket-connected!)
         (is (= (requests-for address-a [:abstraction :vault-equities :fees])
                (take-requests! app)))
         (done))
       0))))

(deftest failed-early-requests-are-asked-again-until-the-connection-asks-for-them-test
  (async done
    (let [{:keys [repeats] :as app} (start-app! {:address address-a
                                                 :respond (failing #{[:fees address-a]})
                                                 :set-timeout-fn (fn [& _] nil)})
          waiting #(mapv (fn [[surface failures]] [surface failures]) @repeats)]
      (take-requests! app)
      (js/setTimeout
       (fn []
         (is (= [[:fees 1]] (waiting)))
         ((peek (peek @repeats)))
         (is (= (requests-for address-a [:fees]) (take-requests! app)))
         (js/setTimeout
          (fn []
            (is (= [[:fees 1] [:fees 2]] (waiting)))
            (watcher/on-websocket-connected!)
            (is (= [] (waiting)))
            (is (= (requests-for address-a [:fees]) (take-requests! app)))
            (done))
          0))
       0))))

(deftest a-failure-for-the-previous-account-does-not-repeat-requests-for-the-next-test
  (async done
    (let [app (start-app! {:address address-a
                           :respond (failing #{[:portfolio address-a]})
                           :set-timeout-fn (fn [& _] nil)})]
      (choose-account! app address-b)
      (take-requests! app)
      (js/setTimeout
       (fn []
         (watcher/on-websocket-connected!)
         (is (= [] (take-requests! app)))
         (done))
       0))))

(deftest signing-out-before-the-connection-keeps-later-accounts-apart-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:address address-a})]
        (answer! app address-a)
        (sign-out! app)
        (is (nil? (shown-owner app)))
        (open-page! app "/trade")
        (choose-account! app address-a)
        (answer! app address-a)
        (is (= address-a (shown-owner app)) "the answer still on its way belongs to this account")
        (choose-account! app address-b)
        (is (nil? (shown-owner app)))))))

(deftest a-saved-subaccount-is-not-preceded-by-its-master-account-test
  (with-recorded-timers
    (fn [_timers]
      (testing "the wallet's own account waits for the connection"
        (let [app (start-app! {:address address-a :saved-subaccounts {address-a address-b}})]
          (is (= [] (take-requests! app)))
          (watcher/on-websocket-connected!)
          (is (= (requests-for address-a portfolio-page-order) (take-requests! app)))))
      (testing "a wallet that went back to its master account"
        (reset-watcher-state!)
        (is (= (requests-for address-a portfolio-page-order)
               (take-requests! (start-app! {:address address-a :saved-subaccounts {address-a ""}})))))
      (testing "another account shown to that wallet"
        (doseq [viewing [{:path (str "/portfolio/trader/" address-b)}
                         {:account-context {:spectate-mode {:active? true :address address-b}}}
                         {:account-context {:spectate-mode {:active? true :address address-a}}}
                         {:path (str "/portfolio/trader/" address-a)}]]
          (reset-watcher-state!)
          (let [app (start-app! (merge {:address address-a :saved-subaccounts {address-a address-b}}
                                       viewing))]
            (is (= (requests-for (shown-account app) portfolio-page-order)
                   (take-requests! app)))))))))

(deftest a-saved-subaccount-is-asked-for-before-the-websocket-connects-test
  (let [asked-for (fn [app]
                    (let [dispatched (atom [])]
                      (reset-watcher-state!)
                      [(start-app! (merge {:address address-a
                                           :saved-subaccounts {address-a address-b}
                                           :dispatch! (fn [_store _event effects]
                                                        (swap! dispatched conj effects))}
                                          app))
                       dispatched]))]
    (doseq [path ["/portfolio" "/portfolio/optimize/new" "/trade"]]
      (let [[app dispatched] (asked-for {:path path})]
        (is (= [[[:effects/api-load-subaccounts]]] @dispatched) path)
        (choose-account! app nil)
        (is (= 1 (count @dispatched)) path)))
    (doseq [[label app] [["nothing saved" {:saved-subaccounts {}}]
                         ["back to its master account" {:saved-subaccounts {address-a ""}}]
                         ["no wallet" {:address nil}]
                         ["a trader's page" {:path (str "/portfolio/trader/" address-b)}]
                         ["already loaded" {:account-context
                                            {:subaccounts {:selection-loaded? true
                                                           :loaded-for-owner address-a}}}]]]
      (is (= [] @(second (asked-for app))) label))))

(deftest the-data-of-a-saved-subaccount-do-not-wait-for-the-websocket-test
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:address address-a :saved-subaccounts {address-a address-b}})]
        (swap! (:store app) assoc-in [:account-context :subaccounts]
               {:rows [{:sub-account-user address-b :master address-a}]
                :selected-address address-b
                :selection-loaded? true
                :loaded-for-owner address-a})
        (is (= address-b (shown-account app)))
        (is (= (requests-for address-b portfolio-page-order) (take-requests! app)))
        (answer! app address-b)
        (watcher/on-websocket-connected!)
        (is (= address-b (shown-owner app)) "what has arrived stays")
        (is (= [] (filterv #(= address-a (second %)) (take-requests! app))))))))

(def ^:private event-gen
  (gen/frequency
   [[4 (gen/fmap (fn [address] [:choose address]) (gen/elements [nil address-a address-b]))]
    [3 (gen/fmap (fn [path] [:open path])
                 (gen/elements ["/portfolio" "/trade" "/portfolio/optimize"
                                (str "/portfolio/trader/" address-a)
                                (str "/portfolio/trader/" address-b)]))]
    [1 (gen/return [:sign-out])]
    [3 (gen/return [:answer])]
    [1 (gen/return [:connect])]
    [1 (gen/return [:disconnect])]]))

(defn- apply-event!
  [app {:keys [address in-flight] :as model} [kind value]]
  (case kind
    :choose (choose-account! app value)
    :open (open-page! app value)
    :sign-out (sign-out! app)
    :answer (when (contains? in-flight address)
              (answer! app address))
    :connect (watcher/on-websocket-connected!)
    :disconnect (watcher/on-websocket-disconnected!))
  (let [shown (shown-account app)]
    (cond-> (assoc model :address shown)
      (= :connect kind) (assoc :connected-before? true :outage? false)
      (= :disconnect kind) (assoc :outage? (true? (:connected-before? model)))
      (= :answer kind) (update :in-flight disj address)
      (not= shown address) (assoc :asked #{}))))

(defn- step
  "Applies one event. nil when it breaks a rule: a surface is asked for at most
   once per stay on an account, and the store holds no other account's data
   except during an outage."
  [app model event]
  (let [{:keys [address asked] :as model*} (apply-event! app model event)
        sent (remove #(= :order-history (first %)) (take-requests! app))
        owner (shown-owner app)]
    (when (and (every? #(= address (second %)) sent)
               (= (count sent) (count (distinct sent)))
               (not-any? asked sent)
               (or (nil? owner) (= owner address) (:outage? model*)))
      (cond-> (update model* :asked into sent)
        (some #{[:portfolio address]} sent) (update :in-flight conj address)))))

(defn- replay-holds?
  "True when every step keeps the rules and the account chosen last ends up
   loaded, or asked for with the answer on its way."
  [events]
  (reset-watcher-state!)
  (with-recorded-timers
    (fn [_timers]
      (let [app (start-app! {:path "/portfolio"})
            {:keys [address in-flight] :as model}
            (reduce (fn [model event]
                      (or (step app model event) (reduced nil)))
                    {:address nil :asked #{} :in-flight #{}}
                    (concat events [[:connect]]))
            owner (shown-owner app)]
        (watcher/stop-watching! (:store app))
        (and (some? model)
             (or (= address owner)
                 (and (nil? owner) (contains? in-flight address))))))))

(deftest account-page-and-connection-changes-never-mix-accounts-or-repeat-requests-property-test
  (let [result (tc/quick-check 400 (prop/for-all [events (gen/vector event-gen 1 14)]
                                     (replay-holds? events)))]
    (is (true? (:pass? result)) (pr-str (get-in result [:shrunk :smallest])))))

(deftest only-the-startup-handler-starts-early-test
  (let [early? #(satisfies? watcher/IEarlyAddressHandler %)]
    (is (early? (startup-runtime/reify-address-handler identity "startup" identity)))
    (is (not (early? (startup-runtime/reify-address-handler identity "user"))))))

(deftest account-is-asked-for-before-the-page-asks-for-its-own-data-test
  (let [calls (atom [])
        note (fn [call] (fn [& _] (swap! calls conj call)))]
    (startup-runtime/initialize-remote-data-streams!
     {:store (atom {:active-asset "BTC"
                    :router {:path "/portfolio"}})
      :log-fn (fn [& _] nil)
      :init-connection! (note :connection)
      :init-active-ctx! (note :active-ctx)
      :init-candles! (note :candles)
      :init-orderbook! (note :orderbook)
      :init-trades! (note :trades)
      :init-user-ws! (note :user)
      :init-webdata2! (note :webdata2)
      :dispatch! (note :page-data)
      :install-address-handlers! (note :account)
      :start-critical-bootstrap! (note :critical)})
    (is (= 1 (count (filter #{:account} @calls))))
    (is (some #{:page-data} @calls))
    (is (< (.indexOf @calls :account)
           (.indexOf @calls :page-data)))
    (is (every? #(< (.indexOf @calls %) (.indexOf @calls :account))
                [:connection :user :webdata2])
        "the feeds listen before the account is known")))
