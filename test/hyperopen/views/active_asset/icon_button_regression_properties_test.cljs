(ns hyperopen.views.active-asset.icon-button-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.system :as app-system]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.active-asset.icon-button :as icon-button]
            [hyperopen.views.asset-icon :as asset-icon-view]
            [nexus.registry :as nxr]))

(def ^:private base-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 2 6)))

(def ^:private market-gen
  (gen/let [base base-gen
            index (gen/choose 0 300)
            kind (gen/elements [:perp :spot :hip3 :outcome])]
    (case kind
      :perp {:key (str "perp:" base) :coin base :symbol (str base "-USDC")
             :base base :market-type :perp}
      :spot {:key (str "spot:@" index) :coin (str "@" index) :symbol (str base "/USDC")
             :base base :market-type :spot}
      :hip3 {:key (str "perp:xyz:" base) :coin (str "xyz:" base) :symbol (str "xyz:" base)
             :base base :dex "xyz" :market-type :perp}
      :outcome {:key (str "outcome:#" index) :coin (str "#" index) :symbol (str base " above 5?")
                :base base :market-type :outcome})))

(def ^:private status-scenario-gen
  (gen/let [market market-gen
            primary-missing? gen/boolean
            fallback-missing? gen/boolean
            primary-loaded? gen/boolean
            fallback-loaded? gen/boolean]
    (let [market-key (:key market)
          fallback-key (asset-icon-view/fallback-icon-status-key market-key)]
      {:market market
       :missing-icons (cond-> #{}
                        primary-missing? (conj market-key)
                        fallback-missing? (conj fallback-key))
       :loaded-icons (cond-> #{}
                       primary-loaded? (conj market-key)
                       fallback-loaded? (conj fallback-key))})))

(defn- icon-candidates
  [market]
  (let [market-key (:key market)]
    [{:src (asset-icon-view/market-icon-url market) :status-key market-key}
     {:src (asset-icon-view/market-icon-fallback-url market)
      :status-key (asset-icon-view/fallback-icon-status-key market-key)}]))

(defn- expected-source
  [{:keys [market missing-icons]}]
  (or (first (remove #(or (empty? (:src %))
                          (contains? missing-icons (:status-key %)))
                     (icon-candidates market)))
      {:exhausted? true}))

(defn- icon-container
  [node]
  (hiccup/find-first-node
   node
   #(let [classes (hiccup/node-class-set %)]
      (and (contains? classes "overflow-hidden")
           (contains? classes "shrink-0")
           (contains? classes "rounded-full")))))

(defn- img-nodes
  [container]
  (hiccup/find-all-nodes container #(= :img (first %))))

(defn- background-layers
  [container]
  (hiccup/find-all-nodes container #(contains? (or (:style (hiccup/node-attrs %)) {}) :background-image)))

(defn- icon-state
  [{:keys [market missing-icons loaded-icons]}]
  (let [container (icon-container (icon-button/asset-button market false missing-icons loaded-icons))]
    {:monogram-text (seq (hiccup/collect-strings container))
     :imgs (img-nodes container)
     :layers (background-layers container)}))

(deftest icon-never-shows-monogram-unless-sources-exhausted-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario status-scenario-gen]
                  (let [expected (expected-source scenario)
                        {:keys [monogram-text]} (icon-state scenario)]
                    (= (true? (:exhausted? expected))
                       (boolean monogram-text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest loaded-icon-renders-single-visible-image-without-probe-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario status-scenario-gen]
                  (let [{:keys [src status-key exhausted?]} (expected-source scenario)
                        {:keys [imgs layers]} (icon-state scenario)]
                    (if (and (not exhausted?)
                             (contains? (:loaded-icons scenario) status-key))
                      (and (= 1 (count imgs))
                           (= src (:src (hiccup/node-attrs (first imgs))))
                           (not (contains? (hiccup/node-class-set (first imgs)) "opacity-0"))
                           (empty? layers))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unresolved-icon-renders-hidden-probe-image-over-background-layer-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario status-scenario-gen]
                  (let [{:keys [src status-key exhausted?]} (expected-source scenario)
                        {:keys [imgs layers]} (icon-state scenario)]
                    (if (and (not exhausted?)
                             (not (contains? (:loaded-icons scenario) status-key)))
                      (and (= 1 (count imgs))
                           (= src (:src (hiccup/node-attrs (first imgs))))
                           (contains? (hiccup/node-class-set (first imgs)) "opacity-0")
                           (fn? (:replicant/on-render (hiccup/node-attrs (first imgs))))
                           (= {:load [[:actions/mark-loaded-asset-icon status-key]]
                               :error [[:actions/mark-missing-asset-icon status-key]]}
                              (:on (hiccup/node-attrs (first imgs))))
                           (= 1 (count layers))
                           (= (str "url('" src "')")
                              (get-in (hiccup/node-attrs (first layers)) [:style :background-image])))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest exhausted-icon-renders-monogram-without-image-or-probe-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario status-scenario-gen]
                  (let [{:keys [exhausted?]} (expected-source scenario)
                        {:keys [imgs layers monogram-text]} (icon-state scenario)]
                    (if exhausted?
                      (boolean (and (empty? imgs) (empty? layers) (seq monogram-text)))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private image-node-gen
  (gen/let [width (gen/one-of [(gen/return nil)
                               (gen/return 0)
                               (gen/choose 1 512)])
            complete (gen/elements [nil true false])]
    {:width width :complete complete}))

(defn- fake-image-node
  [{:keys [width complete]}]
  (let [node #js {}]
    (when (some? width) (set! (.-naturalWidth node) width))
    (when (some? complete) (set! (.-complete node) complete))
    node))

(defn- expected-image-status
  [{:keys [width complete]}]
  (cond
    (and (number? width) (pos? width)) :loaded
    (and (true? complete) (= 0 width)) :missing
    :else nil))

(deftest mounted-image-status-reads-natural-width-and-completion-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [image image-node-gen
                               nil-node? (gen/frequency [[1 (gen/return true)] [9 (gen/return false)]])]
                  (if nil-node?
                    (nil? (#'icon-button/mounted-image-status nil))
                    (= (expected-image-status image)
                       (#'icon-button/mounted-image-status (fake-image-node image))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- probe-dispatches
  [scenario image life-cycle]
  (let [container (icon-container (icon-button/asset-button (:market scenario)
                                                            false
                                                            (:missing-icons scenario)
                                                            (:loaded-icons scenario)))
        on-render (some #(:replicant/on-render (hiccup/node-attrs %)) (img-nodes container))
        dispatches (atom [])]
    (with-redefs [nxr/dispatch (fn [_ _ actions] (swap! dispatches into actions))
                  app-system/store (atom {})]
      (on-render {:replicant/life-cycle life-cycle
                  :replicant/node (fake-image-node image)
                  :replicant/memory nil
                  :replicant/remember (fn [_] nil)}))
    @dispatches))

(def ^:private unresolved-probe-scenario-gen
  (gen/such-that (fn [scenario]
                   (let [{:keys [status-key exhausted?]} (expected-source scenario)]
                     (and (not exhausted?)
                          (not (contains? (:loaded-icons scenario) status-key)))))
                 status-scenario-gen
                 100))

(deftest probe-image-reports-mounted-status-under-its-status-key-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario unresolved-probe-scenario-gen
                               image image-node-gen
                               life-cycle (gen/elements [:replicant.life-cycle/mount
                                                         :replicant.life-cycle/update
                                                         :replicant.life-cycle/unmount])]
                  (let [{:keys [status-key]} (expected-source scenario)
                        status (when (not= life-cycle :replicant.life-cycle/unmount)
                                 (expected-image-status image))
                        expected (case status
                                   :loaded [[:actions/mark-loaded-asset-icon status-key]]
                                   :missing [[:actions/mark-missing-asset-icon status-key]]
                                   [])]
                    (= expected (probe-dispatches scenario image life-cycle)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
