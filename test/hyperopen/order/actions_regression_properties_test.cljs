(ns hyperopen.order.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [nexus.registry :as nxr]
            [hyperopen.asset-selector.actions :as asset-actions]
            [replicant.core :as replicant-core]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.runtime.effect-order-contract :as effect-order-contract]
            [hyperopen.state.trading :as trading]
            [hyperopen.system :as app-system]
            [hyperopen.views.trading-chart.actions :as chart-actions]))

(def ^:private wallet-address
  "0x1111111111111111111111111111111111111111")

(defn- apply-projection-effects
  [state effects]
  (reduce (fn [state* [effect-id & args]]
            (case effect-id
              :effects/save (let [[path value] args] (assoc-in state* path value))
              :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value))
                                         state*
                                         (first args))
              state*))
          state
          effects))

(defn- effects-with-id
  [effect-id effects]
  (filterv #(= effect-id (first %)) effects))

(def ^:private size-unit-flag-path
  [:order-form-ui :size-unit-dropdown-open?])

(def ^:private optional-flag-gen
  (gen/one-of [(gen/return ::absent) gen/boolean]))

(def ^:private order-form-ui-gen
  (gen/let [size-unit-open optional-flag-gen
            pro-open gen/boolean
            tif-open gen/boolean
            price-focused gen/boolean]
    (cond-> {:pro-order-type-dropdown-open? pro-open
             :tif-dropdown-open? tif-open
             :price-input-focused? price-focused}
      (not= ::absent size-unit-open) (assoc :size-unit-dropdown-open? size-unit-open))))

(defn- ticket-state
  [order-form-ui]
  {:active-asset "BTC"
   :active-market {:coin "BTC" :market-type :perp}
   :asset-contexts {:BTC {:idx 0}}
   :order-form (trading/default-order-form)
   :order-form-ui order-form-ui})

(def ^:private dropdown-key-gen
  (gen/one-of [(gen/return "Escape")
               (gen/elements ["Enter" "ArrowDown" "ArrowUp" "Tab" " " "escape" "Esc"])
               gen/string-alphanumeric]))

(deftest size-unit-dropdown-toggle-is-an-involution-and-close-always-closes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ui order-form-ui-gen
                               key dropdown-key-gen]
                  (let [state (ticket-state ui)
                        open? (boolean (:size-unit-dropdown-open? ui))
                        once (apply-projection-effects state (order-actions/toggle-size-unit-dropdown state))
                        twice (apply-projection-effects once (order-actions/toggle-size-unit-dropdown once))
                        closed (apply-projection-effects state (order-actions/close-size-unit-dropdown state))
                        keydown-effects (order-actions/handle-size-unit-dropdown-keydown state key)]
                    (and (= (not open?) (get-in once size-unit-flag-path))
                         (= open? (get-in twice size-unit-flag-path))
                         (false? (get-in closed size-unit-flag-path))
                         (if (= "Escape" key)
                           (false? (get-in (apply-projection-effects state keydown-effects)
                                           size-unit-flag-path))
                           (= [] keydown-effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private size-context-change-gen
  (gen/one-of [(gen/fmap (fn [mode] [:size-mode mode])
                         (gen/elements [:quote :base "quote" "base" nil]))
               (gen/fmap (fn [mode] [:entry-mode mode])
                         (gen/elements [:market :limit :pro]))
               (gen/fmap (fn [order-type] [:pro-type order-type])
                         (gen/elements [:scale :stop-limit :stop-market :take-limit :take-market :twap]))]))

(defn- apply-size-context-change
  [state [kind value]]
  (case kind
    :size-mode (order-actions/set-order-size-input-mode state value)
    :entry-mode (order-actions/select-order-entry-mode state value)
    :pro-type (order-actions/select-pro-order-type state value)))

(deftest size-mode-and-order-type-changes-always-close-size-unit-dropdown-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ui order-form-ui-gen
                               change size-context-change-gen]
                  (let [state (ticket-state (assoc ui :size-unit-dropdown-open? true))
                        next-state (apply-projection-effects state (apply-size-context-change state change))]
                    (false? (get-in next-state size-unit-flag-path)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cancel-coins
  {"BTC" 0 "ETH" 1 "SOL" 5})

(def ^:private cancel-order-gen
  (gen/let [coin (gen/elements (keys cancel-coins))
            oid (gen/choose 1 100000)
            oid-value (gen/elements [oid (str oid)])]
    {:coin coin :oid oid-value}))

(def ^:private prior-pending-gen
  (gen/let [oids (gen/vector (gen/choose 1 100000) 0 4)
            shape (gen/elements [:absent :set :vector :list])]
    (case shape
      :absent nil
      :set (set oids)
      :vector (vec oids)
      :list (apply list oids))))

(defn- ready-cancel-state
  [prior-pending]
  (cond-> {:wallet {:connected? true
                    :address wallet-address
                    :agent {:status :ready}}
           :asset-contexts (into {} (map (fn [[coin idx]] [(keyword coin) {:idx idx}]) cancel-coins))
           :orders {:cancel-error "previous failure"}}
    (some? prior-pending) (assoc-in [:orders :pending-cancel-oids] prior-pending)))

(defn- order-oid
  [order]
  (js/parseInt (str (:oid order)) 10))

(defn- cancel-projection-holds?
  [action-id state orders effects]
  (let [api-effects (effects-with-id :effects/api-cancel-order effects)
        projected (apply-projection-effects state effects)
        expected-pending (into (set (get-in state [:orders :pending-cancel-oids]))
                               (map order-oid orders))
        request (second (first api-effects))]
    (and (= 1 (count api-effects))
         (= (last effects) (first api-effects))
         (every? #(contains? #{:effects/save :effects/save-many} (first %)) (butlast effects))
         (= effects (effect-order-contract/assert-action-effect-order! action-id effects {:phase :test}))
         (= expected-pending (get-in projected [:orders :pending-cancel-oids]))
         (set? (get-in projected [:orders :pending-cancel-oids]))
         (nil? (get-in projected [:orders :cancel-error]))
         (= (set (map order-oid orders))
            (set (map :o (get-in request [:action :cancels])))))))

(deftest ready-cancel-projects-pending-oids-before-the-cancel-request-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [order cancel-order-gen
                               visible-orders (gen/vector cancel-order-gen 1 4)
                               prior-pending prior-pending-gen]
                  (let [state (ready-cancel-state prior-pending)]
                    (and (cancel-projection-holds? :actions/cancel-order
                                                   state
                                                   [order]
                                                   (order-actions/cancel-order state order))
                         (cancel-projection-holds? :actions/cancel-visible-open-orders
                                                   state
                                                   visible-orders
                                                   (order-actions/cancel-visible-open-orders state visible-orders))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-cancel-without-view-dispatch-routes-through-runtime-store-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [order cancel-order-gen
                               view-dispatch? gen/boolean]
                  (let [runtime-calls (atom [])
                        view-calls (atom [])
                        view-dispatch (fn [event actions] (swap! view-calls conj [event actions]))]
                    (with-redefs [nxr/dispatch (fn [store event actions]
                                                 (swap! runtime-calls conj [store event actions]))]
                      (binding [replicant-core/*dispatch* (when view-dispatch? view-dispatch)]
                        (chart-actions/dispatch-chart-cancel-order! order)))
                    (let [expected-event {:replicant/trigger :chart-order-overlay-cancel}
                          expected-actions [[:actions/cancel-order order]]]
                      (if view-dispatch?
                        (and (= [[expected-event expected-actions]] @view-calls)
                             (empty? @runtime-calls))
                        (and (= [[app-system/store expected-event expected-actions]] @runtime-calls)
                             (empty? @view-calls)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private agent-status-gen
  (gen/elements [:locked :unlocking :ready nil :error :not-ready]))

(def ^:private limit-order-form-gen
  (gen/let [side (gen/elements [:buy :sell])
            size (gen/choose 1 40)
            price (gen/choose 90 110)
            order-type (gen/elements [:limit :market])]
    (assoc (trading/default-order-form)
           :type order-type
           :side side
           :size (str size)
           :price (str price))))

(defn- submit-state
  [form agent-status]
  {:active-asset "BTC"
   :active-market {:coin "BTC" :market-type :perp}
   :asset-contexts {:BTC {:idx 0}}
   :trading-settings {:confirm-open-orders? false}
   :wallet {:connected? true
            :address wallet-address
            :agent (cond-> {:storage-mode :local
                            :local-protection-mode :passkey}
                     (some? agent-status) (assoc :status agent-status))}
   :orderbooks {"BTC" {:bids [{:px "99"}]
                       :asks [{:px "101"}]}}
   :order-form form})

(defn- unlock-replay-request
  [unlock-effect]
  (let [[[action-id request]] (get-in unlock-effect [1 :after-success-actions])]
    (when (= :actions/submit-unlocked-order-request action-id)
      request)))

(defn- ready-submit-request
  [form]
  (some (fn [[effect-id payload]]
          (case effect-id
            :effects/api-submit-order payload
            :effects/confirm-api-submit-order (:request payload)
            nil))
        (order-actions/submit-order (submit-state form :ready))))

(deftest locked-submit-starts-passkey-unlock-and-replays-the-ready-request-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [form limit-order-form-gen
                               agent-status agent-status-gen]
                  (let [state (submit-state form agent-status)
                        effects (order-actions/submit-order state)
                        unlock-effects (effects-with-id :effects/unlock-agent-trading effects)
                        projected (apply-projection-effects state effects)
                        ready-request (ready-submit-request form)]
                    (and (map? ready-request)
                         (case agent-status
                           :locked (and (= 1 (count unlock-effects))
                                        (= :unlocking (get-in projected [:wallet :agent :status]))
                                        (nil? (get-in projected [:order-form-runtime :error]))
                                        (= ready-request (unlock-replay-request (first unlock-effects)))
                                        (empty? (effects-with-id :effects/api-submit-order effects)))
                           :unlocking (and (empty? unlock-effects)
                                           (string? (get-in projected [:order-form-runtime :error])))
                           (empty? unlock-effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private submit-request-gen
  (gen/let [asset (gen/choose 0 20)
            size (gen/choose 1 40)
            buy? gen/boolean]
    {:action {:type "order"
              :orders [{:a asset :b buy? :p "100" :s (str size) :r false :t {:limit {:tif "Gtc"}}}]
              :grouping "na"}}))

(deftest api-submit-order-with-locked-agent-dispatches-unlock-exactly-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [request submit-request-gen
                               agent-status (gen/elements [:locked :unlocking nil :error :not-ready])
                               prior-error (gen/elements [nil "old error"])]
                  (let [store (atom {:wallet {:address wallet-address
                                              :agent {:status agent-status}}
                                     :order-form-runtime {:submitting? false
                                                          :error prior-error}
                                     :ui {:toast nil}})
                        dispatched (atom [])
                        submitting-seen (atom false)
                        toasts (atom [])]
                    (add-watch store ::submitting
                               (fn [_ _ _ new-state]
                                 (when (true? (get-in new-state [:order-form-runtime :submitting?]))
                                   (reset! submitting-seen true))))
                    (order-effects/api-submit-order {:dispatch! (fn [_store _event actions]
                                                                  (swap! dispatched conj actions))
                                                     :exchange-response-error (fn [resp] (pr-str resp))
                                                     :runtime-error-message (fn [err] (str err))
                                                     :show-toast! (fn [_store kind message]
                                                                    (swap! toasts conj [kind message]))}
                                                    nil
                                                    store
                                                    request)
                    (and (false? @submitting-seen)
                         (if (= :locked agent-status)
                           (and (= [[[:actions/unlock-agent-trading
                                      {:after-success-actions [[:actions/submit-unlocked-order-request request]]}]]]
                                   @dispatched)
                                (nil? (get-in @store [:order-form-runtime :error]))
                                (empty? @toasts))
                           (empty? @dispatched))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private outcome-market-gen
  (gen/let [side-count (gen/choose 2 5)
            outcome-id (gen/choose 10 900)
            aliases? gen/boolean
            marks (gen/vector (gen/choose 1 99) side-count)]
    (let [coins (mapv #(str "#" (+ (* 10 outcome-id) %)) (range side-count))
          sides (mapv (fn [idx coin mark]
                        {:side-index idx
                         :side-name (str "Side " idx)
                         :coin coin
                         :asset-id (+ 100000000 (* 10 outcome-id) idx)
                         :mark (/ mark 100)})
                      (range side-count)
                      coins
                      marks)]
      (cond-> {:key (str "outcome:" outcome-id)
               :coin (first coins)
               :market-type :outcome
               :outcome-sides sides
               :outcome-subscription-coins coins}
        aliases? (assoc :outcome-side-aliases
                        (into {}
                              (map (fn [idx coin]
                                     [coin {:outcome-id outcome-id
                                            :side-index idx
                                            :sibling-coins coins}])
                                   (range side-count)
                                   coins)))))))

(def ^:private outcome-switch-gen
  (gen/let [market outcome-market-gen
            active-pick gen/nat
            target-pick gen/nat
            target-format (gen/elements [:int :string :decimal-string])]
    (let [side-count (count (:outcome-sides market))]
      {:market market
       :active (mod active-pick side-count)
       :target (mod target-pick side-count)
       :target-format target-format})))

(defn- outcome-state
  [market active]
  (let [active-coin (get-in market [:outcome-sides active :coin])]
    {:active-asset active-coin
     :selected-asset active-coin
     :active-market (assoc market :coin active-coin)
     :asset-selector {:market-by-key {(:key market) market}}
     :order-form (assoc (trading/default-order-form)
                        :type :limit
                        :side :buy
                        :outcome-side active)}))

(defn- side-value
  [target target-format]
  (case target-format
    :int target
    :string (str target)
    :decimal-string (str target ".0")))

(defn- switched-to-side?
  [state effects target-coin target]
  (let [projected (apply-projection-effects state effects)]
    (and (= target-coin (:active-asset projected))
         (= target-coin (:selected-asset projected))
         (= target-coin (get-in projected [:active-market :coin]))
         (= target (get-in projected [:active-market :outcome-side-index]))
         (= target (get-in projected [:order-form :outcome-side]))
         (some? (some #{[:effects/subscribe-active-asset target-coin]} effects)))))

(deftest selecting-an-outcome-side-coin-switches-market-and-form-side-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market active target]} outcome-switch-gen]
                  (let [state (outcome-state market active)
                        target-coin (get-in market [:outcome-sides target :coin])]
                    (switched-to-side? state
                                       (asset-actions/select-asset state target-coin)
                                       target-coin
                                       target))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest outcome-side-form-update-switches-active-side-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market active target target-format]} outcome-switch-gen]
                  (let [state (outcome-state market active)
                        target-coin (get-in market [:outcome-sides target :coin])]
                    (switched-to-side? state
                                       (order-actions/update-order-form state
                                                                        [:outcome-side]
                                                                        (side-value target target-format))
                                       target-coin
                                       target))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
