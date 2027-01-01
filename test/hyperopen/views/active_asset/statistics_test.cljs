(ns hyperopen.views.active-asset.statistics-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.views.active-asset.row :as row]
            [hyperopen.views.active-asset.statistics :as statistics]
            [hyperopen.views.active-asset.test-support :as support]))

(deftest an-upright-wheel-scrolls-the-numbers-test
  (let [turn (fn [left dx dy] (statistics/wheel-target {:left left :most 80 :dx dx :dy dy}))]
    (is (= 60 (turn 0 0 60)))
    (is (= 80 (turn 60 0 300)) "stops at the last number")
    (is (= 0 (turn 30 0 -300)))
    (testing "the page keeps the turn"
      (is (nil? (turn 80 0 60)) "at the end")
      (is (nil? (turn 79.6 0 60)) "a rounded end counts as the end")
      (is (nil? (turn 0 0 -60)) "at the start")
      (is (nil? (statistics/wheel-target {:left 0 :most 0 :dx 0 :dy 60})) "when every number is in view")
      (is (nil? (turn 0 40 10)) "when the wheel goes sideways by itself"))))

(deftest the-wheel-and-an-open-tooltip-share-the-scroller-test
  (let [events (fn [tooltip-id]
                 (get-in (statistics/desktop-statistics-scroll-region [:div] tooltip-id) [1 :on]))]
    (is (= #{:wheel} (set (keys (events nil)))))
    (is (= #{:wheel :scroll} (set (keys (events "funding:BTC")))))
    (is (= [[:actions/set-funding-tooltip-pinned "funding:BTC" false]
            [:actions/set-funding-tooltip-visible "funding:BTC" false]]
           (:scroll (events "funding:BTC"))))))

(defn- numbers
  [market]
  (let [view-node (support/with-viewport-width
                    1280
                    #(row/active-asset-row {:coin "SOL" :mark 87.0 :oracle 86.9 :change24h 1.2 :change24hPct 1.4
                                            :volume24h 1000 :openInterest 100 :fundingRate 0.001}
                                           market
                                           {:visible-dropdown nil}
                                           {:asset-selector {:missing-icons #{}}}))
        cells (atom [])]
    (letfn [(walk [node]
              (cond
                (and (vector? node) (= "active-asset-stat-cell" (:data-role (when (map? (second node)) (second node)))))
                (swap! cells conj node)
                (sequential? node) (run! walk node)))]
      (walk view-node))
    @cells))

(deftest the-numbers-stand-in-order-of-use-test
  (let [cells (numbers {:coin "SOL" :symbol "SOL" :base "SOL" :market-type :perp})]
    (is (= ["Mark" "24h Change" "Funding" "Open Interest" "24h Volume" "Volatility" "Oracle"]
           (map (comp first support/collect-strings) cells)))
    (is (support/contains-class? (last cells) "market-stats-oracle") "the first to go in a tight bar")
    (is (= "Oracle $86.90" (some :title (filter map? (tree-seq sequential? seq (first cells)))))
        "the mark price still tells it then")
    (is (support/contains-class? (nth cells 2) "decoration-dashed") "the rate opens a panel"))
  (is (= ["Mark" "24h Change" "24h Volume" "Volatility"]
         (map (comp first support/collect-strings)
              (numbers {:coin "@107" :symbol "HYPE/USDC" :base "HYPE" :market-type :spot})))))
