(ns hyperopen.views.account-info.projections.balances-named-dex-regression-properties-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.effects :as funding-effects]
            [hyperopen.funding.domain.availability :as availability]
            [hyperopen.funding.domain.policy :as funding-policy]
            [hyperopen.schema.contracts.action-args :as action-args]
            [hyperopen.schema.contracts.funding-action-args :as funding-action-args]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity.metrics :as equity-metrics]
            [hyperopen.views.account-info.derived-cache :as derived-cache]
            [hyperopen.views.account-info.projections.balances :as balances]
            [hyperopen.views.account-info.tabs.balances.desktop :as balances-desktop]
            [hyperopen.views.account-info.tabs.balances.mobile :as balances-mobile]
            [hyperopen.views.account-info.tabs.balances.shared :as balances-shared]
            [hyperopen.views.account-info.vm :as vm]))

(defn- cents->text
  [cents]
  (let [whole (quot cents 100)
        fraction (mod cents 100)]
    (str whole "." (when (< fraction 10) "0") fraction)))

(defn- close-to?
  [actual expected]
  (and (number? actual)
       (<= (js/Math.abs (- actual expected)) (* 1e-9 (max 1 (js/Math.abs expected))))))

(def ^:private dex-name-gen
  (gen/fmap (fn [chars]
              (let [dex (apply str chars)]
                (if (= "spot" dex) "spotx" dex)))
            (gen/vector (gen/elements (vec "abcdefghijklmnopqrstuvwxyz")) 1 6)))

(def ^:private hex-gen
  (fn [n] (gen/fmap #(apply str %) (gen/vector (gen/elements (vec "0123456789abcdef")) n))))

(defn- dex-clearinghouse
  [{:keys [account-cents margin-cents withdrawable-cents]}]
  {:withdrawable (cents->text withdrawable-cents)
   :marginSummary {:accountValue (cents->text account-cents)
                   :totalMarginUsed (cents->text margin-cents)}})

(def ^:private dex-bucket-gen
  (gen/let [account-cents (gen/choose 0 100000000)
            margin-pct (gen/choose 0 100)
            withdrawable-cents (gen/choose 0 100000000)]
    {:account-cents account-cents
     :margin-cents (quot (* account-cents margin-pct) 100)
     :withdrawable-cents withdrawable-cents}))

(def ^:private dex-buckets-gen
  (gen/map dex-name-gen dex-bucket-gen {:max-elements 3}))

(def ^:private account-gen
  (gen/elements [nil {:mode :classic} {:mode :unified}]))

(defn- balances-inputs
  [buckets default-cents spot-usdc-cents]
  {:webdata2 {:clearinghouseState {:withdrawable "0.0"
                                   :marginSummary {:accountValue (cents->text default-cents)
                                                   :totalMarginUsed "0.0"}}}
   :spot-data {:meta {:tokens [{:index 0 :name "USDC"}] :universe []}
               :clearinghouse-state {:balances [{:coin "USDC" :token 0
                                                 :total (cents->text spot-usdc-cents)
                                                 :hold "0"}]}}
   :perp-dex-states (into {} (map (fn [[dex bucket]] [dex (dex-clearinghouse bucket)])) buckets)})

(defn- visible-dexes
  [buckets]
  (set (keep (fn [[dex {:keys [account-cents margin-cents]}]]
               (when (or (pos? account-cents) (not= account-cents margin-cents))
                 dex))
             buckets)))

(defn- named-dex-rows
  [rows]
  (filter #(seq (:transfer-dex %)) rows))

(deftest named-dex-collateral-gets-one-transferable-row-per-dex-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [buckets dex-buckets-gen
                               account account-gen
                               default-cents (gen/choose 1 100000000)
                               spot-usdc-cents (gen/choose 1 100000000)]
                  (let [{:keys [webdata2 spot-data perp-dex-states]} (balances-inputs buckets default-cents spot-usdc-cents)
                        rows (balances/build-balance-rows webdata2 spot-data account nil perp-dex-states)
                        dex-rows (named-dex-rows rows)
                        perps-row (some #(when (= "perps-usdc" (:key %)) %) rows)
                        spot-usdc-row (some #(when (= "USDC (Spot)" (:coin %)) %) rows)]
                    (if (= :unified (:mode account))
                      (empty? dex-rows)
                      (and (= (visible-dexes buckets) (set (map :transfer-dex dex-rows)))
                           (= (count dex-rows) (count (set (map :transfer-dex dex-rows))))
                           (every? (fn [{:keys [transfer-dex] :as row}]
                                     (let [{:keys [account-cents margin-cents]} (get buckets transfer-dex)]
                                       (and (= (str transfer-dex ":USDC") (:selection-coin row))
                                            (false? (:transfer-to-perp? row))
                                            (close-to? (:total-balance row) (/ account-cents 100))
                                            (close-to? (:available-balance row) (/ (- account-cents margin-cents) 100))
                                            (balances-shared/transfer-enabled? row)
                                            (= "Transfer to Spot" (balances-shared/balance-row-transfer-label row)))))
                                   dex-rows)
                           (= "" (:transfer-dex perps-row))
                           (false? (:transfer-to-perp? perps-row))
                           (= "" (:transfer-dex spot-usdc-row))
                           (true? (:transfer-to-perp? spot-usdc-row)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- saved-funding-modal
  [effects]
  (some (fn [effect]
          (when (and (vector? effect)
                     (= :effects/save (first effect))
                     (= [:funding-ui :modal] (second effect)))
            (nth effect 2)))
        effects))

(defn- sync-thenable
  [value]
  (letfn [(resolved [v]
            #js {:then (fn [f] (resolved (f v)))
                 :catch (fn [_] (resolved v))})]
    (resolved value)))

(def ^:private named-dex-transfer-case-gen
  (gen/let [dex dex-name-gen
            bucket-cents (gen/choose 1 100000000)
            spot-cents (gen/choose 1 100000000)
            to-perp? gen/boolean
            amount-pct (gen/choose 1 100)
            wallet (hex-gen 40)
            token-id (hex-gen 32)]
    (let [max-cents (if to-perp? spot-cents bucket-cents)
          amount-cents (max 1 (quot (* max-cents amount-pct) 100))
          state {:wallet {:address (str "0x" wallet)}
                 :account {:mode :classic}
                 :spot {:meta {:tokens [{:index 0 :name "USDC" :tokenId (str "0x" token-id)}] :universe []}
                        :clearinghouse-state {:balances [{:coin "USDC" :token 0
                                                          :total (cents->text spot-cents)
                                                          :hold "0"}]}}
                 :webdata2 {:clearinghouseState {:withdrawable "0.0"
                                                 :marginSummary {:accountValue "0.0" :totalMarginUsed "0.0"}}}
                 :perp-dex-clearinghouse {dex (dex-clearinghouse {:account-cents bucket-cents
                                                                  :margin-cents 0
                                                                  :withdrawable-cents bucket-cents})}
                 :funding-ui {:modal (funding-actions/default-funding-modal-state)}}]
      {:dex dex
       :to-perp? to-perp?
       :state state
       :max (/ max-cents 100)
       :amount (/ amount-cents 100)
       :amount-text (cents->text amount-cents)
       :wallet (str "0x" wallet)
       :wire-token (str "USDC:0x" token-id)})))

(defn- transfer-context-for
  [{:keys [dex to-perp? state]}]
  (if to-perp?
    {:dex dex :to-perp? true}
    (let [rows (balances/build-balance-rows (:webdata2 state) (:spot state) (:account state) nil
                                            (:perp-dex-clearinghouse state))
          row (some #(when (= dex (:transfer-dex %)) %) rows)
          [action-id _ _ context] (when row (balances-shared/balance-row-transfer-action row))]
      (when (= :actions/open-funding-transfer-modal action-id)
        context))))

(defn- submitted-transfer-kinds
  [state request]
  (let [calls (atom [])]
    (funding-effects/api-submit-funding-transfer!
     {:store (atom state)
      :request request
      :dispatch! (fn [& _] nil)
      :show-toast! (fn [& _] nil)
      :submit-send-asset! (fn [_ _ _]
                            (swap! calls conj :send-asset)
                            (sync-thenable {:status "ok"}))
      :submit-usd-class-transfer! (fn [_ _ _]
                                    (swap! calls conj :usd-class-transfer)
                                    (sync-thenable {:status "ok"}))})
    @calls))

(deftest named-dex-transfer-moves-usdc-between-spot-and-that-dex-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [dex to-perp? state max amount amount-text wallet wire-token] :as case*}
                               named-dex-transfer-case-gen]
                  (let [context (transfer-context-for case*)
                        modal (assoc (saved-funding-modal
                                      (funding-actions/open-funding-transfer-modal state nil nil context))
                                     :amount-input amount-text)
                        preview (funding-policy/transfer-preview state modal)
                        action (get-in preview [:request :action])]
                    (and (= {:dex dex :to-perp? to-perp?} context)
                         (s/valid? ::funding-action-args/funding-transfer-open-args [:bounds nil context])
                         (s/valid? (get action-args/action-args-spec-by-id :actions/open-funding-transfer-modal)
                                   [{:left 0 :top 0} nil context])
                         (= dex (:transfer-dex modal))
                         (= to-perp? (:to-perp? modal))
                         (close-to? (availability/transfer-max-amount state modal) max)
                         (true? (:ok? preview))
                         (= "sendAsset" (:type action))
                         (= (if to-perp? "spot" dex) (:sourceDex action))
                         (= (if to-perp? dex "spot") (:destinationDex action))
                         (= wire-token (:token action))
                         (= wallet (:destination action))
                         (= "" (:fromSubAccount action))
                         (close-to? (js/parseFloat (:amount action)) amount)
                         (= [:send-asset] (submitted-transfer-kinds (assoc-in state [:funding-ui :modal] modal)
                                                                    (:request preview)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- vm-state
  [buckets account default-cents spot-usdc-cents]
  (let [{:keys [webdata2 spot-data perp-dex-states]} (balances-inputs buckets default-cents spot-usdc-cents)]
    {:account-info {:selected-tab :balances}
     :webdata2 webdata2
     :orders {:open-orders [] :open-orders-snapshot [] :open-orders-snapshot-by-dex {} :order-history []}
     :spot spot-data
     :account account
     :perp-dex-clearinghouse perp-dex-states}))

(deftest balances-tab-count-and-rows-include-named-dex-collateral-property-test
  (let [result (tc/quick-check
                80
                (prop/for-all [buckets dex-buckets-gen
                               account (gen/elements [nil {:mode :classic}])
                               default-cents (gen/choose 1 100000000)
                               spot-usdc-cents (gen/choose 1 100000000)]
                  (vm/reset-account-info-vm-cache!)
                  (let [view-model (vm/account-info-vm (vm-state buckets account default-cents spot-usdc-cents))
                        rows (:balance-rows view-model)]
                    (and (= (visible-dexes buckets) (set (map :transfer-dex (named-dex-rows rows))))
                         (= (count rows) (get-in view-model [:tab-counts :balances]))))))]
    (vm/reset-account-info-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest memoized-balance-rows-follow-named-dex-state-changes-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [first-buckets dex-buckets-gen
                               second-buckets dex-buckets-gen
                               default-cents (gen/choose 1 100000000)
                               spot-usdc-cents (gen/choose 1 100000000)]
                  (derived-cache/reset-derived-cache!)
                  (let [{:keys [webdata2 spot-data]} (balances-inputs {} default-cents spot-usdc-cents)
                        account {:mode :classic}
                        market-by-key {}
                        states-a (:perp-dex-states (balances-inputs first-buckets default-cents spot-usdc-cents))
                        states-b (:perp-dex-states (balances-inputs second-buckets default-cents spot-usdc-cents))]
                    (derived-cache/memoized-balance-rows webdata2 spot-data account market-by-key states-a)
                    (= (balances/build-balance-rows webdata2 spot-data account market-by-key states-b)
                       (derived-cache/memoized-balance-rows webdata2 spot-data account market-by-key states-b)))))]
    (derived-cache/reset-derived-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- clickable-with-text
  [node text]
  (hiccup/find-first-node node #(and (contains? (hiccup/direct-texts %) text)
                                     (some? (get-in % [1 :on :click])))))

(deftest named-dex-rows-render-transfer-to-spot-controls-for-their-dex-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [buckets dex-buckets-gen
                               default-cents (gen/choose 1 100000000)
                               spot-usdc-cents (gen/choose 1 100000000)]
                  (let [{:keys [webdata2 spot-data perp-dex-states]} (balances-inputs buckets default-cents spot-usdc-cents)
                        rows (balances/build-balance-rows webdata2 spot-data {:mode :classic} nil perp-dex-states)]
                    (every? (fn [{:keys [transfer-dex key] :as row}]
                              (let [expected [[:actions/open-funding-transfer-modal
                                               :event.currentTarget/bounds
                                               nil
                                               {:dex transfer-dex :to-perp? false}]]
                                    desktop (clickable-with-text (balances-desktop/balance-row row {}) "Transfer")
                                    mobile (clickable-with-text (balances-mobile/mobile-balance-card key row {}) "Transfer to Spot")]
                                (and (= expected (get-in desktop [1 :on :click]))
                                     (= expected (get-in mobile [1 :on :click])))))
                            (named-dex-rows rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-equity-portfolio-value-counts-named-dex-collateral-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [buckets dex-buckets-gen
                               default-cents (gen/choose 1 100000000)
                               spot-usdc-cents (gen/choose 1 100000000)]
                  (vm/reset-account-info-vm-cache!)
                  (equity-metrics/reset-account-equity-metrics-cache!)
                  (let [metrics (equity-metrics/account-equity-metrics
                                 (vm-state buckets {:mode :classic} default-cents spot-usdc-cents))
                        named-cents (reduce + 0 (map :account-cents (vals buckets)))]
                    (close-to? (:portfolio-value metrics)
                               (/ (+ default-cents spot-usdc-cents named-cents) 100)))))]
    (vm/reset-account-info-vm-cache!)
    (equity-metrics/reset-account-equity-metrics-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private default-route-case-gen
  (gen/let [alias (gen/elements [nil "" "  " "spot" "SPOT" " Spot "])
            named-dex dex-name-gen
            named-cents (gen/choose 1 100000000)
            default-cents (gen/choose 1 100000000)
            spot-cents (gen/choose 1 100000000)
            to-perp? gen/boolean
            amount-pct (gen/choose 1 100)
            wallet (hex-gen 40)]
    (let [max-cents (if to-perp? spot-cents default-cents)
          amount-cents (max 1 (quot (* max-cents amount-pct) 100))]
      {:context (cond-> {:to-perp? to-perp?} (some? alias) (assoc :dex alias))
       :to-perp? to-perp?
       :max (/ max-cents 100)
       :amount (/ amount-cents 100)
       :amount-text (cents->text amount-cents)
       :state {:wallet {:address (str "0x" wallet)}
               :account {:mode :classic}
               :spot {:meta {:tokens [{:index 0 :name "USDC"}] :universe []}
                      :clearinghouse-state {:balances [{:coin "USDC" :token 0
                                                        :total (cents->text spot-cents)
                                                        :hold "0"}]}}
               :webdata2 {:clearinghouseState {:withdrawable (cents->text default-cents)
                                               :marginSummary {:accountValue (cents->text default-cents)
                                                               :totalMarginUsed "0.0"}}}
               :perp-dex-clearinghouse {named-dex (dex-clearinghouse {:account-cents named-cents
                                                                      :margin-cents 0
                                                                      :withdrawable-cents named-cents})}
               :funding-ui {:modal (funding-actions/default-funding-modal-state)}}})))

(deftest default-perps-transfer-stays-usd-class-transfer-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [context to-perp? state max amount amount-text]} default-route-case-gen]
                  (let [modal (assoc (saved-funding-modal
                                      (funding-actions/open-funding-transfer-modal state nil nil context))
                                     :amount-input amount-text)
                        preview (funding-policy/transfer-preview state modal)
                        action (get-in preview [:request :action])]
                    (and (close-to? (availability/transfer-max-amount state modal) max)
                         (true? (:ok? preview))
                         (= "usdClassTransfer" (:type action))
                         (= to-perp? (:toPerp action))
                         (close-to? (js/parseFloat (:amount action)) amount)
                         (= [:usd-class-transfer]
                            (submitted-transfer-kinds (assoc-in state [:funding-ui :modal] modal)
                                                      (:request preview)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private non-usdc-coin-gen
  (gen/fmap (fn [[head tail]] (apply str head tail))
            (gen/tuple (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTVWXYZ"))
                       (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")) 0 6))))

(defn- transfer-dispatching-node
  [node]
  (hiccup/find-first-node node (fn [candidate]
                                 (let [click (get-in candidate [1 :on :click])]
                                   (and (sequential? click)
                                        (some #(and (vector? %)
                                                    (= :actions/open-funding-transfer-modal (first %)))
                                              click))))))

(deftest non-usdc-spot-rows-never-offer-perps-transfer-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [buckets dex-buckets-gen
                               coin non-usdc-coin-gen
                               total-cents (gen/choose 1 100000000)
                               default-cents (gen/choose 1 100000000)
                               spot-usdc-cents (gen/choose 1 100000000)]
                  (let [{:keys [webdata2 spot-data perp-dex-states]} (balances-inputs buckets default-cents spot-usdc-cents)
                        spot-data (update-in spot-data [:clearinghouse-state :balances] conj
                                             {:coin coin :token 7 :total (cents->text total-cents) :hold "0"})
                        rows (balances/build-balance-rows webdata2 spot-data {:mode :classic} nil perp-dex-states)
                        row (some #(when (= coin (:selection-coin %)) %) rows)]
                    (and (some? row)
                         (not (balances-shared/transfer-enabled? row))
                         (nil? (clickable-with-text (balances-desktop/balance-row row {}) "Transfer"))
                         (nil? (transfer-dispatching-node
                                (balances-mobile/mobile-balance-card (:key row) row {})))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
