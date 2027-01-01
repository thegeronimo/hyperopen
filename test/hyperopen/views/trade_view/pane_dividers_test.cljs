(ns hyperopen.views.trade-view.pane-dividers-test
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.l2-orderbook-view :as l2-orderbook-view]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade-view.pane-dividers :as pane-dividers]
            [hyperopen.views.trade-view.pane-marks :as pane-marks]
            [hyperopen.views.trade-view.pane-resize :as pane-resize]
            [hyperopen.views.trade.test-support :as support]
            [replicant.core :as replicant-core]
            [replicant.mutation-log :as mutation-log]))

(def ^:private desktop
  {:width 1440 :height 787 :viewport-width 1440 :viewport-height 900})

(def ^:private narrow
  {:width 1100 :height 787 :viewport-width 1100 :viewport-height 900})

(def ^:private pane-roles
  ["trade-pane-line-book" "trade-pane-line-account" "trade-pane-corner" "trade-pane-marks" "trade-pane-menu"])

(defn- page
  [{:keys [viewport-width] :as geometry} trade-ui]
  (support/with-viewport-width
    viewport-width
    (fn []
      (support/with-account-surface-exports
        {:account-info-view account-info-view/account-info-view}
        #(trade-view/trade-view (update (support/base-state) :trade-ui merge {:pane-geometry geometry} trade-ui))))))

(defn- part
  [view-node data-role]
  (second (support/find-by-data-role view-node data-role)))

(deftest lines-tell-a-screen-reader-their-size-test
  (let [view-node (page desktop {:panes {:book-width 412}})
        values (juxt :role :aria-orientation :tabindex :aria-valuemin :aria-valuemax :aria-valuenow :aria-valuetext)]
    (is (= ["separator" "vertical" 0 260 620 412 "412 pixels"] (values (part view-node "trade-pane-line-book"))))
    (is (= ["separator" "horizontal" 0 50 462 270 "7 rows"] (values (part view-node "trade-pane-line-account"))))
    (is (= "412px" (get-in (part view-node "trade-grid") [:style :--trade-book-width]))))
  (testing "before the page is measured the lines are there without values"
    (let [line (part (page {:viewport-width 1440} {}) "trade-pane-line-book")]
      (is (= "separator" (:role line)))
      (is (nil? (:aria-valuenow line))))))

(defn- with-only-hook
  "`hiccup` with `hook` as its only life-cycle hook. The others need a browser."
  [hook hiccup]
  (let [other-hook? (fn [[k v]] (and (contains? #{:replicant/on-mount :replicant/on-render} k)
                                     (not= hook v)))]
    (walk/postwalk #(if (map? %) (into {} (remove other-hook?) %) %) hiccup)))

(deftest the-page-is-measured-again-after-a-visit-to-another-page-test
  (let [measured* (atom 0)
        measure (fn [_] (swap! measured* inc))
        other-page [:div {:class ["flex-1"]} (into [:div {}] (repeat 8 [:div {} [:div {} "Referrals"]]))]
        render (fn [{:keys [element vdom]} content]
                 (let [rendered (binding [replicant-core/*dispatch* (fn [& _] nil)]
                                  (mutation-log/render element [:main {} content] vdom))]
                   {:element (:element (:el rendered)) :vdom (:vdom rendered)}))]
    (with-redefs [pane-resize/on-box-mount measure]
      (let [trade-page (with-only-hook measure (page desktop {}))]
        (reduce render nil [other-page trade-page trade-page other-page trade-page])
        (is (= 2 @measured*) "none of the other page's nodes are kept")))))

(deftest a-phone-has-no-lines-test
  (let [view-node (page {:viewport-width 430} {:panes {:book-width 412 :account-hidden? true} :pane-menu :book})]
    (is (= [] (filterv #(support/find-by-data-role view-node %) pane-roles)))
    (is (nil? (:data-trade-account-panel (part view-node "trade-grid"))))))

(deftest the-account-panel-shrinks-to-its-tabs-test
  (let [shown (page desktop {})
        hidden (page desktop {:panes {:account-hidden? true}})
        tab-click #(get-in (part % "account-info-tab-positions") [:on :click])]
    (is (nil? (:data-trade-account-panel (part shown "trade-grid"))))
    (is (= "tabs" (:data-trade-account-panel (part hidden "trade-grid"))))
    (is (= ["true" "Hide account tables"]
           ((juxt :aria-expanded :aria-label) (part shown "account-panel-toggle"))))
    (is (= ["false" "Show account tables"]
           ((juxt :aria-expanded :aria-label) (part hidden "account-panel-toggle"))))
    (is (= [[:actions/toggle-trade-account-panel]] (get-in (part hidden "account-panel-toggle") [:on :click])))
    (is (= [[:actions/select-account-info-tab :positions]] (tab-click shown)))
    (is (= [[:actions/select-account-info-tab :positions]
            [:actions/set-trade-panes {:account-hidden? false}]]
           (tab-click hidden))
        "clicking a tab brings the tables back")
    (is (str/includes? (support/node-text shown) "No balance data available"))
    (is (not (str/includes? (support/node-text hidden) "No balance data available")))
    (testing "a narrower window keeps the tables beside the book"
      (let [view-node (page narrow {:panes {:account-hidden? true}})]
        (is (nil? (:data-trade-account-panel (part view-node "trade-grid"))))
        (is (nil? (part view-node "account-panel-toggle")))
        (is (str/includes? (support/node-text view-node) "No balance data available"))))))

(deftest trades-sit-beside-a-wide-order-book-test
  (let [beside? #(some? (support/find-by-data-role % "orderbook-beside-trades"))]
    (is (false? (beside? (page desktop {}))))
    (is (true? (beside? (page desktop {:panes {:book-width 520}}))))
    (is (false? (beside? (page narrow {:panes {:book-width 520}}))))
    (is (true? (beside? (page desktop {:pane-preview {:trades-beside-book? true}})))
        "already while the line is being dragged"))
  (let [tabs (fn [state]
               (let [view-node (l2-orderbook-view/l2-orderbook-view state)]
                 (mapv #(contains? (support/node-class-set (support/find-by-data-role view-node %)) "text-white")
                       ["orderbook-tab-button-orderbook" "orderbook-tab-button-trades"])))
        state {:coin "BTC" :market {:base "BTC"} :orderbook-ui {:active-tab :trades}}]
    (is (= [false true] (tabs state)))
    (is (= [true true] (tabs (assoc state :trades-beside-book? true))))))

(deftest a-menu-offers-the-set-sizes-of-its-line-test
  (let [menu (fn [geometry line-id]
               (pane-dividers/size-menu {:geometry geometry :panes {} :menu line-id}))
        choices (fn [menu-node]
                  (->> (support/find-all-nodes menu-node #(= "menuitemradio" (get-in % [1 :role])))
                       (mapv (fn [item] [(first (support/collect-strings item))
                                         (get-in item [1 :aria-checked])
                                         (get-in item [1 :on :click])]))))]
    (is (= [["Narrow" "false" [[:actions/set-trade-panes {:book-width 260}]]]
            ["Default" "true" [[:actions/set-trade-panes {:book-width nil}]]]
            ["Wide" "false" [[:actions/set-trade-panes {:book-width 400}]]]
            ["Book + trades" "false" [[:actions/set-trade-panes {:book-width 520}]]]]
           (choices (menu desktop :book))))
    (is (= ["Tabs only" "Default" "Half" "Tallest"] (map first (choices (menu desktop :account)))))
    (is (= [[:actions/reset-trade-panes]]
           (get-in (part (menu desktop :account) "trade-pane-menu-reset") [:on :click])))
    (is (= [[:actions/close-trade-pane-menu]]
           (get-in (part (menu desktop :account) "trade-pane-menu-backdrop") [:on :click])))
    (is (nil? (menu desktop nil)))
    (is (nil? (menu narrow :book)) "the book has no width of its own there")
    (is (nil? (menu {:viewport-width 1440} :book)) "nothing is measured yet")))

(deftest marks-show-the-size-and-where-the-line-catches-test
  (let [short-window {:width 1280 :height 507 :viewport-width 1280 :viewport-height 620}
        guides (fn [geometry line on-screen]
                 (->> (support/find-all-nodes (pane-marks/marks geometry line on-screen {:x 700 :y 300})
                                              #(= "trade-pane-guide" (get-in % [1 :data-role])))
                      (mapv (fn [guide] [(support/node-text guide)
                                         (select-keys (get-in guide [1 :style]) [:right :top :height])]))))
        on-screen {:book-width 412 :account-height 270 :account-hidden? false}]
    (is (= "Order book 412 px Trades joins at 520 px"
           (support/node-text (support/find-by-data-role (pane-marks/marks desktop :book on-screen nil)
                                                         "trade-pane-label"))))
    (is (= [["Default" {:right "600px" :top "53px" :height "464px"}]
            ["Book + trades" {:right "840px" :top "53px" :height "464px"}]]
           (guides desktop :book on-screen))
        "below the market bar")
    (is (= {:top "173px" :height "344px"}
           (-> (guides (assoc desktop :market-bar-height 53 :market-bar-bottom 173) :book on-screen)
               first second (select-keys [:top :height])))
        "and below it still where a short window is scrolled")
    (is (= {:top "91px" :height "426px"}
           (-> (guides (assoc desktop :market-bar-height 91) :book on-screen) first second (select-keys [:top :height]))))
    (is (= [["Default" {:top "517px"}] ["Tabs only" {:top "737px"}]]
           (guides desktop :account on-screen)))
    (is (= [["Default" {:top "325px"}] ["Tabs only" {:top "457px"}]]
           (guides short-window :account (assoc on-screen :account-height 192)))
        "in a window that scrolls they are where the line would stop, not past the bottom")))
