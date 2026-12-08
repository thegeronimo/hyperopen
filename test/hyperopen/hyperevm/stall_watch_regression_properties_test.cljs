(ns hyperopen.hyperevm.stall-watch-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.test-support.hyperevm-transfer :as transfer-fixture]
            [hyperopen.hyperevm.domain.balances :as balances]
            [hyperopen.hyperevm.infrastructure.balance-poller :as poller]
            [hyperopen.hyperevm.test-support.fixtures :as fixtures]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.account-info.projections.hyperevm-funds :as hyperevm-funds]
            [hyperopen.views.portfolio.funds-locations :as funds-locations]))

(def ^:private accounts
  ["0x1111111111111111111111111111111111111111"
   "0x2222222222222222222222222222222222222222"])

(def ^:private surfaces-up
  [{:path "/trade" :up? true}
   {:path "/trade/BTC" :up? true}
   {:path "/portfolio" :up? true}
   {:path "/vaults" :modal-open? true :up? true}
   {:path "/portfolio/optimize" :modal-open? true :up? true}])

(def ^:private surfaces-down
  [{:path "/vaults" :up? false}
   {:path "/staking" :up? false}
   {:path "/portfolio/optimize" :up? false}
   {:path "/leaderboard" :modal-open? false :up? false}])

(def ^:private surface-gen
  (gen/frequency [[6 (gen/elements surfaces-up)]
                  [1 (gen/elements surfaces-down)]]))

(def ^:private step-gen
  (gen/hash-map :dt (gen/choose 500 9000)
                :pending? (gen/frequency [[12 (gen/return true)] [1 (gen/return false)]])
                :visible? (gen/frequency [[14 (gen/return true)] [1 (gen/return false)]])
                :enabled? (gen/frequency [[14 (gen/return true)] [1 (gen/return false)]])
                :account (gen/frequency [[14 (gen/return 0)] [1 (gen/return 1)]])
                :surface surface-gen))

(def ^:private read-success
  {:native-wei "1" :token-units {} :gas-price-wei "1"})

(defn- with-step
  [state {:keys [account surface pending?]}]
  (let [address (accounts account)
        fresh (-> state
                  (assoc-in [:wallet :address] address)
                  (assoc-in [:router :path] (:path surface))
                  (assoc-in [:funding-ui :modal :open?] (:modal-open? surface))
                  (assoc-in [:hyperevm :balances :by-address] {}))]
    (if pending?
      fresh
      (-> fresh
          (balances/apply-loading {:addresses [address] :requested-at-ms 100})
          (balances/apply-success address 100 read-success #{} 150)))))

(defn- run-poller
  [poller-opts steps]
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
     (merge {:store store
             :dispatch! (fn [_ _ actions]
                          (doseq [action actions]
                            (when (= [:actions/retry-hyperevm-balances] action)
                              (swap! retry-count inc))))
             :now-ms-fn #(deref now)
             :set-timeout-fn (fn [_ _] :timeout)
             :set-interval-fn (fn [f _] (reset! interval f) :interval)
             :clear-interval-fn (fn [_] nil)
             :visible?-fn #(deref visible?)
             :enabled?-fn #(deref enabled?)}
            poller-opts))
    (mapv (fn [step]
            (swap! now + (:dt step))
            (reset! visible? (:visible? step))
            (reset! enabled? (:enabled? step))
            (swap! store with-step step)
            (let [before @retry-count]
              (@interval)
              (assoc step :at @now :retried? (> @retry-count before))))
          steps)))

(defn- watchable?
  [{:keys [pending? visible? enabled? surface]}]
  (boolean (and pending? visible? enabled? (:up? surface))))

(defn- watch-start-ms
  [ticks index]
  (let [account (:account (nth ticks index))]
    (loop [start index]
      (let [earlier (when (pos? start) (nth ticks (dec start)))]
        (cond
          (not (and earlier (watchable? earlier) (= account (:account earlier))))
          (:at (nth ticks start))

          (:retried? earlier)
          (:at earlier)

          :else
          (recur (dec start)))))))

(deftest poller-retries-only-after-a-full-stall-window-with-a-surface-up-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [stall-ms (gen/choose 4000 30000)
                               steps (gen/vector step-gen 1 40)]
                  (let [ticks (run-poller {:check-stall-ms stall-ms} steps)]
                    (every? (fn [index]
                              (let [tick (nth ticks index)]
                                (or (not (:retried? tick))
                                    (and (watchable? tick)
                                         (>= (- (:at tick) (watch-start-ms ticks index))
                                             stall-ms)))))
                            (range (count ticks))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest poller-never-retries-a-pending-check-while-no-surface-is-up-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [stall-ms (gen/choose 4000 30000)
                               gap-ms (gen/choose 1000 8000)
                               down-surfaces (gen/vector (gen/elements surfaces-down) 2 40)
                               up-surface (gen/elements surfaces-up)]
                  (let [step (fn [surface]
                               {:dt gap-ms :pending? true :visible? true :enabled? true
                                :account 0 :surface surface})
                        back-up-ticks (inc (quot (+ stall-ms gap-ms -1) gap-ms))
                        ticks (run-poller {:check-stall-ms stall-ms}
                                          (concat (map step down-surfaces)
                                                  (repeat back-up-ticks (step up-surface))))
                        [down-ticks up-ticks] (split-at (count down-surfaces) ticks)]
                    (and (not-any? :retried? down-ticks)
                         (= [(dec back-up-ticks)]
                            (keep-indexed #(when (:retried? %2) %1) up-ticks))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest poller-without-an-injected-stall-window-retries-every-default-check-stall-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [gap-ms (gen/choose 1000 9000)
                               surfaces (gen/vector (gen/elements surfaces-up) 2 90)]
                  (let [ticks (run-poller {}
                                          (map (fn [surface]
                                                 {:dt gap-ms :pending? true :visible? true
                                                  :enabled? true :account 0 :surface surface})
                                               surfaces))
                        ticks-per-window (quot (+ balances/check-stall-ms gap-ms -1) gap-ms)]
                    (= (filter #(and (pos? %) (zero? (mod % ticks-per-window)))
                               (range (count ticks)))
                       (keep-indexed #(when (:retried? %2) %1) ticks)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private checking-text "Checking HyperEVM balances…")

(def ^:private still-checking-text "Still checking HyperEVM balances…")

(def ^:private read-kind-gen
  (gen/elements [:none :loading :error :reloading-after-error :success]))

(def ^:private stalled-mark-gen
  (gen/elements [:none :same :other]))

(def ^:private shown-owner
  (balances/display-address (transfer-fixture/state)))

(defn- with-read-kind
  [state kind]
  (let [plan {:addresses [shown-owner] :requested-at-ms 100}
        error {:message "boom" :kind :rpc}
        failed #(-> %
                    (balances/apply-loading plan)
                    (balances/apply-error shown-owner 100 error))]
    (case kind
      :none state
      :loading (balances/apply-loading state plan)
      :error (failed state)
      :reloading-after-error (balances/apply-loading (failed state)
                                                     {:addresses [shown-owner]
                                                      :requested-at-ms 200})
      :success (-> state
                   (balances/apply-loading plan)
                   (balances/apply-success shown-owner 100 read-success #{} 150)))))

(defn- view-state
  [kind mark]
  (cond-> (-> (transfer-fixture/state)
              (assoc-in [:hyperevm :balances :by-address] {})
              (with-read-kind kind))
    (= :same mark) (assoc-in [:hyperevm :stalled-address] (str/lower-case shown-owner))
    (= :other mark) (assoc-in [:hyperevm :stalled-address]
                              "0x9999999999999999999999999999999999999999")))

(defn- pending-kind?
  [kind]
  (contains? #{:none :loading} kind))

(defn- reset-view-caches!
  []
  (hyperevm-funds/reset-hyperevm-funds-cache!)
  (derived-cache/reset-derived-cache!))

(defn- shimmer-nodes
  [content]
  (hiccup/find-all-nodes content #(contains? (hiccup/node-class-set %) "ho-checking-shimmer")))

(deftest portfolio-evm-card-shimmers-its-detail-iff-the-check-is-pending-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [kind read-kind-gen
                               mark stalled-mark-gen]
                  (reset-view-caches!)
                  (let [strip (funds-locations/funds-locations-strip
                               (funds-locations/funds-locations-model
                                (assoc-in (view-state kind mark) [:router :path] "/portfolio")
                                {:total-equity 100 :perps-account-equity 50 :spot-account-equity 50}))
                        detail (hiccup/find-by-data-role strip "portfolio-funds-card-evm-detail")
                        shimmering (mapv #(str/join (hiccup/collect-strings %)) (shimmer-nodes strip))]
                    (and (some? detail)
                         (= shimmering
                            (mapv #(str/join (hiccup/collect-strings %)) (shimmer-nodes detail)))
                         (cond
                           (and (pending-kind? kind) (= :same mark)) (= [still-checking-text] shimmering)
                           (pending-kind? kind) (= [checking-text] shimmering)
                           :else (empty? shimmering))))))]
    (reset-view-caches!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private retry-roles
  ["balances-hyperevm-retry" "balances-hyperevm-retry-mobile"])

(defn- hidden-by-class?
  [node]
  (contains? (hiccup/node-class-set node) "hidden"))

(defn- nodes-with-role
  [content role]
  (hiccup/find-all-nodes content #(= role (get-in % [1 :data-role]))))

(deftest location-filtered-balances-hide-retry-and-never-shimmer-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [kind read-kind-gen
                               mark stalled-mark-gen
                               location (gen/elements [:hyperevm :hypercore])]
                  (reset-view-caches!)
                  (let [content (account-info-view/account-info-panel
                                 (-> (view-state kind mark)
                                     (assoc-in [:router :path] "/trade")
                                     (assoc-in [:account-info :balances-location-filter] location)))
                        retry-buttons (mapcat #(nodes-with-role content %) retry-roles)]
                    (and (every? hidden-by-class? retry-buttons)
                         (seq retry-buttons)
                         (empty? (shimmer-nodes content))))))]
    (reset-view-caches!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
