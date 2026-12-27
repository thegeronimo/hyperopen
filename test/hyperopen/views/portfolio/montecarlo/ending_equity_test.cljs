(ns hyperopen.views.portfolio.montecarlo.ending-equity-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [hyperopen.portfolio.montecarlo.actions :as mc-actions]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.montecarlo.panel :as panel]
            [hyperopen.views.portfolio.vm.montecarlo :as montecarlo]))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private forty-days-of-returns
  (mapv (fn [day] [(* day day-ms) (+ day (* 3 (mod day 2)))])
        (range 40)))

(defn- ending-equities
  "The dollar column of the forecast's outcome table."
  [start-equity]
  (montecarlo/reset-cache!)
  (let [state (assoc-in {} mc-actions/state-path {:method :bootstrap :sims 200})
        table (-> (montecarlo/montecarlo-model
                   state {:strategy-cumulative-rows forty-days-of-returns
                          :strategy-source-version 1
                          :start-equity start-equity
                          :summary-scope :all
                          :summary-time-range :all-time})
                  panel/monte-carlo-card
                  (hiccup/find-by-data-role "portfolio-monte-carlo-terminal-table"))]
    (mapv (fn [row] (hiccup/node-text (nth row 3)))
          (hiccup/find-all-nodes (last table) #(and (= :tr (first %))
                                                    (= :td (first (nth % 2 nil))))))))

(deftest ending-equity-is-no-amount-while-the-total-is-unknown-test
  (is (= (repeat 5 "—") (ending-equities nil))))

(deftest ending-equity-of-an-empty-account-is-zero-test
  (is (= (repeat 5 "$0") (ending-equities 0))))

(deftest ending-equity-grows-from-a-known-total-test
  (let [amounts (ending-equities 1000)]
    (is (= 5 (count amounts)))
    (is (every? #(and (str/starts-with? % "$") (not= "$0" %)) amounts))))
