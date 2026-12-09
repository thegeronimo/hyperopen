(ns hyperopen.views.pnl-share.closed-trade-test
  (:require [clojure.string :as str]
            [cljs.test :refer [deftest is testing]]
            [hyperopen.pnl-share.actions :as actions]
            [hyperopen.views.account-info.tabs.trade-history :as trade-history-tab]
            [hyperopen.views.account-info.tabs.trade-history.shared :as trade-shared]
            [hyperopen.views.pnl-share.card-data :as card-data]
            [hyperopen.views.pnl-share.card-view :as card-view]
            [hyperopen.views.pnl-share.modal :as modal]))

(def ^:private address "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private opened-ms 1787300000000)
(def ^:private closed-ms (+ opened-ms (* 27 3600000) (* 5 60000)))

(def ^:private trip
  {:coin "SOL"
   :coin-label "SOL"
   :dex-label nil
   :side :long
   :opened-ms opened-ms
   :closed-ms closed-ms
   :size 40
   :entry-px 142.08
   :exit-px 168.9
   :realized-pnl 1072.8
   :return-percent 18.876
   :close-fill-ids ["2"]})

(def ^:private snapshot
  {:closed-trade trip :position {:coin "SOL"} :dex nil})

(def ^:private ctx
  {:owner-address address
   :referral-code "sleepy"
   :site-origin "https://hyperopen.xyz"
   :now-ms (+ closed-ms (* 40 86400000))
   :template :neon-arrow})

(defn- card
  ([] (card {}))
  ([overrides] (card-data/closed-trade-card-data trip (merge ctx overrides))))

(defn- strings
  [tree]
  (->> (tree-seq (some-fn vector? seq?) seq tree)
       (filter string?)
       set))

(defn- nodes-by-role
  [tree role]
  (->> (tree-seq (some-fn vector? seq?) seq tree)
       (filter (fn [node]
                 (and (vector? node)
                      (map? (second node))
                      (= role (:data-role (second node))))))
       vec))

(deftest a-closed-card-reports-a-realized-result
  (let [data (card {:options {:show-pnl? true :show-size? true}})]
    (is (true? (:realized? data)))
    (is (= "+18.9%" (:roe-text data)))
    (is (= "+$1,072.80" (:pnl-text data)))
    (is (= "REALIZED P&L" (:roe-label data)))
    (is (= "REALIZED" (:roe-label-compact data)))
    (is (= "EXIT" (:close-price-label data)))
    (is (= "$142.08" (:entry-price-text data)))
    (is (= "$168.90" (:mark-price-text data)) "the exit price fills the mark slot")
    (is (= "40 SOL" (:size-text data)))
    (is (= "Long SOL · closed position, realized" (:summary-line data)))))

(deftest a-closed-card-prints-no-leverage
  (let [data (card)]
    (is (= "LONG" (:leverage-label data)))
    (is (= "LONG" (:position-label data)))))

(deftest held-and-the-stamp-come-from-the-round-trip-not-the-clock
  (let [data (card)]
    (is (= "1d 03h" (:held-text data)))
    (is (= "hyperopen-sol-long-2026-08-22.png" (:file-name data)))
    (is (str/starts-with? (:timestamp-text data) "2026-08-22"))))

(deftest a-closed-card-never-shows-funding
  (is (nil? (:funding-text (card {:template :number-hero
                                  :options {:show-funding? true}})))))

(deftest a-losing-round-trip-is-a-realized-loss
  (let [data (card-data/closed-trade-card-data
              (assoc trip :realized-pnl -40.5 :return-percent -0.71)
              ctx)]
    (is (= :loss (:outcome data)))
    (is (= "REALIZED LOSS" (:roe-label data)))
    (is (= "CERTIFIED L" (:loss-pill data)))))

(deftest every-template-relabels-for-a-closed-trade
  (doseq [template [:neon-arrow :number-hero :solar-courier :solar-eclipse]]
    (testing (name template)
      (let [tree (card-view/card-svg (card {:template template}))
            text (strings tree)]
        (is (not (contains? text "MARK")))
        (is (not (contains? text "Mark Price")))
        (is (not-any? #(str/includes? % "UNREALIZED") text))))))

(deftest solar-cards-say-realized-profit
  (is (contains? (strings (card-view/card-svg (card {:template :solar-eclipse})))
                 "REALIZED PROFIT")))

(defn- modal-state
  []
  {:wallet {:address address}
   :orders {:fills []}
   :pnl-share (assoc (actions/default-pnl-share-state)
                     :open? true
                     :position snapshot
                     :template :neon-arrow)})

(deftest the-modal-builds-the-closed-card-from-its-snapshot
  (let [env {:now-ms (:now-ms ctx) :site-origin "https://hyperopen.xyz"}
        card* (modal/card-for-state (modal-state) env)
        tree (modal/pnl-share-modal-view (modal-state) env)
        toggles (set (map #(:data-field (second %))
                          (nodes-by-role tree "pnl-share-field-toggle")))]
    (is (true? (:realized? card*)))
    (is (not (contains? toggles "show-funding?")) "fills carry no funding to show")
    (is (contains? (strings tree) "Entry / exit price"))))

(deftest saving-names-the-file-for-the-close
  (let [[[effect descriptor]] (actions/save-pnl-share-card-image (modal-state))]
    (is (= :effects/export-pnl-share-card-png effect))
    (is (= {:coin "SOL" :side :long :stamp-ms closed-ms} descriptor))))

(deftest a-short-round-trip-saves-as-short
  (let [state (assoc-in (modal-state) [:pnl-share :position :closed-trade :side] :short)
        [[_ descriptor]] (actions/save-pnl-share-card-image state)]
    (is (= :short (:side descriptor)))))

(defn- fill
  [tid time side size start price closed-pnl]
  {:coin "SOL" :tid tid :time time :side side :sz (str size)
   :startPosition (str start) :px (str price) :closedPnl (str closed-pnl)
   :fee "0.1" :hash (str "0x" tid)})

(def ^:private round-trip-rows
  [(fill 3 3000 "A" 1 1 120 20)
   (fill 2 2000 "A" 1 2 110 10)
   (fill 1 1000 "B" 2 0 100 0)])

(defn- triggers
  [rows state]
  (nodes-by-role (trade-history-tab/trade-history-table rows state) "pnl-share-trigger"))

(deftest closing-fills-of-a-round-trip-carry-the-share-button
  (let [found (triggers round-trip-rows {:pnl-share? true})
        snapshots (map #(get-in (second %) [:on :click 0 1]) found)]
    (is (= 2 (count found)) "both closes on the desktop table")
    (is (every? #(= :actions/open-pnl-share-card (get-in (second %) [:on :click 0 0])) found))
    (is (every? #(= "SOL" (get-in % [:closed-trade :coin-label])) snapshots))
    (is (every? #(= {:coin "SOL"} (:position %)) snapshots))))

(deftest no-share-button-without-a-finished-round-trip
  (testing "the position is still open"
    (is (empty? (triggers (rest round-trip-rows) {:pnl-share? true}))))
  (testing "spectating someone else's account"
    (is (empty? (triggers round-trip-rows {:pnl-share? false}))))
  (testing "a table that did not ask for sharing, such as TWAP fills"
    (is (empty? (triggers round-trip-rows {})))))

(deftest the-chart-history-supplies-an-opening-fill-the-table-lost
  (let [table-rows (vec (take 2 round-trip-rows))]
    (is (empty? (triggers table-rows {:pnl-share? true})))
    (is (= 2 (count (triggers table-rows {:pnl-share? true
                                          :pnl-share-history-fills round-trip-rows}))))))

(deftest an-expanded-phone-card-has-its-own-share-button
  (let [row-id (trade-shared/trade-history-row-id (first round-trip-rows))
        found (triggers round-trip-rows {:pnl-share? true
                                         :mobile-expanded-card {:trade-history row-id}})
        buttons (filter #(contains? (set (rest %)) "Share") found)]
    (is (= 3 (count found)))
    (is (= 1 (count buttons)) "beside the explorer link, never inside it")))
