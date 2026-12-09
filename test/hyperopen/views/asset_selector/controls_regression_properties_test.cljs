(ns hyperopen.views.asset-selector.controls-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.outcomes.test-support.fixture :as fixture]
            [hyperopen.platform :as platform]
            [hyperopen.system :as app-system]
            [hyperopen.views.asset-selector.controls :as controls]
            [hyperopen.views.asset-selector.layout :as layout]
            [hyperopen.views.asset-selector.test-support :as support]
            [nexus.registry :as nxr]))

(def ^:private special-keys
  ["ArrowDown" "ArrowUp" "Enter" "Escape" "s" "S" "a" "Tab" "ArrowLeft" " " "Backspace" "F5"])

(def ^:private key-gen
  (gen/one-of [(gen/elements special-keys)
               gen/string-alphanumeric]))

(def ^:private market-keys-gen
  (gen/vector (gen/fmap #(str "perp:" %) gen/string-alphanumeric) 0 6))

(defn- search-input
  [market-keys]
  (support/find-first-node
   (controls/search-controls "" false false market-keys)
   (fn [candidate]
     (and (vector? candidate)
          (= :input (first candidate))
          (= "Search" (get-in candidate [1 :placeholder]))))))

(defn- expected-handled?
  [key meta? ctrl?]
  (or (contains? #{"ArrowDown" "ArrowUp" "Enter" "Escape"} key)
      (and (or meta? ctrl?)
           (= "s" (str/lower-case key)))))

(defn- run-keydown
  [market-keys key meta? ctrl?]
  (let [prevent* (atom 0)
        stop* (atom 0)
        dispatches* (atom [])
        keydown (get-in (search-input market-keys) [1 :on :keydown])
        event #js {:key key
                   :metaKey meta?
                   :ctrlKey ctrl?
                   :preventDefault (fn [] (swap! prevent* inc))
                   :stopPropagation (fn [] (swap! stop* inc))}]
    (when (fn? keydown)
      (with-redefs [app-system/store ::store
                    nxr/dispatch (fn [store event actions]
                                   (swap! dispatches* conj [store event actions]))]
        (keydown event)))
    {:handler? (fn? keydown)
     :prevent @prevent*
     :stop @stop*
     :dispatches @dispatches*}))

(deftest search-input-keydown-handles-exactly-selector-shortcuts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [market-keys market-keys-gen
                               key key-gen
                               meta? gen/boolean
                               ctrl? gen/boolean]
                  (let [{:keys [handler? prevent stop dispatches]}
                        (run-keydown market-keys key meta? ctrl?)
                        handled? (expected-handled? key meta? ctrl?)]
                    (and handler?
                         (= (if handled? 1 0) prevent)
                         (= (if handled? 1 0) stop)
                         (= (if handled?
                              [[::store nil [[:actions/handle-asset-selector-shortcut
                                              key meta? ctrl? market-keys]]]]
                              [])
                            dispatches)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest search-input-always-carries-keydown-handler-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [market-keys (gen/one-of [market-keys-gen (gen/return nil)])
                               search-term gen/string-alphanumeric]
                  (let [node (support/find-first-node
                              (controls/search-controls search-term false false market-keys)
                              (fn [candidate]
                                (and (vector? candidate)
                                     (= :input (first candidate)))))]
                    (and (fn? (get-in node [1 :on :keydown]))
                         (fn? (get-in node [1 :replicant/on-render]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest search-input-focuses-and-selects-only-on-connected-mount-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [life-cycle (gen/elements [:replicant.life-cycle/mount
                                                         :replicant.life-cycle/update
                                                         :replicant.life-cycle/unmount])
                               connected? gen/boolean]
                  (let [focus* (atom 0)
                        select* (atom 0)
                        on-render (get-in (search-input nil) [1 :replicant/on-render])
                        node #js {:isConnected connected?
                                  :focus (fn [] (swap! focus* inc))
                                  :select (fn [] (swap! select* inc))}
                        expected (if (and connected?
                                          (= :replicant.life-cycle/mount life-cycle))
                                   1
                                   0)]
                    (with-redefs [platform/queue-microtask! (fn [f] (f))]
                      (on-render {:replicant/life-cycle life-cycle
                                  :replicant/node node}))
                    (and (= expected @focus*)
                         (= expected @select*)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private outcome-catalog
  (markets/build-outcome-markets fixture/outcome-meta fixture/asset-ctxs))

(def ^:private perp-coins
  ["BTC" "ETH" "SOL" "HYPE" "DOGE" "AVAX" "LINK" "ARB"])

(defn- perp-market
  [coin volume]
  {:key (str "perp:" coin)
   :coin coin
   :symbol (str coin "-USDC")
   :base coin
   :market-type :perp
   :category :crypto
   :hip3? false
   :mark 10
   :markRaw "10"
   :volume24h volume
   :change24hPct 1})

(def ^:private perp-markets-gen
  (gen/bind (gen/fmap vec (gen/set (gen/elements perp-coins)))
            (fn [coins]
              (gen/fmap (fn [volumes] (mapv perp-market coins volumes))
                        (gen/vector (gen/choose 1 1000000) (count coins))))))

(def ^:private outcome-subset-gen
  (gen/bind (gen/shuffle outcome-catalog)
            (fn [shuffled]
              (gen/fmap #(vec (take % shuffled))
                        (gen/choose 0 (count shuffled))))))

(def ^:private selector-props-gen
  (gen/let [perps perp-markets-gen
            outcomes outcome-subset-gen
            active-tab (gen/elements [:all :perps :crypto :outcome :outcome-sports :outcome-crypto])
            desktop? gen/boolean
            include-outcomes? gen/boolean
            search-term (gen/elements ["" "" "b" "e" "pistons"])]
    (let [all-markets (into perps outcomes)]
      {:visible? true
       :desktop? desktop?
       :markets all-markets
       :market-by-key (into {} (map (juxt :key identity)) all-markets)
       :active-tab active-tab
       :search-term search-term
       :sort-by :volume
       :sort-direction :desc
       :favorites #{}
       :favorites-only? false
       :strict? false
       :include-outcomes? include-outcomes?
       :loading? false
       :phase :full
       :outcome-opts {:selector {:loading? false :phase :full :loaded-at-ms 0}}})))

(defn- node-with-role
  [view role]
  (support/find-first-node view #(= role (get-in % [1 :data-role]))))

(defn- layout-keyboard-keys
  [view desktop?]
  (let [container (node-with-role view (if desktop?
                                         "asset-selector-desktop-dropdown"
                                         "asset-selector-mobile-overlay"))]
    (last (first (get-in container [1 :on :keydown])))))

(defn- layout-search-input-dispatched-keys
  [view key]
  (let [dispatches* (atom [])
        input (support/find-first-node view (fn [candidate]
                                              (and (vector? candidate)
                                                   (= :input (first candidate))
                                                   (= "Search" (get-in candidate [1 :placeholder])))))
        keydown (get-in input [1 :on :keydown])
        event #js {:key key
                   :metaKey false
                   :ctrlKey false
                   :preventDefault (fn [] nil)
                   :stopPropagation (fn [] nil)}]
    (with-redefs [app-system/store ::store
                  nxr/dispatch (fn [_ _ actions] (swap! dispatches* conj actions))]
      (keydown event))
    (let [[[[action-id _ _ _ market-keys]]] @dispatches*]
      {:action-id action-id
       :market-keys market-keys})))

(defn- visible-perp-keys
  [{:keys [markets active-tab search-term]}]
  (when (and (= :perps active-tab) (= "" search-term))
    (set (keep #(when (= :perp (:market-type %)) (:key %)) markets))))

(deftest layout-search-input-navigates-the-layout-keyboard-order-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [props selector-props-gen
                               key (gen/elements ["ArrowDown" "ArrowUp" "Enter"])]
                  (let [view (layout/asset-selector-dropdown props)
                        expected (layout-keyboard-keys view (:desktop? props))
                        {:keys [action-id market-keys]} (layout-search-input-dispatched-keys view key)
                        perp-keys (visible-perp-keys props)]
                    (and (= :actions/handle-asset-selector-shortcut action-id)
                         (vector? expected)
                         (= expected market-keys)
                         (or (nil? perp-keys)
                             (= perp-keys (set market-keys)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
