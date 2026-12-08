(ns hyperopen.vaults.infrastructure.persistence-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.startup.init :as startup-init]
            [hyperopen.state.app-defaults :as app-defaults]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.actions :as vault-actions]
            [hyperopen.vaults.infrastructure.persistence :as persistence]
            [hyperopen.views.vaults.detail-vm.chart-section :as chart-section]
            [hyperopen.views.vaults.detail.chart-view :as chart-view]))

(def ^:private presets
  [:day :week :month :three-month :six-month :one-year :two-year :all-time])

(def ^:private preset-gen
  (gen/elements presets))

(def ^:private stored-value-gen
  (gen/one-of [(gen/return nil)
               gen/string
               gen/string-alphanumeric
               (gen/fmap name preset-gen)
               (gen/elements ["3m" "allTime" "ALL-TIME" "1y" "garbage" ""])]))

(defn- local-storage-effect
  [effects]
  (some (fn [effect]
          (when (= :effects/local-storage-set (first effect))
            effect))
        effects))

(defn- with-local-storage
  [entries f]
  (with-redefs [platform/local-storage-get (fn [key] (get entries key))]
    (f)))

(defn- storage-after
  [effect]
  (let [[_ key value] effect]
    {key value}))

(defn- vaults-range-after-restart
  [effect]
  (let [store (atom {:vaults-ui {:snapshot-range :month}})]
    (with-local-storage (storage-after effect)
      #(vault-actions/restore-vaults-snapshot-range! store))
    (get-in @store [:vaults-ui :snapshot-range])))

(defn- portfolio-range-after-restart
  [effect]
  (let [store (atom {:portfolio-ui {:summary-time-range :month}})]
    (with-local-storage (storage-after effect)
      #(portfolio-actions/restore-portfolio-summary-time-range! store))
    (get-in @store [:portfolio-ui :summary-time-range])))

(deftest vault-snapshot-range-survives-restart-property-test
  (let [property (prop/for-all [range-key preset-gen]
                   (let [effect (local-storage-effect
                                 (vault-actions/set-vaults-snapshot-range {} range-key))]
                     (and (some? effect)
                          (= range-key (vaults-range-after-restart effect)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-snapshot-range-save-effect-round-trips-through-read-property-test
  (let [property (prop/for-all [range-key preset-gen]
                   (with-local-storage (storage-after (persistence/snapshot-range-save-effect range-key))
                     #(= range-key (persistence/read-vaults-snapshot-range))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest restored-vault-snapshot-range-is-always-a-preset-property-test
  (let [property (prop/for-all [stored stored-value-gen]
                   (let [store (atom {:vaults-ui {:snapshot-range :week}})]
                     (with-local-storage {"vaults-snapshot-range" stored}
                       #(vault-actions/restore-vaults-snapshot-range! store))
                     (contains? (set presets)
                                (get-in @store [:vaults-ui :snapshot-range]))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unset-vault-snapshot-range-restores-month-property-test
  (let [property (prop/for-all [initial preset-gen]
                   (let [store (atom {:vaults-ui {:snapshot-range initial}})]
                     (with-local-storage {}
                       #(vault-actions/restore-vaults-snapshot-range! store))
                     (= :month (get-in @store [:vaults-ui :snapshot-range]))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-summary-range-survives-restart-property-test
  (let [property (prop/for-all [range-key preset-gen]
                   (let [effect (local-storage-effect
                                 (portfolio-actions/select-portfolio-summary-time-range {} range-key))]
                     (and (some? effect)
                          (= range-key (portfolio-range-after-restart effect)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest restored-portfolio-summary-range-is-always-a-preset-property-test
  (let [property (prop/for-all [stored stored-value-gen]
                   (let [store (atom {:portfolio-ui {:summary-time-range :week}})]
                     (with-local-storage {"portfolio-summary-time-range" stored}
                       #(portfolio-actions/restore-portfolio-summary-time-range! store))
                     (contains? (set presets)
                                (get-in @store [:portfolio-ui :summary-time-range]))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest fresh-app-state-starts-from-the-persisted-ranges-property-test
  (let [property (prop/for-all [vault-range preset-gen
                                portfolio-range preset-gen]
                   (with-local-storage {"vaults-snapshot-range" (name vault-range)
                                        "portfolio-summary-time-range" (name portfolio-range)}
                     #(and (= vault-range
                              (:snapshot-range (app-defaults/default-vaults-ui-state)))
                           (= portfolio-range
                              (:summary-time-range (app-defaults/default-portfolio-ui-state))))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private timeframe-options
  @#'chart-section/chart-timeframe-options)

(def ^:private selected-timeframe-gen
  (gen/let [range-key preset-gen
            form (gen/elements [:keyword :string :padded-string])]
    {:range range-key
     :value (case form
              :keyword range-key
              :string (name range-key)
              :padded-string (str "  " (name range-key) " "))}))

(defn- rendered-timeframe-menu
  [options selected-timeframe prefix]
  (let [tree (chart-view/chart-timeframe-menu {:timeframe-options options
                                               :selected-timeframe selected-timeframe
                                               :data-role-prefix prefix})
        trigger (hiccup/find-by-data-role tree (str prefix "-trigger"))
        checked (hiccup/find-all-nodes tree #(true? (get-in % [1 :aria-checked])))]
    {:trigger-label (last (hiccup/collect-strings trigger))
     :checked (mapv (fn [node]
                      {:range (second (first (get-in node [1 :on :click])))
                       :label (first (hiccup/collect-strings node))
                       :marked? (= "ON" (last (hiccup/collect-strings node)))})
                    checked)}))

(deftest restored-vault-range-drives-the-detail-timeframe-menu-property-test
  (let [property (prop/for-all [{:keys [range value]} selected-timeframe-gen
                                options (gen/shuffle timeframe-options)
                                prefix (gen/elements ["vault-detail-timeframe" "vault-performance-timeframe"])]
                   (let [{:keys [trigger-label checked]} (rendered-timeframe-menu options value prefix)
                         expected-label (some #(when (= range (:value %)) (:label %)) options)]
                     (and (= [{:range range :label expected-label :marked? true}] checked)
                          (= expected-label trigger-label))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unset-detail-timeframe-falls-back-to-the-first-option-property-test
  (let [property (prop/for-all [options (gen/shuffle timeframe-options)
                                selected (gen/elements [nil "" "   "])]
                   (let [{:keys [trigger-label checked]} (rendered-timeframe-menu options selected "vault-detail-timeframe")
                         {:keys [value label]} (first options)]
                     (and (= [{:range value :label label :marked? true}] checked)
                          (= label trigger-label))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- ignore-call
  [& _]
  nil)

(def ^:private startup-deps
  (merge
   (zipmap [:restore-ui-font-preference!
            :restore-ui-locale-preference!
            :restore-chart-options!
            :restore-orderbook-ui!
            :restore-agent-storage-mode!
            :restore-spectate-mode-preferences!
            :restore-spectate-mode-url!
            :restore-trade-route-tab!
            :restore-active-asset!
            :restore-asset-selector-markets-cache!
            :restore-asset-selector-sort-settings!
            :restore-open-orders-sort-settings!
            :restore-funding-history-pagination-settings!
            :restore-trade-history-pagination-settings!
            :restore-order-history-pagination-settings!
            :set-on-connected-handler!
            :init-wallet!
            :init-router!
            :kick-render!
            :initialize-remote-data-streams!
            :register-icon-service-worker!
            :schedule-post-render-startup!]
           (repeat ignore-call))
   {:restore-vaults-snapshot-range! vault-actions/restore-vaults-snapshot-range!
    :restore-portfolio-summary-time-range! portfolio-actions/restore-portfolio-summary-time-range!}))

(def ^:private persisted-and-other-range-gen
  (gen/let [persisted preset-gen
            other (gen/elements (remove #{persisted} presets))]
    {:persisted persisted :other other}))

(defn- store-with-ranges
  [range-key]
  (atom {:vaults-ui {:snapshot-range range-key}
         :portfolio-ui {:summary-time-range range-key}}))

(deftest critical-startup-restore-applies-the-persisted-vault-range-property-test
  (let [property (prop/for-all [{:keys [persisted other]} persisted-and-other-range-gen]
                   (let [store (store-with-ranges other)]
                     (with-local-storage {"vaults-snapshot-range" (name persisted)}
                       #(startup-init/restore-critical-ui-state! (assoc startup-deps :store store)))
                     (= persisted (get-in @store [:vaults-ui :snapshot-range]))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest deferred-startup-restore-applies-the-persisted-portfolio-range-property-test
  (let [property (prop/for-all [{:keys [persisted other]} persisted-and-other-range-gen]
                   (let [store (store-with-ranges other)]
                     (with-local-storage {"portfolio-summary-time-range" (name persisted)}
                       #(startup-init/restore-deferred-ui-state! (assoc startup-deps :store store)))
                     (= persisted (get-in @store [:portfolio-ui :summary-time-range]))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest persisted-vault-range-wins-over-the-range-the-router-leaves-behind-property-test
  (let [property (prop/for-all [{:keys [persisted other]} persisted-and-other-range-gen]
                   (let [store (store-with-ranges persisted)
                         router-overwrites-range! (fn [store*]
                                                    (swap! store* assoc-in [:vaults-ui :snapshot-range] other))]
                     (with-local-storage {"vaults-snapshot-range" (name persisted)}
                       #(startup-init/initialize-systems!
                         (assoc startup-deps
                                :store store
                                :init-router! router-overwrites-range!)))
                     (= persisted (get-in @store [:vaults-ui :snapshot-range]))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
