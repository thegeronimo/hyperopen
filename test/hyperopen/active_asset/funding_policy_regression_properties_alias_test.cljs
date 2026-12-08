(ns hyperopen.active-asset.funding-policy-regression-properties-alias-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.active-asset.funding-policy :as funding-policy]
            [hyperopen.asset-selector.funding-drafts :as funding-drafts]
            [hyperopen.funding.history-cache :as funding-cache]
            [hyperopen.runtime.effect-adapters.funding :as funding-adapters]
            [hyperopen.state.trading :as trading-state]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.active-asset.funding-tooltip :as funding-tooltip]
            [hyperopen.views.active-asset.vm :as active-asset-vm]))

(def ^:private dex-gen
  (gen/elements ["xyz" "hyna" "flx"]))

(def ^:private base-gen
  (gen/elements ["GOLD" "SOL" "BRENTOIL" "TSLA"]))

(def ^:private dex-key-style-gen
  (gen/elements [:lower :upper :capitalized]))

(def ^:private live-size-gen
  (gen/let [n (gen/choose 1 100000)
            negative? gen/boolean]
    {:text (str (when negative? "-") (/ n 100))
     :negative? negative?}))

(def ^:private position-value-gen
  (gen/fmap #(/ % 100) (gen/choose 100 10000000)))

(def ^:private scenario-gen
  (gen/elements [:projected-bare :projected-prefixed :keyed :inferred]))

(defn- dex-key
  [dex style]
  (case style
    :lower dex
    :upper (str/upper-case dex)
    :capitalized (str (str/upper-case (subs dex 0 1)) (subs dex 1))))

(defn- namespaced-market
  [dex base]
  {:key (str "perp:" dex ":" base)
   :coin (str dex ":" base)
   :symbol (str base "-USDC")
   :base base
   :dex dex
   :market-type :perp})

(defn- bare-decoy-market
  [base]
  {:key (str "perp:" base)
   :coin base
   :symbol (str base "-USDC")
   :base base
   :market-type :perp})

(defn- market-state
  [scenario dex base]
  (let [market (namespaced-market dex base)
        prefixed (:coin market)]
    (case scenario
      :projected-bare {:active-asset base
                       :active-market market
                       :asset-selector {:market-by-key {(str "perp:" base) (bare-decoy-market base)}}}
      :projected-prefixed {:active-asset prefixed
                           :active-market market
                           :asset-selector {:market-by-key {}}}
      :keyed {:active-asset prefixed
              :active-market nil
              :asset-selector {:market-by-key {(:key market) market}}}
      :inferred {:active-asset prefixed
                 :active-market nil
                 :asset-selector {:market-by-key {}}})))

(defn- dex-clearinghouse
  [dex style wrapped? position withdrawable]
  (let [payload {:assetPositions [{:position position}]
                 :withdrawable (str withdrawable)}]
    {(dex-key dex style) (if wrapped? {:clearinghouseState payload} payload)}))

(def ^:private decoy-webdata2
  {:clearinghouseState {:withdrawable "1"
                        :assetPositions [{:position {:coin "GOLD" :szi "999" :positionValue "1"}}
                                         {:position {:coin "SOL" :szi "999" :positionValue "1"}}
                                         {:position {:coin "BRENTOIL" :szi "999" :positionValue "1"}}
                                         {:position {:coin "TSLA" :szi "999" :positionValue "1"}}]}})

(def ^:private position-world-gen
  (gen/let [scenario scenario-gen
            dex dex-gen
            base base-gen
            style dex-key-style-gen
            wrapped? gen/boolean
            prefixed-position? gen/boolean
            size live-size-gen
            value position-value-gen
            withdrawable (gen/choose 2 100000)]
    (let [position {:coin (if prefixed-position? (str dex ":" base) base)
                    :szi (:text size)
                    :positionValue (str value)}]
      {:scenario scenario
       :dex dex
       :base base
       :size size
       :value value
       :position position
       :withdrawable withdrawable
       :state (assoc (market-state scenario dex base)
                     :perp-dex-clearinghouse (dex-clearinghouse dex style wrapped? position withdrawable)
                     :webdata2 decoy-webdata2)})))

(deftest trading-reads-position-and-balance-from-named-dex-clearinghouse-through-resolved-market-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state dex base position withdrawable]} position-world-gen]
                  (let [market (namespaced-market dex base)
                        summary (trading-state/current-position-summary state)]
                    (and (= position (trading-state/position-for-active-asset state))
                         (= position (trading-state/position-for-market state (:active-asset state) market))
                         (= position (trading-state/position-for-market state (:coin market) nil))
                         (= (js/Number (:szi position)) (:size summary))
                         (= withdrawable (trading-state/available-to-trade state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tooltip-world-gen
  (gen/let [scenario scenario-gen
            dex dex-gen
            base base-gen
            id-from-market-coin? gen/boolean
            pinned? gen/boolean
            unrelated (gen/elements ["DOGE" "AVAX" "LINK"])]
    (let [state (market-state scenario dex base)
          market-coin (str dex ":" base)
          id-coin (if id-from-market-coin? market-coin (:active-asset state))
          tooltip-key (if pinned? :pinned-id :visible-id)]
      {:market-coin market-coin
       :active-asset (:active-asset state)
       :unrelated unrelated
       :state (assoc-in state
                        [:funding-ui :tooltip tooltip-key]
                        (funding-policy/funding-tooltip-pin-id id-coin))
       :unrelated-state (assoc-in state
                                  [:funding-ui :tooltip tooltip-key]
                                  (funding-policy/funding-tooltip-pin-id unrelated))})))

(defn- adapter-open?
  [state coin]
  (boolean (#'funding-adapters/active-asset-funding-tooltip-open? state (funding-cache/normalize-coin coin))))

(deftest predictability-sync-accepts-any-alias-of-the-open-tooltip-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state unrelated-state market-coin active-asset unrelated]} tooltip-world-gen]
                  (and (adapter-open? state market-coin)
                       (adapter-open? state active-asset)
                       (not (adapter-open? state unrelated))
                       (not (adapter-open? unrelated-state market-coin))
                       (true? (boolean (active-asset-vm/active-asset-funding-tooltip-open? state)))
                       (false? (boolean (active-asset-vm/active-asset-funding-tooltip-open? unrelated-state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private panel-world-gen
  (gen/let [{:keys [state dex base] :as world} position-world-gen
            funding-rate (gen/fmap #(/ % 1000000) (gen/choose -500 500))
            mark (gen/fmap #(/ % 100) (gen/choose 100 1000000))
            edit-size (gen/one-of [(gen/return nil) (gen/fmap str (gen/choose 1 50))])
            mean-rate (gen/fmap #(/ % 100000) (gen/choose 1 500))
            error-text (gen/elements ["history unavailable" "rate limited"])]
    (let [market-coin (str dex ":" base)
          normalized-coin (str/upper-case market-coin)]
      (assoc world
             :funding-rate funding-rate
             :edit-size edit-size
             :error-text error-text
             :state (cond-> (-> state
                                (assoc-in [:active-assets :contexts market-coin]
                                          {:coin market-coin :mark mark :fundingRate funding-rate})
                                (assoc-in [:active-assets :funding-predictability]
                                          {:by-coin {normalized-coin {:mean mean-rate}}
                                           :loading-by-coin {normalized-coin true}
                                           :error-by-coin {normalized-coin error-text}})
                                (assoc-in [:funding-ui :tooltip :visible-id]
                                          (funding-policy/funding-tooltip-pin-id market-coin))
                                (assoc :trade-ui {:mobile-asset-details-open? false}
                                       :ui {:locale "en-US"}))
                      edit-size (assoc-in [:funding-ui :hypothetical-position-by-coin normalized-coin]
                                          {:size-input edit-size}))))))

(defn- size-label
  [{:keys [size base]}]
  (str (if (:negative? size) "Short " "Long ")
       (str/replace (:text size) #"^-" "")
       " "
       base))

(deftest panel-dependencies-carry-alias-keyed-state-into-the-tooltip-model-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [state scenario dex funding-rate edit-size value error-text] :as world} panel-world-gen]
                  (let [deps (active-asset-vm/panel-dependency-state state)
                        model (get-in (active-asset-vm/active-asset-panel-vm deps)
                                      [:row-vm :funding-tooltip-model])]
                    (and (= dex (get-in deps [:active-market :dex]))
                         (= (contains? #{:keyed :inferred} scenario)
                            (contains? (:asset-selector deps) :market-by-key))
                         (= (:webdata2 state) (:webdata2 deps))
                         (= (:perp-dex-clearinghouse state) (:perp-dex-clearinghouse deps))
                         (= funding-rate (:hourly-rate model))
                         (true? (:predictability-loading? model))
                         (= error-text (:predictability-error model))
                         (= 3 (count (:expected-projection-rows model)))
                         (= (size-label world) (:position-size-label model))
                         (if edit-size
                           (and (= :hypothetical (:position-mode model))
                                (= edit-size (:hypothetical-size-input model)))
                           (and (= :live (:position-mode model))
                                (< (js/Math.abs (- value (:position-value model))) 0.0051)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private row-world-gen
  (gen/let [dex dex-gen
            base base-gen
            style dex-key-style-gen
            wrapped? gen/boolean
            prefixed-position? gen/boolean
            size live-size-gen
            value position-value-gen
            mark (gen/fmap #(/ % 100) (gen/choose 100 1000000))]
    (let [market (namespaced-market dex base)
          position {:coin (if prefixed-position? (:coin market) base)
                    :szi (:text size)
                    :positionValue (str value)}]
      {:market market
       :base base
       :size size
       :value value
       :mark mark
       :ctx {:coin (:coin market) :mark mark :fundingRate 0.0001}
       :state {:funding-ui {:tooltip {:visible-id (funding-policy/funding-tooltip-pin-id (:coin market))}}
               :perp-dex-clearinghouse (dex-clearinghouse dex style wrapped? position 1000)
               :webdata2 decoy-webdata2}})))

(defn- row-tooltip
  [{:keys [ctx market]} state]
  (let [row (active-asset-vm/active-asset-row-vm ctx market {} state)]
    {:row row
     :model (:funding-tooltip-model row)}))

(defn- position-section-view
  [model]
  (let [section (#'funding-tooltip/position-section model)
        button (hiccup/find-by-data-role section "active-asset-funding-position-action")]
    {:mode (get-in section [1 :data-position-mode])
     :texts (set (hiccup/collect-strings section))
     :button-text (some-> button hiccup/node-text)
     :click (get-in button [1 :on :click])}))

(defn- position-action-click
  [model]
  (:click (position-section-view model)))

(defn- section-shows-model?
  [model]
  (let [{:keys [mode texts button-text]} (position-section-view model)]
    (and (= (name (:position-mode model)) mode)
         (contains? texts (:position-title model))
         (= (:position-action-label model) button-text))))

(defn- apply-save-effects
  [state effects]
  (reduce (fn [state* [effect path-or-updates value]]
            (case effect
              :effects/save (assoc-in state* path-or-updates value)
              :effects/save-many (reduce (fn [acc [path v]] (assoc-in acc path v))
                                         state*
                                         path-or-updates)
              state*))
          state
          effects))

(deftest edit-estimate-round-trip-seeds-from-live-and-use-live-restores-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [market mark size value state] :as world} row-world-gen]
                  (let [{live-row :row live-model :model} (row-tooltip world state)
                        coin (:coin market)
                        pin-id (:funding-tooltip-id live-row)
                        entry (:position-action-entry live-model)
                        edit-click (position-action-click live-model)
                        [[_ click-coin click-mark click-entry]] edit-click
                        edited-state (apply-save-effects
                                      state
                                      (funding-drafts/enter-funding-hypothetical-position state click-coin click-mark click-entry))
                        {edited-model :model} (row-tooltip world edited-state)
                        reset-click (position-action-click edited-model)
                        [[_ reset-coin]] reset-click
                        restored-state (apply-save-effects
                                        edited-state
                                        (funding-drafts/reset-funding-hypothetical-position edited-state reset-coin))
                        {restored-model :model} (row-tooltip world restored-state)]
                    (and (= :live (:position-mode live-model))
                         (section-shows-model? live-model)
                         (section-shows-model? edited-model)
                         (section-shows-model? (funding-policy/funding-tooltip-model {} market coin mark 0.0001 nil nil nil))
                         (= (size-label world) (:position-size-label live-model))
                         (= [[:actions/enter-funding-hypothetical-position coin mark entry]
                             [:actions/set-funding-tooltip-pinned pin-id true]
                             [:actions/set-funding-tooltip-visible pin-id true]]
                            edit-click)
                         (= :hypothetical (:position-mode edited-model))
                         (= "Use live" (:position-action-label edited-model))
                         (= (:text size) (:hypothetical-size-input edited-model))
                         (= (if (:negative? size) :short :long) (:hypothetical-side edited-model))
                         (< (js/Math.abs (- value (:position-value edited-model))) 0.0051)
                         (= [[:actions/reset-funding-hypothetical-position coin]] reset-click)
                         (= :live (:position-mode restored-model))
                         (= "Edit estimate" (:position-action-label restored-model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private drafts-world-gen
  (gen/let [scenario scenario-gen
            dex dex-gen
            base base-gen
            id-from-market-coin? gen/boolean
            draft-under-market-coin? gen/boolean
            still-pinned? gen/boolean]
    (let [state (market-state scenario dex base)
          market-coin (str dex ":" base)
          id-coin (if id-from-market-coin? market-coin (:active-asset state))
          draft-key (str/upper-case (if draft-under-market-coin? market-coin base))]
      {:id-coin id-coin
       :tooltip-id (funding-policy/funding-tooltip-pin-id id-coin)
       :draft-key draft-key
       :still-pinned? still-pinned?
       :state (assoc-in state
                        [:funding-ui :hypothetical-position-by-coin]
                        {draft-key {:size-input "2"}
                         "DOGE" {:size-input "5"}})})))

(defn- drafts-after
  [state effects]
  (get-in (apply-save-effects state effects) [:funding-ui :hypothetical-position-by-coin]))

(deftest tooltip-open-syncs-alias-and-close-clears-alias-keyed-drafts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state id-coin tooltip-id draft-key still-pinned?]} drafts-world-gen]
                  (let [show-effects (funding-drafts/set-funding-tooltip-visible state tooltip-id true)
                        open-state (cond-> (assoc-in state [:funding-ui :tooltip :visible-id] tooltip-id)
                                     still-pinned? (assoc-in [:funding-ui :tooltip :pinned-id] tooltip-id))
                        hidden-drafts (drafts-after open-state
                                                    (funding-drafts/set-funding-tooltip-visible open-state tooltip-id false))
                        pinned-state (assoc-in state [:funding-ui :tooltip :pinned-id] tooltip-id)
                        unpinned-drafts (drafts-after pinned-state
                                                      (funding-drafts/set-funding-tooltip-pinned pinned-state tooltip-id false))]
                    (and (some #{[:effects/sync-active-asset-funding-predictability id-coin]} show-effects)
                         (= still-pinned? (contains? hidden-drafts draft-key))
                         (contains? hidden-drafts "DOGE")
                         (not (contains? unpinned-drafts draft-key))
                         (contains? unpinned-drafts "DOGE")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
