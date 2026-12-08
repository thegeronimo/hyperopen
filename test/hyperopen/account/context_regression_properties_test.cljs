(ns hyperopen.account.context-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.default :as api]
            [hyperopen.api.endpoints.account.subaccounts :as subaccounts-endpoint]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.subaccounts.effects :as subaccounts-effects]
            [hyperopen.subaccounts.management :as management]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.subaccounts-view :as subaccounts-view]))

(def ^:private hex-char-gen
  (gen/elements (seq "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(apply str "0x" %)
            (gen/vector hex-char-gen 40)))

(def ^:private distinct-addresses-gen
  (gen/vector-distinct address-gen {:num-elements 3}))

(def ^:private active-mode-gen
  (gen/elements [nil :classic :unified]))

(def ^:private owner-mode-value-gen
  (gen/elements [nil :classic :unified]))

(defn- address-variant-gen
  [address]
  (gen/elements [address
                 (str/upper-case address)
                 (str "  " address " ")]))

(defn- build-state
  [{:keys [wallet spectate-active? spectate-address active-mode owner-mode]}]
  {:wallet {:address wallet}
   :account {:mode active-mode}
   :account-context {:spectate-mode {:active? spectate-active?
                                     :address spectate-address}
                     :subaccounts {:owner-mode owner-mode}}})

(defn- viewed-owner
  [{:keys [wallet spectate-active? spectate-address]}]
  (if (and spectate-active? spectate-address)
    spectate-address
    wallet))

(def ^:private viewed-owner-record-scenario-gen
  (gen/let [[wallet spectate-address _] distinct-addresses-gen
            spectate-active? gen/boolean
            active-mode active-mode-gen
            master-mode (gen/elements [:classic :unified])
            owner-text (address-variant-gen (if spectate-active? spectate-address wallet))]
    {:wallet wallet
     :spectate-active? spectate-active?
     :spectate-address spectate-address
     :active-mode active-mode
     :master-mode master-mode
     :owner-mode {:owner owner-text :mode master-mode}}))

(def ^:private owner-mode-shape-gen
  (gen/let [[wallet spectate-address other] distinct-addresses-gen
            spectate-active? gen/boolean
            spectate-present? gen/boolean
            active-mode active-mode-gen
            record-mode owner-mode-value-gen
            owner-pick (gen/frequency [[3 (gen/return :viewed)]
                                       [2 (gen/return :wallet)]
                                       [2 (gen/return :spectate)]
                                       [1 (gen/return :other)]
                                       [1 (gen/return :absent)]])
            shape (gen/frequency [[1 (gen/return :none)]
                                  [1 (gen/return :legacy-keyword)]
                                  [4 (gen/return :record)]])
            legacy-keyword (gen/elements [:unified :classic])]
    (let [scenario {:wallet wallet
                    :spectate-active? spectate-active?
                    :spectate-address (when spectate-present? spectate-address)}
          owner (case owner-pick
                  :viewed (viewed-owner scenario)
                  :wallet wallet
                  :spectate spectate-address
                  :other other
                  :absent nil)]
      (assoc scenario
             :active-mode active-mode
             :owner-mode (case shape
                           :none nil
                           :legacy-keyword legacy-keyword
                           :record {:owner (some-> owner str/upper-case)
                                    :mode record-mode})))))

(defn- reference-owner-unified?
  [{:keys [owner-mode active-mode] :as scenario}]
  (cond
    (map? owner-mode)
    (and (= (viewed-owner scenario)
            (some-> (:owner owner-mode) str/trim str/lower-case))
         (= :unified (:mode owner-mode)))

    (some? owner-mode)
    false

    :else
    (= :unified active-mode)))

(deftest master-mode-record-decides-unified-regardless-of-active-account-mode-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario viewed-owner-record-scenario-gen]
                  (= (= :unified (:master-mode scenario))
                     (account-context/subaccounts-owner-unified?
                      (build-state scenario)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest owner-mode-only-counts-for-the-viewed-master-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario owner-mode-shape-gen]
                  (= (reference-owner-unified? scenario)
                     (account-context/subaccounts-owner-unified?
                      (build-state scenario)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- pending-promise
  []
  (js/Promise. (fn [_ _] nil)))

(defn- transfer-route
  [state is-deposit?]
  (let [calls (atom [])
        store (atom state)
        subaccount (get-in state [:account-context :subaccounts :rows 0 :sub-account-user])]
    (subaccounts-effects/transfer-subaccount!
     {:store store
      :request {:sub-account-user subaccount
                :is-deposit is-deposit?
                :usd 1000000
                :amount "1"}
      :transfer-sub-account! (fn [& _] (swap! calls conj :legacy-transfer) (pending-promise))
      :transfer-sub-account-spot! (fn [& _] (swap! calls conj :spot-transfer) (pending-promise))
      :submit-send-asset! (fn [& _] (swap! calls conj :send-asset) (pending-promise))})
    @calls))

(deftest transfer-routes-by-master-mode-not-active-account-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[wallet subaccount _] distinct-addresses-gen
                               active-mode active-mode-gen
                               master-mode (gen/elements [:classic :unified])
                               is-deposit? gen/boolean]
                  (let [state (-> (build-state {:wallet wallet
                                                :active-mode active-mode
                                                :owner-mode {:owner wallet :mode master-mode}})
                                  (assoc-in [:account-context :subaccounts :rows]
                                            [{:sub-account-user subaccount :master wallet :name "Desk"}]))]
                    (= (if (= :unified master-mode) [:send-asset] [:legacy-transfer])
                       (transfer-route state is-deposit?)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- saved-transfer-account
  [state choice]
  (let [[[_ path-values]] (management/set-subaccount-form-field state :transfer-account choice)]
    (some (fn [[path value]]
            (when (= [:account-context :subaccounts :transfer-account] path)
              value))
          path-values)))

(deftest transfer-account-choice-follows-master-mode-not-active-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[wallet _ _] distinct-addresses-gen
                               active-mode active-mode-gen
                               master-mode (gen/elements [:classic :unified])]
                  (let [state (build-state {:wallet wallet
                                            :active-mode active-mode
                                            :owner-mode {:owner wallet :mode master-mode}})
                        spot (saved-transfer-account state "spot")
                        trading (saved-transfer-account state "trading")]
                    (if (= :unified master-mode)
                      (= spot trading)
                      (and (= :spot spot) (= :trading trading))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest subaccounts-view-unified-flag-follows-master-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario viewed-owner-record-scenario-gen]
                  (= (= :unified (:master-mode scenario))
                     (boolean (#'subaccounts-view/unified-account-mode?
                               (build-state scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- section-node
  [rows status]
  (#'subaccounts-view/subaccounts-section {:rows rows
                                           :selected-address nil
                                           :status status
                                           :error nil
                                           :master-transfer-max 0
                                           :subaccounts {}
                                           :read-only? false}))

(deftest loading-placeholder-never-hides-existing-rows-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [master address-gen
                               subaccounts (gen/vector-distinct address-gen {:max-elements 3})
                               status (gen/elements [:idle :loading :loaded :error])]
                  (let [rows (mapv (fn [address] {:sub-account-user address :master master :name "Desk"})
                                   subaccounts)
                        node (section-node rows status)
                        text (hiccup/node-text node)
                        rendered-row-roles (set (keep #(get-in % [1 :data-role])
                                                      (hiccup/find-all-nodes node #(vector? %))))]
                    (and (= (and (= :loading status) (empty? rows))
                            (str/includes? text "Loading subaccounts..."))
                         (every? #(contains? rendered-row-roles (str "subaccounts-row-" %))
                                 subaccounts)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private raw-subaccount-row-gen
  (gen/let [address address-gen
            master address-gen
            address-key (gen/elements [:subAccountUser "subAccountUser" :sub-account-user])
            name (gen/elements ["Desk" "Ops" " Trading "])]
    {address-key address
     "master" master
     "name" name}))

(deftest wrapped-subaccounts-payload-normalizes-like-bare-array-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [rows (gen/vector raw-subaccount-row-gen 0 4)
                               wrapper-key (gen/elements [:subAccounts :sub-accounts "subAccounts" "sub-accounts"])]
                  (let [bare (subaccounts-endpoint/normalize-subaccounts rows)]
                    (and (= (count rows) (count bare))
                         (= bare (subaccounts-endpoint/normalize-subaccounts {wrapper-key rows}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- carried-record
  [state master]
  (let [current (get-in state [:account-context :subaccounts :owner-mode])]
    {:owner master
     :mode (when (and (map? current)
                      (= master (some-> (:owner current) str/trim str/lower-case)))
             (:mode current))}))

(deftest subaccounts-load-requests-viewed-master-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario owner-mode-shape-gen
                               force-refresh? gen/boolean]
                  (let [calls (atom [])
                        state (build-state scenario)
                        store (atom state)
                        master (viewed-owner scenario)]
                    (subaccounts-effects/load-subaccounts!
                     {:store store
                      :force-refresh? force-refresh?
                      :request-sub-accounts! (fn [& _] (pending-promise))
                      :request-owner-mode! (fn [owner force?]
                                             (swap! calls conj [owner force?])
                                             (pending-promise))
                      :local-storage-get (fn [_] nil)
                      :now-ms-fn (fn [] 0)})
                    (and (= [[master force-refresh?]] @calls)
                         (= (carried-record state master)
                            (get-in @store [:account-context :subaccounts :owner-mode]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private resolved-mode-scenario-gen
  (gen/let [scenario owner-mode-shape-gen
            fetched-mode (gen/elements [nil :classic :unified :rejected])
            force-refresh? gen/boolean]
    (assoc scenario :fetched-mode fetched-mode :force-refresh? force-refresh?)))

(defn- expected-owner-mode-after-load
  [state {:keys [fetched-mode]} master]
  (if (contains? #{:classic :unified} fetched-mode)
    {:owner master :mode fetched-mode}
    (carried-record state master)))

(defn- owner-mode-outcome
  [state store scenario]
  (let [master (viewed-owner scenario)
        expected (expected-owner-mode-after-load state scenario master)
        actual (get-in @store [:account-context :subaccounts :owner-mode])]
    (when-not (and (= expected actual)
                   (= :loaded (get-in @store [:account-context :subaccounts :status]))
                   (= (= :unified (:mode expected))
                      (account-context/subaccounts-owner-unified? @store)))
      {:scenario scenario :expected expected :actual actual})))

(defn- settle-scenarios!
  [run-scenario! scenarios done]
  (let [runs (mapv run-scenario! scenarios)]
    (-> (js/Promise.all (clj->js (mapv :promise runs)))
        (.then (fn [_]
                 (let [failures (keep (fn [{:keys [check]}] (check)) runs)]
                   (is (empty? failures) (pr-str (first failures))))))
        (.catch (fn [err]
                  (is false (str "load rejected: " err))))
        (.finally done))))

(defn- load-with-resolved-master-mode!
  [scenario]
  (let [state (build-state scenario)
        store (atom state)
        promise (subaccounts-effects/load-subaccounts!
                 {:store store
                  :force-refresh? (:force-refresh? scenario)
                  :request-sub-accounts! (fn [& _] (js/Promise.resolve []))
                  :request-owner-mode! (fn [_ _]
                                         (if (= :rejected (:fetched-mode scenario))
                                           (js/Promise.reject (js/Error. "abstraction unavailable"))
                                           (js/Promise.resolve (:fetched-mode scenario))))
                  :local-storage-get (fn [_] nil)
                  :now-ms-fn (fn [] 0)})]
    {:promise promise
     :check #(owner-mode-outcome state store scenario)}))

(deftest load-subaccounts-stores-resolved-master-mode-for-viewed-master-property-test
  (async done
    (settle-scenarios! load-with-resolved-master-mode!
                       (gen/sample resolved-mode-scenario-gen 80)
                       done)))

(def ^:private abstraction-by-mode
  {:unified ["unifiedAccount" "portfolioMargin"]
   :classic ["default" "dexAbstraction" "disabled"]})

(def ^:private adapter-scenario-gen
  (gen/let [scenario owner-mode-shape-gen
            fetched-mode (gen/elements [:classic :unified])
            abstraction (gen/elements (range 3))
            refresh? gen/boolean]
    (let [choices (abstraction-by-mode fetched-mode)]
      (assoc scenario
             :fetched-mode fetched-mode
             :abstraction (nth choices (mod abstraction (count choices)))
             :refresh? refresh?))))

(def ^:private adapter-clock-ms 1234)

(defn- expected-owner-mode-request-opts
  [master refresh?]
  (if refresh?
    {:priority :high
     :cache-ttl-ms 1
     :force-refresh? true
     :dedupe-key [:user-abstraction master adapter-clock-ms]
     :cache-key [:user-abstraction master adapter-clock-ms]}
    {:priority :high}))

(defn- load-through-effect-adapter!
  [scenario]
  (let [state (build-state scenario)
        store (atom state)
        calls (atom [])
        resolved-nil (fn
                       ([_] (js/Promise.resolve nil))
                       ([_ _] (js/Promise.resolve nil))
                       ([_ _ _] (js/Promise.resolve nil)))
        promise (with-redefs [api/request-sub-accounts! (fn
                                                          ([_] (js/Promise.resolve []))
                                                          ([_ _] (js/Promise.resolve [])))
                              api/request-user-abstraction! (fn
                                                              ([owner] (swap! calls conj [owner nil])
                                                               (js/Promise.resolve (:abstraction scenario)))
                                                              ([owner opts]
                                                               (swap! calls conj [owner opts])
                                                               (js/Promise.resolve (:abstraction scenario))))
                              api/request-clearinghouse-state! resolved-nil
                              api/request-spot-clearinghouse-state! resolved-nil
                              platform/local-storage-get (fn [_] nil)
                              platform/now-ms (fn [] adapter-clock-ms)]
                  (if (:refresh? scenario)
                    (effect-adapters/api-refresh-subaccounts-effect nil store)
                    (effect-adapters/api-load-subaccounts-effect nil store)))]
    {:promise promise
     :check #(let [master (viewed-owner scenario)
                   expected-calls [[master (expected-owner-mode-request-opts master (:refresh? scenario))]]]
               (if (= expected-calls @calls)
                 (owner-mode-outcome state store scenario)
                 {:scenario scenario :expected-calls expected-calls :calls @calls}))}))

(deftest effect-adapter-load-requests-and-stores-normalized-master-mode-property-test
  (async done
    (settle-scenarios! load-through-effect-adapter!
                       (gen/sample adapter-scenario-gen 60)
                       done)))

(defn- saved-path-value
  [effects path]
  (some (fn [[effect-id payload]]
          (when (= :effects/save-many effect-id)
            (some (fn [[p v]] (when (= path p) v)) payload)))
        effects))

(defn- apply-save-many
  [state effects]
  (reduce (fn [acc [effect-id payload]]
            (if (= :effects/save-many effect-id)
              (reduce (fn [acc* [p v]] (assoc-in acc* p v)) acc payload)
              acc))
          state
          effects))

(deftest route-load-and-refresh-scope-owner-mode-to-viewed-master-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario owner-mode-shape-gen
                               status (gen/elements [:idle :error :loaded])]
                  (let [state (-> (build-state scenario)
                                  (assoc-in [:account-context :subaccounts :status] status)
                                  (assoc-in [:account-context :subaccounts :loaded-for-owner] nil))
                        master (viewed-owner scenario)
                        expected (carried-record state master)
                        path [:account-context :subaccounts :owner-mode]
                        loaded (saved-path-value (subaccounts-actions/load-subaccounts-route state "/subAccounts") path)
                        refreshed (saved-path-value (subaccounts-actions/refresh-subaccounts state) path)]
                    (and (= expected loaded)
                         (= expected refreshed)
                         (not (account-context/subaccounts-owner-unified?
                               (assoc-in state path {:owner master :mode nil})))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private no-viewed-master-scenario-gen
  (gen/let [[stale-owner spectate-address _] distinct-addresses-gen
            spectate-active? gen/boolean
            active-mode active-mode-gen
            stale-mode (gen/elements [nil :classic :unified])]
    {:wallet nil
     :spectate-active? spectate-active?
     :spectate-address (when-not spectate-active? spectate-address)
     :active-mode active-mode
     :owner-mode {:owner stale-owner :mode stale-mode}}))

(deftest route-load-without-viewed-master-clears-stale-owner-mode-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario no-viewed-master-scenario-gen
                               status (gen/elements [:idle :error :loaded :loading])]
                  (let [state (assoc-in (build-state scenario)
                                        [:account-context :subaccounts :status] status)
                        effects (subaccounts-actions/load-subaccounts-route state "/subAccounts")
                        next-state (apply-save-many state effects)]
                    (and (nil? (subaccounts-actions/viewed-master-address state))
                         (= [:effects/save-many] (mapv first effects))
                         (nil? (get-in next-state [:account-context :subaccounts :owner-mode]))
                         (= (= :unified (:active-mode scenario))
                            (account-context/subaccounts-owner-unified? next-state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest effects-prepare-and-apply-owner-mode-stay-scoped-to-viewed-master-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario owner-mode-shape-gen
                               [_ _ stranger] distinct-addresses-gen
                               responder (gen/elements [:viewed :stranger])
                               fetched-mode (gen/elements [:classic :unified])]
                  (let [state (build-state scenario)
                        master (viewed-owner scenario)
                        path [:account-context :subaccounts :owner-mode]
                        prepared-store (atom state)
                        _ (#'subaccounts-effects/prepare-owner-mode! prepared-store master)
                        responder-address (if (= :viewed responder) master stranger)
                        applied-store (atom state)
                        _ (#'subaccounts-effects/apply-owner-mode! applied-store responder-address fetched-mode)
                        stranger-is-viewed? (= responder-address master)]
                    (and (= (carried-record state master) (get-in @prepared-store path))
                         (if stranger-is-viewed?
                           (= {:owner master :mode fetched-mode} (get-in @applied-store path))
                           (= state @applied-store))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
