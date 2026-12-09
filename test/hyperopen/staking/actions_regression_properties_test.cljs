(ns hyperopen.staking.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.staking.actions :as actions]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.staking.popovers :as popovers]))

(def ^:private user-fetch-ids
  [:effects/api-fetch-staking-delegator-summary
   :effects/api-fetch-staking-delegations
   :effects/api-fetch-staking-rewards
   :effects/api-fetch-staking-history
   :effects/api-fetch-staking-spot-state])

(def ^:private validator-fetch-id
  :effects/api-fetch-staking-validator-summaries)

(def ^:private heavy-ids
  (conj (set user-fetch-ids) validator-fetch-id))

(def ^:private hex-digit-gen
  (gen/elements (vec "0123456789abcdefABCDEF")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-digit-gen 40)))

(def ^:private maybe-wallet-address-gen
  (gen/one-of [address-gen
               (gen/elements [nil "" "   " "0x12" "not-an-address"])]))

(def ^:private route-path-gen
  (gen/elements ["/staking" "/staking/" "/staking?tab=rewards" "/Staking#top" "/staking//"]))

(def ^:private state-gen
  (gen/let [wallet maybe-wallet-address-gen
            spectate-active? gen/boolean
            spectate-address maybe-wallet-address-gen]
    {:wallet (when wallet {:address wallet})
     :account-context {:spectate-mode {:active? spectate-active?
                                       :address spectate-address}}}))

(defn- normalized-address
  [value]
  (let [text (some-> value str str/trim str/lower-case)]
    (when (and (seq text) (re-matches #"^0x[0-9a-f]{40}$" text))
      text)))

(defn- expected-address
  [state]
  (let [spectated (normalized-address (get-in state [:account-context :spectate-mode :address]))]
    (if (and (true? (get-in state [:account-context :spectate-mode :active?]))
             spectated)
      spectated
      (normalized-address (get-in state [:wallet :address])))))

(defn- effect-indexes
  [effects pred]
  (keep-indexed (fn [idx effect] (when (pred effect) idx)) effects))

(defn- projection-effect?
  [effect]
  (contains? #{:effects/save :effects/save-many} (first effect)))

(defn- heavy-effect?
  [effect]
  (contains? heavy-ids (first effect)))

(defn- projections-precede-heavy?
  [effects]
  (let [last-projection (last (effect-indexes effects projection-effect?))
        first-heavy (first (effect-indexes effects heavy-effect?))]
    (or (nil? first-heavy)
        (nil? last-projection)
        (< last-projection first-heavy))))

(defn- load-staking-effects-contract-holds?
  [effects state]
  (let [address (expected-address state)
        heavy (filterv heavy-effect? effects)]
    (and (projections-precede-heavy? effects)
         (= 1 (count (filter #(= [validator-fetch-id] %) effects)))
         (= (if address
              (mapv #(vector % address) user-fetch-ids)
              [])
            (filterv #(not= validator-fetch-id (first %)) heavy))
         (= (count heavy) (if address 6 1)))))

(deftest load-staking-projection-effects-precede-heavy-fetches-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen]
                  (load-staking-effects-contract-holds? (actions/load-staking state) state)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest load-staking-route-projection-effects-precede-heavy-fetches-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               path route-path-gen]
                  (load-staking-effects-contract-holds?
                   (actions/load-staking-route state path)
                   state)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private anchor-spellings
  {:left [:left "left"]
   :right [:right "right"]
   :top [:top "top"]
   :bottom [:bottom "bottom"]
   :width [:width "width"]
   :height [:height "height"]
   :viewport-width [:viewport-width :viewportWidth "viewport-width" "viewportWidth"]
   :viewport-height [:viewport-height :viewportHeight "viewport-height" "viewportHeight"]})

(def ^:private anchor-keys
  (vec (keys anchor-spellings)))

(def ^:private number-gen
  (gen/fmap #(/ % 2) (gen/choose -4000 4000)))

(def ^:private anchor-value-gen
  (gen/one-of [(gen/fmap (fn [n] {:expected n :raw n}) number-gen)
               (gen/fmap (fn [n] {:expected n :raw (str n)}) number-gen)
               (gen/fmap (fn [s] {:expected nil :raw s})
                         (gen/elements ["not-a-number" "" "   " "abc" "NaN" "Infinity"]))
               (gen/return {:expected nil :raw nil})]))

(def ^:private anchor-case-gen
  (gen/let [entries (gen/vector
                     (gen/tuple (gen/elements anchor-keys)
                                anchor-value-gen
                                (gen/choose 0 3))
                     0 8)]
    (let [by-key (into {} (map (fn [[k v spelling]] [k [v spelling]])) entries)]
      {:expected (not-empty
                  (into {}
                        (keep (fn [[k [v _]]]
                                (when (some? (:expected v))
                                  [k (:expected v)])))
                        by-key))
       :spelled (into {}
                      (map (fn [[k [v spelling]]]
                             (let [options (get anchor-spellings k)]
                               [(nth options (mod spelling (count options))) (:raw v)])))
                      by-key)})))

(defn- emitted-anchor
  [bounds]
  (let [effects (actions/open-staking-action-popover {} :transfer bounds)]
    (get-in effects [0 1 0 1 :anchor])))

(deftest popover-anchor-is-independent-of-key-spelling-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [expected spelled]} anchor-case-gen]
                  (= expected (emitted-anchor spelled))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest popover-anchor-from-js-bounds-matches-clojure-bounds-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [expected spelled]} anchor-case-gen]
                  (= expected (emitted-anchor (clj->js spelled)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private margin-px @#'hyperopen.views.staking.popovers/popover-margin-px)

(def ^:private gap-px @#'hyperopen.views.staking.popovers/popover-gap-px)

(def ^:private tallest-panel-estimate-px 600)

(def ^:private trigger-layout-case-gen
  (gen/let [viewport-width (gen/choose 320 2560)
            viewport-height (gen/choose 320 1600)
            right (gen/choose 0 viewport-width)
            width (gen/choose 20 200)
            top (gen/choose 0 (- viewport-height 40))
            height (gen/choose 8 60)
            kind (gen/elements [:transfer :stake :unstake])]
    {:kind kind
     :anchor {:left (- right width)
              :right right
              :top top
              :bottom (+ top height)
              :width width
              :height height
              :viewport-width viewport-width
              :viewport-height viewport-height}}))

(defn- px-value
  [text]
  (js/parseFloat text))

(defn- has-own?
  [obj key]
  (.call (.-hasOwnProperty js/Object.prototype) obj key))

(defn- render-without-trigger-elements
  [render]
  (let [orig-document (.-document js/globalThis)
        had-document? (has-own? js/globalThis "document")]
    (try
      (set! (.-document js/globalThis) (js-obj "querySelector" (fn [_] nil)))
      (render)
      (finally
        (if had-document?
          (set! (.-document js/globalThis) orig-document)
          (js-delete js/globalThis "document"))))))

(defn- rendered-panel-box
  [kind anchor]
  (let [layer (render-without-trigger-elements
               #(popovers/action-popover-layer
                 {:action-popover {:open? true
                                   :kind kind
                                   :anchor anchor
                                   :transfer-direction :spot->staking}}))
        style (get-in (hiccup/find-by-data-role layer "staking-action-popover") [1 :style])]
    {:left (px-value (:left style))
     :top (px-value (:top style))
     :width (px-value (:width style))}))

(defn- panel-hangs-below-trigger-right-aligned?
  [{:keys [kind anchor]}]
  (let [{:keys [right bottom viewport-height]} anchor
        viewport-width (max (:viewport-width anchor) (+ right margin-px))
        {:keys [left top width]} (rendered-panel-box kind anchor)
        panel-right (+ left width)
        expected-width (min 560 (- viewport-width (* 2 margin-px)))
        unclamped-left (- right expected-width)
        fits-horizontally? (<= margin-px unclamped-left (- viewport-width expected-width margin-px))
        fits-below? (<= (+ bottom gap-px tallest-panel-estimate-px margin-px) viewport-height)]
    (and (= expected-width width)
         (<= margin-px left)
         (<= panel-right (- viewport-width margin-px))
         (<= margin-px top)
         (or (not fits-horizontally?) (= right panel-right))
         (or (not fits-below?) (= (+ bottom gap-px) top)))))

(deftest action-popover-hangs-below-trigger-right-aligned-within-viewport-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [layout-case trigger-layout-case-gen]
                  (panel-hangs-below-trigger-right-aligned? layout-case)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private direction-labels
  {:spot->staking ["Spot Balance" "Staking Balance"]
   :staking->spot ["Staking Balance" "Spot Balance"]})

(def ^:private opposite-direction
  {:spot->staking :staking->spot
   :staking->spot :spot->staking})

(defn- direction-click-nodes
  [tree]
  (hiccup/find-all-nodes tree
                         (fn [node]
                           (some #(= :actions/set-staking-transfer-direction (first %))
                                 (get-in node [1 :on :click])))))

(def ^:private optional-amount-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap str (gen/choose 0 100000))]))

(def ^:private transfer-panel-props-gen
  (gen/let [direction (gen/elements (keys direction-labels))
            amount optional-amount-gen
            deposit-submitting? gen/boolean
            withdraw-submitting? gen/boolean
            available-transfer (gen/choose 0 100000)
            available-stake (gen/choose 0 100000)
            queued? gen/boolean
            queued-amount (gen/choose 0 100000)
            arrival-ms (gen/one-of [(gen/return nil)
                                    (gen/choose 1700000000000 1900000000000)])]
    {:action-popover {:open? true
                      :kind :transfer
                      :transfer-direction direction}
     :form {:deposit-amount amount
            :withdraw-amount amount}
     :submitting {:deposit? deposit-submitting?
                  :withdraw? withdraw-submitting?}
     :balances {:available-transfer available-transfer
                :available-stake available-stake}
     :unstaking {:in-flight? queued?
                 :amount queued-amount}
     :projected-transfer-arrival-ms arrival-ms}))

(defn- toggle-reads-from-to-and-flips?
  [props]
  (let [direction (get-in props [:action-popover :transfer-direction])
        layer (render-without-trigger-elements
               #(popovers/action-popover-layer props))
        [toggle :as toggles] (direction-click-nodes layer)
        [from-label to-label] (get direction-labels direction)]
    (and (= 1 (count toggles))
         (= [[:actions/set-staking-transfer-direction (get opposite-direction direction)]]
            (get-in toggle [1 :on :click]))
         (= [from-label "->" to-label]
            (vec (hiccup/collect-strings toggle))))))

(deftest transfer-direction-toggle-is-one-from-to-button-that-flips-direction-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [props transfer-panel-props-gen]
                  (toggle-reads-from-to-and-flips? props)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
