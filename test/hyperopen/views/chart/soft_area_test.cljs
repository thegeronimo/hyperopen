(ns hyperopen.views.chart.soft-area-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.risk-chart :as risk-chart]
            [hyperopen.views.active-asset.volatility :as volatility]))

(defn- node-attrs [chart k value]
  (second (hiccup/find-first-node chart #(= value (get-in % [1 k])))))

(defn- pnl [values gaps]
  (let [points (mapv (fn [t v] {:at t :from t :source :mark :q 1 :p v :best v :worst v})
                     (range) values)]
    (risk-chart/chart {:points points :opened-at 0 :as-of (dec (count points)) :gaps gaps
                       :peak (apply max-key :p points) :trough (apply min-key :p points)}
                      nil)))

(deftest pnl-gradients-meet-at-zero
  (let [chart (pnl [0 -1 3 2] [])
        gain (node-attrs chart :id "position-risk-gain")
        loss (node-attrs chart :id "position-risk-loss")]
    (is (= "0 0 100 100" (:viewBox (node-attrs chart :data-role "risk-curve"))))
    (is (= 75 (:y2 gain) (:y2 loss)))
    (is (< (:y1 gain) (:y2 gain)))
    (is (> (:y1 loss) (:y2 loss)))
    (is (some? (node-attrs chart :clip-path "url(#position-risk-gain-clip)")))
    (is (some? (node-attrs chart :clip-path "url(#position-risk-loss-clip)")))))

(deftest pnl-does-not-fill-across-missing-observations
  (let [chart (pnl [0 1 2 1 0] [[1 2]])
        d (:d (node-attrs chart :fill "url(#position-risk-gain)"))]
    (is (= "M0 100 L25 50 V100 H0 Z M50 0 L75 50 L100 100 V100 H50 Z" d))
    (is (nil? (node-attrs chart :id "position-risk-loss")))
    (is (nil? (node-attrs (pnl [0 -2 -1] []) :id "position-risk-gain")))
    (is (nil? (node-attrs (pnl [0] []) :fill "url(#position-risk-gain)")))))

(deftest volatility-closes-each-run-independently
  (let [render @#'volatility/history-chart
        chart (render [[0 30] [1 40] [2 nil] [3 35] [4 30]])
        d (:d (node-attrs chart :fill "url(#market-volatility-fill)"))]
    (is (= 2 (count (re-seq #"V61 H" d))))
    (is (= 2 (count (re-seq #" Z" d))))
    (is (nil? (render [[0 nil] [1 nil]])))))
