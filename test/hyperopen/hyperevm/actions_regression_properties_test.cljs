(ns hyperopen.hyperevm.actions-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.test-support.hyperevm-transfer :as transfer-fixture]
            [hyperopen.hyperevm.actions :as actions]
            [hyperopen.hyperevm.domain.balances :as balances]
            [hyperopen.hyperevm.infrastructure.balance-poller :as poller]
            [hyperopen.hyperevm.panel-slice :as panel-slice]
            [hyperopen.hyperevm.test-support.fixtures :as fixtures]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.collaborators :as collaborators]
            [hyperopen.runtime.registry-composition :as registry-composition]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.schema.runtime-registration.hyperevm :as hyperevm-registration]
            [hyperopen.startup.runtime :as startup-runtime]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.account-info.projections.balances-hyperevm :as projection]
            [hyperopen.views.account-info.projections.hyperevm-funds :as hyperevm-funds]
            [hyperopen.views.portfolio.funds-locations.model :as funds-model]))

(def ^:private hex-gen
  (gen/elements (vec "0123456789abcdefABCDEF")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-gen 40)))

(def ^:private maybe-address-gen
  (gen/one-of [(gen/return nil) address-gen]))

(def ^:private spot-meta-gen
  (gen/elements [nil fixtures/mainnet-spot-meta]))

(def ^:private loading-gen
  (gen/elements [nil true false]))

(def ^:private read-kind-gen
  (gen/elements [:none :loading :error :reloading-after-error :success]))

(def ^:private stalled-mark-gen
  (gen/elements [:none :same :other]))

(def ^:private other-address
  "0x9999999999999999999999999999999999999999")

(defn- with-read-kind
  [state address kind]
  (let [address (str/lower-case address)
        plan {:addresses [address] :requested-at-ms 100}
        error {:message "boom" :kind :rpc}
        success {:native-wei "1" :token-units {} :gas-price-wei "1"}]
    (case kind
      :none state
      :loading (balances/apply-loading state plan)
      :error (-> state
                 (balances/apply-loading plan)
                 (balances/apply-error address 100 error))
      :reloading-after-error (-> state
                                 (balances/apply-loading plan)
                                 (balances/apply-error address 100 error)
                                 (balances/apply-loading {:addresses [address] :requested-at-ms 200}))
      :success (-> state
                   (balances/apply-loading plan)
                   (balances/apply-success address 100 success #{} 150)))))

(defn- with-stalled-mark
  [state address mark]
  (case mark
    :none state
    :same (assoc-in state [:hyperevm :stalled-address] (str/lower-case address))
    :other (assoc-in state [:hyperevm :stalled-address] other-address)))

(defn- state-with
  [{:keys [address spot-meta loading?]}]
  (cond-> {:router {:path "/trade"}
           :spot {:meta spot-meta}
           :asset-selector {:loading? loading?}
           :hyperevm (balances/default-state)}
    address (assoc :wallet {:address address})))

(deftest retry-loads-full-catalog-iff-spot-meta-missing-and-nothing-loading-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address maybe-address-gen
                               spot-meta spot-meta-gen
                               loading? loading-gen
                               now-ms (gen/choose 0 1000000)]
                  (let [state (state-with {:address address :spot-meta spot-meta :loading? loading?})
                        effects (actions/retry-hyperevm-balances state now-ms)
                        fetches (filter #(= :effects/fetch-asset-selector-markets (first %)) effects)]
                    (if (and (nil? spot-meta) (not loading?))
                      (= [[:effects/fetch-asset-selector-markets {:phase :full}]] (vec fetches))
                      (empty? fetches)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest retry-marks-the-normalized-shown-address-stalled-iff-one-is-shown-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address maybe-address-gen
                               spot-meta spot-meta-gen
                               loading? loading-gen
                               now-ms (gen/choose 0 1000000)]
                  (let [state (state-with {:address address :spot-meta spot-meta :loading? loading?})
                        effects (actions/retry-hyperevm-balances state now-ms)
                        saves (filter #(= :effects/save (first %)) effects)]
                    (if address
                      (= [[:effects/save [:hyperevm :stalled-address] (str/lower-case address)]]
                         (vec saves))
                      (empty? saves)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest retry-forces-a-read-of-the-shown-address-whenever-spot-meta-is-loaded-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address address-gen
                               spot-meta spot-meta-gen
                               kind read-kind-gen
                               path (gen/elements ["/trade" "/vaults" "/staking"])
                               now-ms (gen/choose 1000 1000000)]
                  (let [state (-> (state-with {:address address :spot-meta spot-meta})
                                  (assoc-in [:router :path] path)
                                  (with-read-kind address kind))
                        effects (actions/retry-hyperevm-balances state now-ms)
                        fetches (filter #(= :effects/fetch-hyperevm-balances (first %)) effects)]
                    (if spot-meta
                      (= [[:effects/fetch-hyperevm-balances {:addresses [(str/lower-case address)]
                                                             :requested-at-ms now-ms}]]
                         (vec fetches))
                      (empty? fetches)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest check-stalled-iff-first-read-pending-and-shown-address-marked-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address address-gen
                               kind read-kind-gen
                               mark stalled-mark-gen]
                  (let [state (-> (state-with {:address address :spot-meta fixtures/mainnet-spot-meta})
                                  (with-read-kind address kind)
                                  (with-stalled-mark address mark))
                        pending? (contains? #{:none :loading} kind)]
                    (and (= pending? (boolean (balances/first-read-pending? state)))
                         (= (and pending? (= :same mark))
                            (balances/check-stalled? state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest check-stalled-is-false-without-a-shown-account-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mark address-gen]
                  (let [state (assoc-in (state-with {:spot-meta fixtures/mainnet-spot-meta})
                                        [:hyperevm :stalled-address] mark)]
                    (and (false? (balances/check-stalled? state))
                         (not (balances/first-read-pending? state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest panel-slice-answers-check-stalled-like-the-full-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address address-gen
                               kind read-kind-gen
                               mark stalled-mark-gen]
                  (let [state (-> (state-with {:address address :spot-meta fixtures/mainnet-spot-meta})
                                  (with-read-kind address kind)
                                  (with-stalled-mark address mark))
                        sliced (merge state (panel-slice/balances-panel-slice state))]
                    (= (balances/check-stalled? state)
                       (balances/check-stalled? sliced)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hyperevm-status-reports-stalled-only-for-a-marked-pending-check-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address address-gen
                               kind read-kind-gen
                               mark stalled-mark-gen]
                  (let [state (-> (state-with {:address address :spot-meta fixtures/mainnet-spot-meta})
                                  (with-read-kind address kind)
                                  (with-stalled-mark address mark))
                        status (projection/hyperevm-status state)]
                    (case kind
                      (:none :loading) (= status (if (= :same mark) :stalled :loading))
                      (:error :reloading-after-error) (= :unavailable status)
                      :success (contains? #{:ready :partial} status)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private step-gen
  (gen/hash-map :dt (gen/choose 500 9000)
                :pending? (gen/frequency [[8 (gen/return true)] [1 (gen/return false)]])
                :visible? (gen/frequency [[10 (gen/return true)] [1 (gen/return false)]])
                :enabled? (gen/frequency [[10 (gen/return true)] [1 (gen/return false)]])
                :account (gen/frequency [[12 (gen/return 0)] [1 (gen/return 1)]])))

(def ^:private accounts
  ["0x1111111111111111111111111111111111111111"
   "0x2222222222222222222222222222222222222222"])

(defn- run-poller
  [stall-ms steps]
  (let [store (atom {:router {:path "/trade"}
                     :wallet {:address (accounts 0)}
                     :spot {:meta fixtures/mainnet-spot-meta}
                     :hyperevm (balances/default-state)})
        now (atom 0)
        visible? (atom true)
        enabled? (atom true)
        interval (atom nil)
        retry-count (atom 0)]
    (poller/install-hyperevm-balance-poller!
     {:store store
      :dispatch! (fn [_ _ actions]
                   (doseq [action actions]
                     (when (= [:actions/retry-hyperevm-balances] action)
                       (swap! retry-count inc))))
      :now-ms-fn #(deref now)
      :set-timeout-fn (fn [_ _] :timeout)
      :set-interval-fn (fn [f _] (reset! interval f) :interval)
      :clear-interval-fn (fn [_] nil)
      :visible?-fn #(deref visible?)
      :enabled?-fn #(deref enabled?)
      :check-stall-ms stall-ms})
    (mapv (fn [step]
            (let [account (accounts (:account step))]
              (swap! now + (:dt step))
              (reset! visible? (:visible? step))
              (reset! enabled? (:enabled? step))
              (swap! store (fn [s]
                             (let [fresh (-> s
                                             (assoc-in [:wallet :address] account)
                                             (assoc-in [:hyperevm :balances :by-address] {}))]
                               (if (:pending? step)
                                 fresh
                                 (with-read-kind fresh account :success)))))
              (let [before @retry-count]
                (@interval)
                (assoc step :at @now :retried? (> @retry-count before)))))
          steps)))

(defn- expected-retries
  [stall-ms ticks]
  (:flags
   (reduce
    (fn [{:keys [anchor flags]} {:keys [at account retried?] :as tick}]
      (let [eligible? (and (:pending? tick) (:visible? tick) (:enabled? tick))
            fresh? (or (nil? anchor) (not= account (:account anchor)))
            due? (and eligible? (not fresh?) (>= (- at (:at anchor)) stall-ms))]
        {:anchor (when eligible?
                   (if (or fresh? due?) {:at at :account account} anchor))
         :flags (conj flags [due? retried?])}))
    {:anchor nil :flags []}
    ticks)))

(deftest poller-retries-a-pending-first-read-once-per-stall-window-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [stall-ms (gen/choose 4000 40000)
                               steps (gen/vector step-gen 1 40)]
                  (every? (fn [[due? retried?]] (= due? retried?))
                          (expected-retries stall-ms (run-poller stall-ms steps)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest poller-never-retries-while-the-check-is-not-pending-visible-and-enabled-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [stall-ms (gen/choose 4000 40000)
                               steps (gen/vector step-gen 1 40)]
                  (every? (fn [{:keys [retried? pending? visible? enabled?]}]
                            (or (not retried?) (and pending? visible? enabled?)))
                          (run-poller stall-ms steps))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest poller-retries-a-continuously-pending-check-within-every-stall-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [stall-ms (gen/choose 4000 40000)
                               gap-ms (gen/choose 1000 8000)
                               tick-count (gen/choose 2 60)]
                  (let [steps (vec (repeat tick-count {:dt gap-ms :pending? true :visible? true
                                                       :enabled? true :account 0}))
                        retries (count (filter :retried? (run-poller stall-ms steps)))
                        elapsed (* (dec tick-count) gap-ms)]
                    (and (>= retries (quot elapsed (+ stall-ms gap-ms)))
                         (<= retries (quot elapsed stall-ms))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private spot-meta-routes
  ["/trade" "/trade/BTC" "/portfolio" "/subAccounts" "/earn"])

(defn- bootstrap-cases
  []
  (for [route (concat spot-meta-routes ["/vaults" "/leaderboard" "/staking" "/referrals"])
        spot-meta [nil fixtures/mainnet-spot-meta]
        loading? [nil false true]
        active-asset [nil "BTC"]
        active-market [nil {:coin "BTC"}]
        account-tab [nil :performance-metrics :balances]]
    {:route route :spot-meta spot-meta :loading? loading? :active-asset active-asset
     :active-market active-market :account-tab account-tab}))

(defn- expected-full-catalog-load?
  [{:keys [route spot-meta loading? active-asset active-market account-tab]}]
  (let [performance-metrics? (and (= "/portfolio" route) (not= :balances account-tab))
        market-missing? (and (some? active-asset) (nil? active-market))
        spot-meta-missing? (and (some #{route} spot-meta-routes) (nil? spot-meta) (not loading?))]
    (boolean (and (not performance-metrics?) (or market-missing? spot-meta-missing?)))))

(defn- finish-bootstrap-load
  [state {:keys [spot-meta loading? active-asset active-market]}]
  (cond-> (-> state
              (assoc-in [:asset-selector :loading?] loading?)
              (assoc-in [:spot :meta] spot-meta))
    active-asset (assoc :active-asset active-asset)
    active-market (assoc :active-market active-market)))

(defn- bootstrap-selector-phases
  [{:keys [route account-tab] :as bootstrap-case}]
  (let [store (atom (cond-> {:router {:path route}
                             :asset-selector {:loading? false}
                             :spot {:meta nil}}
                      account-tab (assoc :portfolio-ui {:account-info-tab account-tab})))
        phases (atom [])]
    (-> (startup-runtime/start-critical-bootstrap!
         {:store store
          :fetch-asset-contexts! (fn [_ _] (js/Promise.resolve :ctx))
          :fetch-asset-selector-markets!
          (fn [store* {:keys [phase]}]
            (swap! phases conj phase)
            (when (= :bootstrap phase)
              (swap! store* assoc-in [:asset-selector :loading?] true))
            (.then (js/Promise.resolve :selector)
                   (fn [result]
                     (when (= :bootstrap phase)
                       (swap! store* finish-bootstrap-load bootstrap-case))
                     result)))
          :mark-performance! (fn [_] nil)})
        (.then (fn [_] @phases)))))

(deftest bootstrap-chases-the-full-catalog-iff-the-market-or-a-needed-spot-meta-is-missing-property-test
  (async done
    (let [cases (vec (bootstrap-cases))]
      (-> (js/Promise.all (clj->js (mapv bootstrap-selector-phases cases)))
          (.then
           (fn [phase-lists]
             (let [failures (->> (map vector cases (js->clj phase-lists))
                                 (remove (fn [[bootstrap-case phases]]
                                           (= (expected-full-catalog-load? bootstrap-case)
                                              (boolean (some #{:full} phases)))))
                                 (map (fn [[bootstrap-case phases]]
                                        (assoc bootstrap-case :phases phases))))]
               (is (empty? failures) (pr-str (first failures)))
               (done))))
          (.catch
           (fn [err]
             (is false (str "Unexpected critical bootstrap error: " err))
             (done)))))))

(def ^:private runtime-retry-handler
  (let [handler-key (some (fn [[action-id handler-key]]
                            (when (= :actions/retry-hyperevm-balances action-id)
                              handler-key))
                          hyperevm-registration/action-binding-rows)]
    (get (registry-composition/runtime-action-handlers (collaborators/runtime-action-deps {}))
         handler-key)))

(deftest runtime-retry-handler-runs-the-retry-action-on-the-runtime-clock-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [address maybe-address-gen
                               spot-meta spot-meta-gen
                               loading? loading-gen
                               now-ms (gen/choose 1000 10000000)]
                  (let [state (state-with {:address address :spot-meta spot-meta :loading? loading?})]
                    (and (fn? runtime-retry-handler)
                         (= (actions/retry-hyperevm-balances state now-ms)
                            (with-redefs [platform/now-ms (constantly now-ms)]
                              (runtime-retry-handler state)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- retry-action-args-valid?
  [args]
  (try
    (contracts/assert-action-args! :actions/retry-hyperevm-balances args {:phase :test})
    true
    (catch :default _ false)))

(deftest retry-action-contract-accepts-exactly-the-argless-dispatch-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [args (gen/vector (gen/one-of [gen/small-integer gen/keyword
                                                             (gen/return {:now-ms 1})])
                                                0 3)]
                  (= (empty? args) (retry-action-args-valid? args))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private checking-text "Checking HyperEVM balances…")

(def ^:private still-checking-text "Still checking HyperEVM balances…")

(def ^:private shown-owner
  (balances/display-address (transfer-fixture/state)))

(defn- view-state
  [kind mark]
  (-> (transfer-fixture/state)
      (assoc-in [:hyperevm :balances :by-address] {})
      (with-read-kind shown-owner kind)
      (with-stalled-mark shown-owner mark)))

(defn- pending-kind?
  [kind]
  (contains? #{:none :loading} kind))

(defn- stalled-case?
  [kind mark]
  (and (pending-kind? kind) (= :same mark)))

(defn- reset-view-caches!
  []
  (hyperevm-funds/reset-hyperevm-funds-cache!)
  (derived-cache/reset-derived-cache!))

(deftest portfolio-evm-card-says-still-checking-only-for-a-stalled-check-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [kind read-kind-gen
                               mark stalled-mark-gen]
                  (reset-view-caches!)
                  (let [card (:hyperevm (funds-model/funds-locations-model
                                         (assoc-in (view-state kind mark) [:router :path] "/portfolio")
                                         {:total-equity 100 :perps-account-equity 50 :spot-account-equity 50}))]
                    (cond
                      (stalled-case? kind mark) (and (= still-checking-text (:detail card))
                                                     (true? (:checking? card)))
                      (pending-kind? kind) (and (= checking-text (:detail card))
                                                (true? (:checking? card)))
                      :else (and (not (contains? #{checking-text still-checking-text} (:detail card)))
                                 (not (:checking? card)))))))]
    (reset-view-caches!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- shown-node
  [content role]
  (let [node (hiccup/find-by-data-role content role)]
    (when (and node (not (contains? (hiccup/node-class-set node) "hidden")))
      node)))

(defn- retry-offered?
  [content role]
  (= [[:actions/retry-hyperevm-balances]]
     (get-in (shown-node content role) [1 :on :click])))

(defn- balances-panel
  [state]
  (account-info-view/account-info-panel (assoc-in state [:router :path] "/trade")))

(deftest balances-note-says-still-checking-and-offers-retry-iff-the-check-stalled-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [kind read-kind-gen
                               mark stalled-mark-gen]
                  (reset-view-caches!)
                  (let [content (balances-panel (view-state kind mark))
                        status-node (shown-node content "balances-hyperevm-status")
                        status (when status-node (str/join (hiccup/collect-strings status-node)))
                        shimmer? (contains? (hiccup/node-class-set status-node) "ho-checking-shimmer")
                        stalled? (stalled-case? kind mark)]
                    (and (= stalled? (retry-offered? content "balances-hyperevm-retry"))
                         (= stalled? (retry-offered? content "balances-hyperevm-retry-mobile"))
                         (= (pending-kind? kind) shimmer?)
                         (cond
                           stalled? (= still-checking-text status)
                           (pending-kind? kind) (= checking-text status)
                           :else (not (contains? #{checking-text still-checking-text} status)))))))]
    (reset-view-caches!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hyperevm-filtered-empty-state-says-still-checking-iff-the-check-stalled-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [kind (gen/elements [:none :loading])
                               mark stalled-mark-gen]
                  (reset-view-caches!)
                  (let [strings (-> (view-state kind mark)
                                    (assoc-in [:account-info :balances-location-filter] :hyperevm)
                                    balances-panel
                                    hiccup/collect-strings
                                    set)]
                    (if (stalled-case? kind mark)
                      (and (contains? strings still-checking-text)
                           (not (contains? strings checking-text)))
                      (and (contains? strings checking-text)
                           (not (contains? strings still-checking-text)))))))]
    (reset-view-caches!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
