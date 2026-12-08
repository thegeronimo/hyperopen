(ns hyperopen.views.portfolio.optimize.return-views-panel-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform :as platform]
            [hyperopen.system :as app-system]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.asset-icon :as asset-icon]
            [hyperopen.views.portfolio.optimize.return-views-panel :as panel]
            [hyperopen.views.portfolio.optimize.scenario-objective-menu :as objective-menu]
            [nexus.registry :as nxr]))

(def ^:private coin-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJLMNOPQRSTUVWXYZ0123456789")) 1 8)))

(def ^:private instrument-gen
  (gen/let [coin coin-gen
            market-type (gen/elements [:perp :spot])]
    {:instrument-id (str (name market-type) ":" coin)
     :market-type market-type
     :coin (if (= :spot market-type) (str coin "/USDC") coin)}))

(def ^:private blank-icon-instrument-gen
  (gen/elements [nil {} {:coin ""} {:coin "   " :market-type :perp}
                 {:instrument-id "perp:X" :coin nil}]))

(defn- icon-node
  [instrument label]
  (#'panel/row-icon instrument label (or (:instrument-id instrument) "perp:X")))

(defn- img-nodes
  [node]
  (hiccup/find-all-nodes node #(= :img (first %))))

(deftest row-icon-renders-market-icon-when-url-exists-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [instrument instrument-gen
                               label coin-gen]
                  (let [node (icon-node instrument label)
                        imgs (img-nodes node)
                        url (asset-icon/market-icon-url instrument)]
                    (and (seq url)
                         (= 1 (count imgs))
                         (= url (:src (hiccup/node-attrs (first imgs))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest row-icon-perp-url-is-hyperliquid-coin-svg-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin coin-gen]
                  (let [node (icon-node {:instrument-id (str "perp:" coin)
                                         :market-type :perp
                                         :coin coin}
                                        coin)]
                    (= (str "https://app.hyperliquid.xyz/coins/" coin ".svg")
                       (:src (hiccup/node-attrs (first (img-nodes node))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest row-icon-falls-back-to-first-letter-without-url-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [instrument blank-icon-instrument-gen
                               label coin-gen]
                  (let [node (icon-node instrument label)]
                    (and (empty? (img-nodes node))
                         (= [(subs label 0 1)] (vec (filter string? (hiccup/node-children node))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private key-gen
  (gen/one-of [(gen/elements ["ArrowUp" "ArrowDown" "Enter" "a" "Escape" "ArrowLeft" ""])
               gen/string]))

(defn- spy-event
  [key with-fns?]
  (let [prevent-calls (atom 0)
        stop-calls (atom 0)
        event (if with-fns?
                #js {:key key
                     :preventDefault #(swap! prevent-calls inc)
                     :stopPropagation #(swap! stop-calls inc)}
                #js {:key key :preventDefault nil :stopPropagation "nope"})]
    {:event event :prevent prevent-calls :stop stop-calls}))

(deftest return-step-keydown-suppresses-native-step-only-for-arrows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [key key-gen]
                  (let [{:keys [event prevent stop]} (spy-event key true)
                        dispatched (atom [])]
                    (with-redefs [app-system/store :store
                                  nxr/dispatch (fn [_ _ actions] (swap! dispatched conj actions))]
                      ((#'panel/return-step-keydown-handler "perp:BTC") event))
                    (let [arrow? (contains? #{"ArrowUp" "ArrowDown"} key)
                          n (if arrow? 1 0)]
                      (and (= n @prevent)
                           (= n @stop)
                           (= n (count @dispatched)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest return-step-keydown-dispatches-step-action-with-key-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [key (gen/elements ["ArrowUp" "ArrowDown"])
                               coin coin-gen]
                  (let [instrument-id (str "perp:" coin)
                        dispatched (atom [])
                        {:keys [event]} (spy-event key true)]
                    (with-redefs [app-system/store :store
                                  nxr/dispatch (fn [_ _ actions] (swap! dispatched conj actions))]
                      ((#'panel/return-step-keydown-handler instrument-id) event))
                    (= [[[:actions/step-portfolio-optimizer-objective-menu-view-return
                          instrument-id
                          key]]]
                       @dispatched))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest return-step-keydown-never-throws-without-event-fns-or-store-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [key key-gen
                               with-fns? gen/boolean]
                  (let [{:keys [event]} (spy-event key with-fns?)]
                    (with-redefs [app-system/store nil]
                      ((#'panel/return-step-keydown-handler "perp:BTC") event))
                    true)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- wired-return-keydown
  [coin implied?]
  (let [node (#'panel/return-input coin (str "perp:" coin) "1.5" implied?)
        input (first (hiccup/find-all-nodes node #(= :input (first %))))]
    (get-in (hiccup/node-attrs input) [:on :keydown])))

(deftest return-input-wires-keydown-that-suppresses-native-arrow-step-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [coin coin-gen
                               implied? gen/boolean
                               key key-gen]
                  (let [handler (wired-return-keydown coin implied?)
                        {:keys [event prevent stop]} (spy-event key true)
                        dispatched (atom [])
                        arrow? (contains? #{"ArrowUp" "ArrowDown"} key)]
                    (and (fn? handler)
                         (do (with-redefs [app-system/store :store
                                           nxr/dispatch (fn [_ _ actions] (swap! dispatched conj actions))]
                               (handler event))
                             true)
                         (= (if arrow? 1 0) @prevent @stop)
                         (= (if arrow?
                              [[[:actions/step-portfolio-optimizer-objective-menu-view-return
                                 (str "perp:" coin)
                                 key]]]
                              [])
                            @dispatched)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- focus-stub-node
  [{:keys [connected? contains-fn? active-inside?]} inner]
  (let [focus-calls (atom 0)
        node #js {:isConnected connected?}]
    (aset node "focus" (fn [] (swap! focus-calls inc)))
    (when contains-fn?
      (aset node "contains" (fn [candidate]
                              (and active-inside? (identical? candidate inner)))))
    {:node node :focus-calls focus-calls}))

(defn- run-mount-focus!
  [render-arg-fn scenario]
  (let [original-document (.-document js/globalThis)
        inner #js {}
        {:keys [node focus-calls]} (focus-stub-node scenario inner)]
    (set! (.-document js/globalThis) #js {:activeElement inner})
    (try
      (with-redefs [platform/queue-microtask! (fn [f] (f))]
        (#'objective-menu/objective-menu-mount-focus! (render-arg-fn node)))
      @focus-calls
      (finally
        (set! (.-document js/globalThis) original-document)))))

(deftest objective-menu-mount-focus-never-steals-focus-from-inside-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [connected? gen/boolean
                               contains-fn? gen/boolean
                               active-inside? gen/boolean
                               replicant-arg? gen/boolean]
                  (let [render-arg-fn (if replicant-arg?
                                        (fn [node] {:replicant/node node})
                                        identity)
                        focus-already-inside? (and contains-fn? active-inside?)]
                    (= (if (and connected? (not focus-already-inside?)) 1 0)
                       (run-mount-focus! render-arg-fn
                                         {:connected? connected?
                                          :contains-fn? contains-fn?
                                          :active-inside? active-inside?})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= 0 (run-mount-focus! identity {:connected? true
                                         :contains-fn? true
                                         :active-inside? true})))))

(defn- panel-node
  [universe]
  (panel/return-views-panel {:draft {:universe universe
                                     :return-model {:kind :black-litterman}}
                             :state {}
                             :readiness nil
                             :now-ms 0}))

(defn- rendered-icon
  [panel instrument-id]
  (hiccup/find-first-node
   panel
   #(= (str "portfolio-optimizer-objective-menu-view-" instrument-id "-icon")
       (:data-role (hiccup/node-attrs %)))))

(def ^:private panel-universe-gen
  (gen/let [coins (gen/vector-distinct coin-gen {:min-elements 1 :max-elements 5})
            iconless-suffixes (gen/vector-distinct (gen/elements ["q1" "r2" "s3" "t4"])
                                                   {:min-elements 0 :max-elements 2})]
    {:perps (mapv (fn [coin] {:instrument-id (str "perp:" coin)
                              :market-type :perp
                              :coin coin})
                  coins)
     :iconless (mapv (fn [suffix] {:instrument-id (str "perp:" suffix)})
                     iconless-suffixes)}))

(deftest return-views-panel-rows-render-each-instruments-market-icon-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [perps iconless]} panel-universe-gen]
                  (let [panel (panel-node (vec (concat perps iconless)))]
                    (and (every? (fn [{:keys [instrument-id coin]}]
                                   (let [imgs (img-nodes (rendered-icon panel instrument-id))]
                                     (and (= 1 (count imgs))
                                          (= (str "https://app.hyperliquid.xyz/coins/" coin ".svg")
                                             (:src (hiccup/node-attrs (first imgs)))))))
                                 perps)
                         (every? (fn [{:keys [instrument-id]}]
                                   (let [icon (rendered-icon panel instrument-id)]
                                     (and (some? icon)
                                          (empty? (img-nodes icon))
                                          (= [(subs instrument-id 5 6)]
                                             (vec (filter string? (hiccup/node-children icon)))))))
                                 iconless)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
