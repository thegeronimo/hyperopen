(ns hyperopen.views.active-asset.vm-regression-properties-test
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.market-live-projection :as market-live-projection]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.active-asset-view :as active-asset-view]
            [hyperopen.views.active-asset.vm :as vm]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade-view.layout-state :as layout-state]))

(def ^:private oi-candidate-gen
  (gen/one-of [(gen/return nil)
               (gen/return 0)
               (gen/double* {:infinite? false :NaN? false :min -1e6 :max -0.001})
               (gen/double* {:infinite? false :NaN? false :min 0.001 :max 1e6})]))

(def ^:private mark-gen
  (gen/double* {:infinite? false :NaN? false :min 0.01 :max 1.0}))

(defn- first-positive
  [candidates]
  (first (filter #(and (number? %) (pos? %)) candidates)))

(defn- panel-state
  [market ctx coin]
  {:active-asset coin
   :now-ms 1777751495000
   :active-market market
   :active-assets {:contexts {coin ctx}}
   :asset-selector {:visible-dropdown nil
                    :missing-icons #{}
                    :loaded-icons #{}
                    :market-by-key {(:key market) market}}
   :funding-ui {:tooltip {}}
   :trade-ui {:mobile-asset-details-open? false}})

(defn- row-vm
  [market ctx coin]
  (:row-vm (vm/active-asset-panel-vm (panel-state market ctx coin))))

(def ^:private outcome-scenario-gen
  (gen/let [ctx-oi oi-candidate-gen
            market-oi oi-candidate-gen
            supply-yes oi-candidate-gen
            supply-no oi-candidate-gen
            mark mark-gen]
    {:ctx-oi ctx-oi
     :market-oi market-oi
     :supplies [supply-yes supply-no]
     :mark mark}))

(defn- outcome-market
  [{:keys [market-oi supplies mark]}]
  (cond-> {:key "outcome:0"
           :coin "#0"
           :symbol "BTC above 78213 on May 3 at 2:00 AM?"
           :title "BTC above 78213 on May 3 at 2:00 AM?"
           :market-type :outcome
           :mark mark
           :expiry-ms 1777788000000
           :outcome-sides (mapv (fn [coin supply]
                                  (cond-> {:coin coin}
                                    (some? supply) (assoc :circulatingSupply supply)))
                                ["#0" "#1"]
                                supplies)}
    (some? market-oi) (assoc :openInterest market-oi)))

(defn- outcome-ctx
  [{:keys [ctx-oi mark]}]
  (cond-> {:coin "#0" :mark mark}
    (some? ctx-oi) (assoc :openInterest ctx-oi)))

(deftest outcome-open-interest-takes-first-positive-source-unscaled-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario outcome-scenario-gen]
                  (let [vm* (row-vm (outcome-market scenario) (outcome-ctx scenario) "#0")
                        expected (first-positive (concat [(:ctx-oi scenario) (:market-oi scenario)]
                                                         (:supplies scenario)))]
                    (= expected (:open-interest-usd vm*)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-open-interest-is-always-absent-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [ctx-oi oi-candidate-gen
                               market-oi oi-candidate-gen
                               mark mark-gen]
                  (let [market (cond-> {:key "spot:@1" :coin "@1" :symbol "HYPE/USDC"
                                        :base "HYPE" :market-type :spot :mark mark}
                                 (some? market-oi) (assoc :openInterest market-oi))
                        ctx (cond-> {:coin "@1" :mark mark}
                              (some? ctx-oi) (assoc :openInterest ctx-oi))]
                    (nil? (:open-interest-usd (row-vm market ctx "@1"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-open-interest-is-contract-count-times-mark-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [ctx-oi (gen/double* {:infinite? false :NaN? false :min 0.001 :max 1e6})
                               mark (gen/double* {:infinite? false :NaN? false :min 0.01 :max 1e5})]
                  (let [market {:key "perp:BTC" :coin "BTC" :symbol "BTC-USDC"
                                :base "BTC" :market-type :perp}
                        ctx {:coin "BTC" :mark mark :openInterest ctx-oi}]
                    (= (* ctx-oi mark)
                       (:open-interest-usd (row-vm market ctx "BTC"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- pin-id
  [coin]
  (str "funding-rate-tooltip-pin-"
       (str/replace (str/lower-case coin) #"[^a-z0-9_-]" "-")))

(def ^:private coin-token-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 2 5)))

(def ^:private tooltip-ids-gen
  (gen/let [active coin-token-gen
            other coin-token-gen
            visible-mode (gen/elements [:none :active :other])
            pinned-mode (gen/elements [:none :active :other])]
    (let [pick (fn [mode] (case mode :none nil :active (pin-id active) :other (pin-id other)))]
      {:coin active
       :other other
       :visible-id (pick visible-mode)
       :pinned-id (pick pinned-mode)})))

(deftest funding-tooltip-open-iff-visible-or-pinned-id-matches-active-coin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [coin visible-id pinned-id]} tooltip-ids-gen]
                  (let [state {:active-asset coin
                               :funding-ui {:tooltip {:visible-id visible-id :pinned-id pinned-id}}}
                        expected (boolean (some #(= (pin-id coin) %) [visible-id pinned-id]))]
                    (= expected (boolean (vm/active-asset-funding-tooltip-open? state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private outcome-alias-gen
  (gen/let [index (gen/choose 1 400)
            active-side (gen/elements [0 1])
            tooltip-side (gen/elements [0 1])
            unrelated (gen/choose 5000 9000)
            related? gen/boolean]
    (let [side-coins [(str "#" index "0") (str "#" index "1")]
          market {:key (str "outcome:" index)
                  :coin (str "#" index)
                  :market-type :outcome
                  :outcome-sides (mapv (fn [c] {:coin c}) side-coins)}
          related-coin (nth side-coins tooltip-side)]
      {:market market
       :active-asset (nth side-coins active-side)
       :tooltip-coin (if related? related-coin (str "#" unrelated))
       :related? related?})))

(deftest funding-tooltip-open-follows-any-alias-of-active-outcome-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [market active-asset tooltip-coin related?]} outcome-alias-gen
                               field (gen/elements [:visible-id :pinned-id])]
                  (let [state {:active-asset active-asset
                               :active-market market
                               :asset-selector {:market-by-key {(:key market) market}}
                               :funding-ui {:tooltip {field (pin-id tooltip-coin)}}}]
                    (= related? (boolean (vm/active-asset-funding-tooltip-open? state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- class-set
  [classes]
  (set classes))

(deftest layout-state-lifts-strip-and-shell-overflow-only-while-tooltip-open-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [open? gen/boolean
                               width (gen/elements [430 800 1280 1600])
                               surface (gen/elements [:chart :ticket :orderbook :trades :account])]
                  (let [layout (layout-state/trade-layout-state {:trade-ui {:mobile-surface surface}}
                                                                width
                                                                open?)
                        strip (class-set (:mobile-active-asset-strip-classes layout))
                        shell (class-set (:desktop-active-asset-shell-classes layout))
                        chart (class-set (:chart-panel-classes layout))]
                    (and (= open? (contains? strip "overflow-visible"))
                         (= open? (contains? strip "relative"))
                         (= open? (contains? strip "z-[200]"))
                         (= open? (contains? shell "lg:z-[160]"))
                         (= (not open?) (contains? shell "lg:z-[130]"))
                         (= open? (contains? shell "overflow-visible"))
                         (let [lifted? (and open? (< width 1024))]
                           (and (= lifted? (contains? chart "overflow-visible"))
                                (= lifted? (contains? chart "z-[159]"))
                                (= (not lifted?) (contains? chart "overflow-hidden"))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private panel-tooltip-gen
  (gen/let [coin coin-token-gen
            other coin-token-gen
            pinned-mode (gen/elements [:none :active :other])
            visible-mode (gen/elements [:none :active :other])]
    (let [pick (fn [mode] (case mode :none nil :active (pin-id coin) :other (pin-id other)))]
      {:coin coin
       :visible-id (pick visible-mode)
       :pinned-id (pick pinned-mode)})))

(deftest market-strip-is-layered-above-neighbours-only-while-tooltip-open-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [coin visible-id pinned-id]} panel-tooltip-gen]
                  (let [state {:active-asset coin
                               :active-market {:key (str "perp:" coin) :coin coin :symbol (str coin "-USDC")
                                               :base coin :market-type :perp}
                               :active-assets {:contexts {coin {:coin coin :mark 10.0 :fundingRate 0.0001}}}
                               :asset-selector {:visible-dropdown nil
                                                :missing-icons #{}
                                                :loaded-icons #{}
                                                :market-by-key {}}
                               :funding-ui {:tooltip {:visible-id visible-id :pinned-id pinned-id}}
                               :trade-ui {:mobile-asset-details-open? false}}
                        node (active-asset-view/active-asset-panel state)
                        strip (hiccup/find-by-parity-id node "market-strip")
                        expected (boolean (some #(= (pin-id coin) %) [visible-id pinned-id]))]
                    (= expected (contains? (hiccup/node-class-set strip) "z-[160]")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private split-outcome-scenario-gen
  (gen/let [ctx-oi oi-candidate-gen
            projected-oi oi-candidate-gen
            selector-oi oi-candidate-gen
            projected-supplies (gen/vector oi-candidate-gen 2)
            selector-supplies (gen/one-of [(gen/return nil) (gen/vector oi-candidate-gen 2)])
            mark mark-gen
            active-side (gen/elements ["#0" "#1"])]
    {:ctx-oi ctx-oi
     :projected-oi projected-oi
     :selector-oi selector-oi
     :projected-supplies projected-supplies
     :selector-supplies (if (and (nil? selector-supplies) (= "#1" active-side))
                          [nil nil]
                          selector-supplies)
     :mark mark
     :active-side active-side}))

(defn- outcome-sides
  [supplies]
  (when supplies
    (mapv (fn [coin index supply]
            {:coin coin :side-index index :circulatingSupply supply})
          ["#0" "#1"]
          [0 1]
          supplies)))

(defn- split-outcome-state
  [{:keys [ctx-oi projected-oi selector-oi projected-supplies selector-supplies mark active-side]}]
  (let [base {:key "outcome:0"
              :coin "#0"
              :symbol "BTC above 78213 on May 3 at 2:00 AM?"
              :title "BTC above 78213 on May 3 at 2:00 AM?"
              :market-type :outcome
              :mark mark
              :expiry-ms 1777788000000}
        projected (assoc base
                         :openInterest projected-oi
                         :outcome-sides (outcome-sides projected-supplies))
        selector (assoc base
                        :openInterest selector-oi
                        :outcome-sides (outcome-sides selector-supplies))]
    {:active-asset active-side
     :now-ms 1777751495000
     :active-market projected
     :active-assets {:contexts {active-side (cond-> {:coin active-side :mark mark}
                                              (some? ctx-oi) (assoc :openInterest ctx-oi))}}
     :asset-selector {:visible-dropdown nil
                      :missing-icons #{}
                      :loaded-icons #{}
                      :market-by-key {"outcome:0" selector}}
     :funding-ui {:tooltip {}}
     :trade-ui {:mobile-asset-details-open? false}}))

(deftest outcome-market-overlays-present-selector-fields-on-projected-market-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario split-outcome-scenario-gen]
                  (let [state (split-outcome-state scenario)
                        resolved (vm/resolve-active-market state (:active-side scenario))
                        effective-oi (if (some? (:selector-oi scenario))
                                       (:selector-oi scenario)
                                       (:projected-oi scenario))
                        effective-supplies (or (:selector-supplies scenario)
                                               (:projected-supplies scenario))
                        row (:row-vm (vm/active-asset-panel-vm state))]
                    (and (= effective-oi (:openInterest resolved))
                         (= effective-supplies (mapv :circulatingSupply (:outcome-sides resolved)))
                         (= (first-positive (concat [(:ctx-oi scenario) effective-oi] effective-supplies))
                            (:open-interest-usd row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private nilable-leverage-gen
  (gen/one-of [(gen/return nil) (gen/choose 1 50)]))

(deftest perp-market-overlays-present-selector-fields-on-projected-market-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [projected-leverage nilable-leverage-gen
                               selector-leverage nilable-leverage-gen
                               projected-oi oi-candidate-gen
                               selector-oi oi-candidate-gen]
                  (let [base {:key "perp:BTC" :coin "BTC" :symbol "BTC-USDC" :base "BTC" :market-type :perp}
                        state {:active-asset "BTC"
                               :active-market (assoc base :maxLeverage projected-leverage :openInterest projected-oi)
                               :asset-selector {:market-by-key {"perp:BTC" (assoc base
                                                                                 :maxLeverage selector-leverage
                                                                                 :openInterest selector-oi)}}}
                        resolved (vm/resolve-active-market state "BTC")]
                    (and (= (if (some? selector-leverage) selector-leverage projected-leverage)
                            (:maxLeverage resolved))
                         (= (if (some? selector-oi) selector-oi projected-oi)
                            (:openInterest resolved))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-interest-tooltip-is-present-only-for-outcome-markets-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario outcome-scenario-gen
                               kind (gen/elements [:outcome :perp :spot])]
                  (let [vm* (case kind
                              :outcome (row-vm (outcome-market scenario) (outcome-ctx scenario) "#0")
                              :perp (row-vm {:key "perp:BTC" :coin "BTC" :symbol "BTC-USDC" :base "BTC" :market-type :perp}
                                            {:coin "BTC" :mark 1.0} "BTC")
                              :spot (row-vm {:key "spot:@1" :coin "@1" :symbol "HYPE/USDC" :base "HYPE" :market-type :spot}
                                            {:coin "@1" :mark 1.0} "@1"))
                        tooltip (:open-interest-tooltip vm*)]
                    (= (= :outcome kind)
                       (and (string? tooltip) (not (str/blank? tooltip)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private supply-tick-gen
  (gen/let [index (gen/choose 0 40)
            initial-supplies (gen/vector (gen/one-of [(gen/return nil)
                                                      (gen/double* {:infinite? false :NaN? false :min 1 :max 1e6})])
                                         2)
            initial-oi (gen/one-of [(gen/return nil)
                                    (gen/double* {:infinite? false :NaN? false :min 1 :max 1e6})])
            tick-side (gen/elements [0 1])
            supply (gen/double* {:infinite? false :NaN? false :min 1 :max 1e6})
            as-string? gen/boolean]
    {:index index
     :initial-supplies initial-supplies
     :initial-oi initial-oi
     :tick-side tick-side
     :supply supply
     :as-string? as-string?}))

(defn- supply-tick-state
  [{:keys [index initial-supplies initial-oi]}]
  (let [side-coins [(str "#" (* 10 index)) (str "#" (inc (* 10 index)))]
        market-key (str "outcome:" index)
        market (cond-> {:key market-key
                        :coin (first side-coins)
                        :symbol "BTC above 78213?"
                        :market-type :outcome
                        :mark 0.5
                        :outcome-sides (mapv (fn [coin side-index supply]
                                               (cond-> {:coin coin :side-index side-index}
                                                 (some? supply) (assoc :circulatingSupply supply)))
                                             side-coins
                                             [0 1]
                                             initial-supplies)}
                 (some? initial-oi) (assoc :openInterest initial-oi))]
    {:side-coins side-coins
     :market-key market-key
     :state {:asset-selector {:markets [market]
                              :market-by-key {market-key market}
                              :market-index-by-key {market-key 0}}}}))

(deftest outcome-circulating-supply-tick-hydrates-side-and-event-open-interest-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [initial-supplies tick-side supply as-string?] :as scenario} supply-tick-gen]
                  (let [{:keys [side-coins market-key state]} (supply-tick-state scenario)
                        next-state (market-live-projection/apply-active-asset-ctx-update
                                    state
                                    (nth side-coins tick-side)
                                    {:markPx "0.5"
                                     :circulatingSupply (if as-string? (str supply) supply)})
                        by-key (get-in next-state [:asset-selector :market-by-key market-key])
                        listed (get-in next-state [:asset-selector :markets 0])
                        expected-supplies (assoc initial-supplies tick-side supply)]
                    (and (= by-key listed)
                         (= expected-supplies (mapv :circulatingSupply (:outcome-sides by-key)))
                         (= (apply max (remove nil? expected-supplies))
                            (:openInterest by-key))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private layout-context-gen
  (gen/let [{:keys [coin visible-id pinned-id]} tooltip-ids-gen
            width (gen/elements [430 800 1280 1600])
            surface (gen/elements [:chart :ticket :orderbook :trades :account])]
    {:coin coin
     :visible-id visible-id
     :pinned-id pinned-id
     :width width
     :surface surface}))

(deftest trade-view-layout-lifts-panels-whenever-active-funding-tooltip-is-open-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [coin visible-id pinned-id width surface]} layout-context-gen]
                  (let [state {:active-asset coin
                               :funding-ui {:tooltip {:visible-id visible-id :pinned-id pinned-id}}
                               :trade-ui {:mobile-surface surface}}
                        expected (boolean (some #(= (pin-id coin) %) [visible-id pinned-id]))
                        context (hiccup/with-viewport-width
                                  width
                                  #(#'trade-view/trade-view-layout-context state))
                        layout (:layout context)]
                    (and (= expected (:funding-tooltip-open? context))
                         (= expected (contains? (set (:desktop-active-asset-shell-classes layout)) "overflow-visible"))
                         (= expected (contains? (set (:mobile-active-asset-strip-classes layout)) "overflow-visible"))
                         (= expected (contains? (set (:mobile-active-asset-strip-classes layout)) "z-[200]"))
                         (= expected (contains? (set (:desktop-active-asset-shell-classes layout)) "lg:z-[160]"))
                         (= (not expected) (contains? (set (:desktop-active-asset-shell-classes layout)) "lg:z-[130]"))
                         (= (and expected (< width 1024))
                            (contains? (set (:chart-panel-classes layout)) "z-[159]"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
