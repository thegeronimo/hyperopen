(ns hyperopen.websocket.orderbook-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.l2-orderbook-view :as view]
            [hyperopen.websocket.orderbook-policy :as policy]
            [hyperopen.websocket.trades :as ws-trades]))

(defn- side-levels-gen [lowest-tick]
  (gen/fmap (fn [levels]
              (mapv (fn [[tick size-hundredths]]
                      {:px (.toFixed (/ (+ lowest-tick tick) 100) 2)
                       :sz (.toFixed (/ size-hundredths 100) 2)})
                    levels))
            (gen/vector-distinct-by first
                                    (gen/tuple (gen/choose 1 9999) (gen/choose 1 99999))
                                    {:min-elements 0 :max-elements 12})))

(def ^:private book-gen
  (gen/hash-map :bids (side-levels-gen 0)
                :asks (side-levels-gen 10000)))

(def ^:private tab-viewport-classes
  #{"flex-1" "h-full" "min-h-0" "overflow-hidden" "bg-base-100"})

(defn- tab-content-marker-role [tab desktop-layout?]
  (cond
    (= :trades tab) "trades-column-headers-row"
    desktop-layout? "orderbook-depth-body"
    :else "orderbook-mobile-split-body"))

(defn- child-nodes [node]
  (filter vector? (tree-seq sequential?
                            #(when-not (vector? %) (seq %))
                            (hiccup/node-children node))))

(defn- class-vector [node]
  (vec (hiccup/class-values (:class (hiccup/node-attrs node)))))

(defn- tab-viewport? [node]
  (let [classes (class-vector node)]
    (and (= tab-viewport-classes (set classes))
         (apply distinct? classes))))

(defn- sole-child-node [node]
  (let [children (child-nodes node)]
    (when (= 1 (count children))
      (first children))))

(def ^:private recent-trade-gen
  (gen/fmap (fn [[cents size-hundredths side time-ms]]
              {:coin "BTC"
               :px (.toFixed (/ cents 100) 2)
               :sz (.toFixed (/ size-hundredths 100) 2)
               :side side
               :time time-ms})
            (gen/tuple (gen/choose 1 9999999)
                       (gen/choose 1 99999)
                       (gen/elements ["A" "B"])
                       (gen/choose 1700000000 1800000000))))

(defn- render-orderbook-view [state recent-trades]
  (with-redefs [ws-trades/get-recent-trades-for-coin (constantly [])
                ws-trades/get-recent-trades (constantly recent-trades)]
    (view/l2-orderbook-view state)))

(deftest orderbook-view-wraps-every-tab-state-in-two-nested-filled-viewports-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} book-gen
                               recent-trades (gen/vector recent-trade-gen 0 4)
                               active-tab (gen/elements [:orderbook :trades])
                               tab-source (gen/elements [:orderbook-ui :override])
                               book-state (gen/elements [:book :book :loading :missing])
                               show-tabs? gen/boolean
                               desktop-layout? gen/boolean]
                  (let [other-tab (if (= :trades active-tab) :orderbook :trades)
                        view-node (render-orderbook-view
                                   (cond-> {:coin "BTC"
                                            :market {:market-type :perp :base "BTC" :quote "USDC" :szDecimals 4}
                                            :orderbook-ui {:active-tab active-tab}
                                            :loading (= :loading book-state)
                                            :show-tabs? show-tabs?
                                            :desktop-layout? desktop-layout?}
                                     (not= :missing book-state)
                                     (assoc :orderbook (policy/build-book bids asks))
                                     (= :override tab-source)
                                     (-> (assoc-in [:orderbook-ui :active-tab] other-tab)
                                         (assoc :active-tab-override active-tab)))
                                   recent-trades)
                        viewports (hiccup/find-all-nodes view-node tab-viewport?)
                        [outer-viewport inner-viewport] viewports
                        active-content-shown? (if (= :trades active-tab)
                                                (boolean (seq recent-trades))
                                                (= :book book-state))
                        marker-of #(hiccup/find-by-data-role
                                    view-node
                                    (tab-content-marker-role % desktop-layout?))]
                    (and (= 2 (count viewports))
                         (identical? inner-viewport (sole-child-node outer-viewport))
                         (some? (sole-child-node inner-viewport))
                         (= active-content-shown? (some? (marker-of active-tab)))
                         (nil? (marker-of other-tab))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
