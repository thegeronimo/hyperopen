(ns hyperopen.views.account-info.tabs.positions.risk-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.views.account-info.holding-detail :as holding-detail]
            [hyperopen.views.account-info.risk-detail :as detail]
            [hyperopen.views.account-info.tabs.positions.risk :as risk]
            [hyperopen.views.account-info.test-support.hiccup :as hiccup]))

(def trade-key ["mainnet" "alice" :base "BTC" 1 :long])

(def loaded
  {:coin "BTC" :key trade-key :q 1 :reported-entry 100 :quote "USDC" :now 1000 :age 60000 :gross 5
   :realized 0 :unrealized 5 :fees 1 :funding 0 :net 4 :risk 2 :mode :cross})

(defn row [data]
  {:position {:coin "BTC" :entryPx "100"} :size-num 1 :side :long :coin-label "BTC" :row-key "BTC"
   :size-display "1 BTC" :pnl-num 5 :analytics data})

(defn text [node] (str/join " " (hiccup/collect-strings node)))

(defn shimmers [node]
  (hiccup/count-nodes node #(contains? (hiccup/node-class-set %) "ui-loading-shimmer")))

(defn panel [data] (detail/panel (row data) {}))

(defn sort-button [book label]
  (hiccup/find-first-node book #(= (str "Sort by " label) (get-in % [1 :aria-label]))))

(deftest unfamiliar-columns-explain-themselves
  (let [book (risk/book [] {} nil nil nil nil)]
    (doseq [[label words] [["Trade P&L" "partial closes"] ["MAE" "Maximum adverse excursion"]
                           ["MFE" "Maximum favorable excursion"] ["Giveback" "best point"]
                           ["1h Risk" "standard deviation"]]
            :let [button (sort-button book label)
                  id (get-in button [1 :aria-describedby])]]
      (testing label
        (is (some? id))
        (is (str/includes? (text (hiccup/find-first-node button #(= id (get-in % [1 :id])))) words))))
    (doseq [label ["Coin" "Age"]]
      (is (nil? (get-in (sort-button book label) [1 :aria-describedby]))))))

(deftest each-loading-step-names-itself-and-hides-only-what-is-missing
  (let [fills (panel {:loading? true :forecasting? true})
        prices (panel (assoc loaded :pricing? true))
        done (panel loaded)
        status #(text (hiccup/find-by-data-role % "risk-chart-loading"))]
    (is (str/includes? (status fills) "Finding your opening trade…"))
    (is (str/includes? (status fills) "Step 1 of 2"))
    (is (str/includes? (status prices) "Loading price history…"))
    (is (str/includes? (status prices) "Step 2 of 2"))
    (is (str/includes? (text prices) "+$4.00"))
    (is (not (str/includes? (text fills) "Couldn")))
    (is (> (shimmers fills) (shimmers prices) 0))
    (is (nil? (hiccup/find-by-data-role done "risk-chart-loading")))
    (is (zero? (shimmers done)))))

(deftest finished-without-data-says-why-instead-of-loading
  (doseq [[data words] [[{:failed? true} "Trying again automatically"]
                        [{} "verify the opening trade"]
                        [(assoc loaded :coverage :partial) "Price history isn’t available right now"]]
          :let [node (panel data)]]
    (is (str/includes? (text node) words))
    (is (zero? (shimmers node)))))

(deftest a-market-without-history-never-loads
  (let [other (-> (row nil) (assoc-in [:position :coin] "xyz:GOLD") (assoc :dex-label "bad label"))
        id (:analytics-key (risk/join-row {} other))
        analytics (:analytics (risk/join-row {:expanded-risk id} other))
        native (:analytics (risk/join-row {:expanded-risk "BTC"} (row nil)))]
    (is (:loading? native))
    (is (= [true false] ((juxt :unsupported? :loading?) analytics)))))

(deftest opening-a-watched-position-starts-loading-its-prices
  (let [watched (assoc loaded :watching? true)
        joined #(:analytics (risk/join-row (assoc % :analytics {:rows {"BTC" watched}}) (row nil)))]
    (is (nil? (:pricing? (joined {}))))
    (is (true? (:pricing? (joined {:expanded-risk trade-key}))))))

(deftest a-lost-connection-is-not-reported-as-progress
  (doseq [data [{:loading? true :offline? true} (assoc loaded :pricing? true :offline? true)]
          :let [status (text (hiccup/find-by-data-role (panel data) "risk-chart-loading"))]]
    (is (str/includes? status "Waiting for connection…"))
    (is (not (str/includes? status "Step")))))

(deftest a-spot-holding-loads-the-same-way
  (let [holding (merge loaded {:base "HYPE" :spot? true :entry 100 :observed-ms 0})
        view #(holding-detail/panel {:selection-coin "HYPE" :total-balance 1 :amount-decimals 2 :pnl-value 5}
                                    {:analytics {:holding %}})
        fills (view {:base "HYPE" :spot? true :q 1 :loading? true})
        prices (view (assoc holding :pricing? true))]
    (is (str/includes? (text fills) "Finding your first purchase…"))
    (is (str/includes? (text prices) "Loading price history…"))
    (is (pos? (shimmers prices)))
    (is (zero? (shimmers (view holding))))
    (is (str/includes? (text (view {:base "HYPE" :q 1 :failed? true})) "Trying again automatically"))))
