(ns hyperopen.views.account-info.projections.positions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.projections.positions :as positions]
            [hyperopen.views.account-info.vm :as vm]))

(def ^:private dex "xyz")

(def ^:private base-universe-pool
  ["BTC" "ETH" "SOL" "GOLD" "AAPL"])

(def ^:private base-position-pool
  ["BTC" "ETH" "SOL" "GOLD" "AAPL" "DOGE"])

(def ^:private dex-universe-pool
  ["xyz:GOLD" "xyz:TSLA" "SILVER" "xyz:NVDA"])

(def ^:private dex-position-pool
  ["GOLD" "xyz:GOLD" "TSLA" "xyz:SILVER" "SILVER" "NVDA" "xyz:PLTR"])

(def ^:private positive-price-gen
  (gen/fmap (fn [n] (/ (inc n) 8))
            (gen/large-integer* {:min 0 :max 800000})))

(def ^:private ctx-mark-gen
  (gen/one-of [(gen/fmap str positive-price-gen)
               positive-price-gen
               (gen/elements ["0" "-1.5" "abc" "" nil 0 -3])]))

(def ^:private provided-mark-gen
  (gen/one-of [(gen/fmap str positive-price-gen)
               positive-price-gen]))

(defn- distinct-subset-gen
  [pool]
  (gen/fmap (fn [picks] (vec (distinct picks)))
            (gen/vector (gen/elements pool) 0 (count pool))))

(def ^:private mark-source-gen
  (gen/elements [:none :none :none :nested-markPx :nested-markPrice :row-markPx :row-markPrice]))

(defn- position-row-gen
  [coin]
  (gen/let [source mark-source-gen
            mark provided-mark-gen]
    (let [position {:coin coin :szi "1" :entryPx "100"}]
      (case source
        :none {:position position}
        :nested-markPx {:position (assoc position :markPx mark)}
        :nested-markPrice {:position (assoc position :markPrice mark)}
        :row-markPx {:position position :markPx mark}
        :row-markPrice {:position position :markPrice mark}))))

(defn- positions-gen
  [pool]
  (gen/bind (distinct-subset-gen pool)
            (fn [coins]
              (apply gen/tuple (map position-row-gen coins)))))

(defn- universe-state-gen
  [pool]
  (gen/let [names (distinct-subset-gen pool)
            marks (gen/vector ctx-mark-gen (count names))
            ctx-count (gen/choose 0 (count names))]
    {:meta {:universe (mapv (fn [name] {:name name}) names)}
     :assetCtxs (vec (take ctx-count (map (fn [mark] {:markPx mark}) marks)))}))

(def ^:private positions-case-gen
  (gen/let [base-universe (universe-state-gen base-universe-pool)
            base-positions (positions-gen base-position-pool)
            dex-universe (universe-state-gen dex-universe-pool)
            dex-positions (positions-gen dex-position-pool)
            include-dex? gen/boolean]
    {:webdata2 (assoc base-universe :clearinghouseState {:assetPositions (vec base-positions)})
     :perp-dex-states (if include-dex?
                        {dex (assoc dex-universe :assetPositions (vec dex-positions))}
                        {})}))

(defn- reference-number
  [value]
  (let [n (cond
            (number? value) value
            (string? value) (js/parseFloat value)
            :else js/NaN)]
    (when-not (js/isNaN n) n)))

(defn- positive-mark-table
  [{:keys [meta assetCtxs]}]
  (into {}
        (keep-indexed (fn [idx {:keys [name]}]
                        (let [mark (reference-number (get-in assetCtxs [idx :markPx]))]
                          (when (and (some? mark) (pos? mark))
                            [name mark]))))
        (:universe meta)))

(defn- mark-candidates
  [coin row-dex]
  (let [base (if (str/includes? coin ":") (second (str/split coin #":" 2)) coin)]
    (distinct (remove nil? [coin (when row-dex (str row-dex ":" base)) base]))))

(defn- expected-position-mark
  [row row-dex mark-table]
  (let [position (:position row)]
    (cond
      (some? (reference-number (:markPx position))) (:markPx position)
      (some? (reference-number (:markPrice position))) nil
      (some? (reference-number (:markPx row))) (reference-number (:markPx row))
      (some? (reference-number (:markPrice row))) (reference-number (:markPrice row))
      :else (some #(get mark-table %) (mark-candidates (:coin position) row-dex)))))

(defn- row-key
  [row-dex coin]
  [row-dex coin])

(defn- expected-marks
  [{:keys [webdata2 perp-dex-states]}]
  (let [base-table (positive-mark-table webdata2)
        base (map (fn [row]
                    [(row-key nil (get-in row [:position :coin]))
                     (expected-position-mark row nil base-table)])
                  (get-in webdata2 [:clearinghouseState :assetPositions]))
        extra (mapcat (fn [[row-dex state]]
                        (let [table (positive-mark-table state)]
                          (map (fn [row]
                                 [(row-key row-dex (get-in row [:position :coin]))
                                  (expected-position-mark row row-dex table)])
                               (:assetPositions state))))
                      perp-dex-states)]
    (into {} (concat base extra))))

(defn- actual-marks
  [rows]
  (into {}
        (map (fn [row]
               [(row-key (:dex row) (get-in row [:position :coin]))
                (get-in row [:position :markPx])]))
        rows))

(deftest collect-positions-fills-missing-mark-from-positive-universe-context-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [webdata2 perp-dex-states] :as case} positions-case-gen]
                  (let [rows (positions/collect-positions webdata2 perp-dex-states)]
                    (and (= (count (expected-marks case)) (count rows))
                         (= (expected-marks case) (actual-marks rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private market-coin-pool
  ["BTC" "ETH" "SOL" "xyz:GOLD" "xyz:TSLA" "xyz:SOL"])

(def ^:private vm-base-position-pool
  ["BTC" "ETH" "SOL" "xyz:GOLD" "xyz:TSLA" "abc:ETH" "qq:BTC"])

(def ^:private vm-dex-position-pool
  ["GOLD" "TSLA" "xyz:GOLD" "SOL" "abc:SOL" "qq:ETH" "NVDA" "abc:GOLD"])

(def ^:private market-mark-gen
  (gen/one-of [positive-price-gen
               (gen/fmap str positive-price-gen)
               (gen/elements [0 -2 nil "0"])]))

(def ^:private vm-case-gen
  (gen/let [market-coins (distinct-subset-gen market-coin-pool)
            market-marks (gen/vector market-mark-gen (count market-coins))
            base-positions (positions-gen vm-base-position-pool)
            dex-positions (positions-gen vm-dex-position-pool)
            include-dex? gen/boolean]
    {:market-by-key (into {}
                          (map (fn [coin mark]
                                 [(str "perp:" coin) {:key (str "perp:" coin)
                                                      :coin coin
                                                      :market-type :perp
                                                      :mark mark}])
                               market-coins
                               market-marks))
     :base-positions (vec base-positions)
     :perp-dex-clearinghouse (if include-dex?
                               {dex {:assetPositions (vec dex-positions)}}
                               {})}))

(defn- market-mark-table
  [market-by-key]
  (into {}
        (keep (fn [{:keys [coin mark]}]
                (let [mark* (reference-number mark)]
                  (when (and (some? mark*) (pos? mark*))
                    [coin mark*]))))
        (vals market-by-key)))

(defn- expected-vm-position-mark
  [row row-dex mark-table]
  (let [position (:position row)]
    (cond
      (some? (reference-number (:markPx position))) (:markPx position)
      (some? (reference-number (:markPrice position))) (reference-number (:markPrice position))
      :else (expected-position-mark row row-dex mark-table))))

(defn- expected-vm-marks
  [{:keys [market-by-key base-positions perp-dex-clearinghouse]}]
  (let [table (market-mark-table market-by-key)]
    (into {}
          (concat
           (map (fn [row]
                  [(row-key nil (get-in row [:position :coin]))
                   (expected-vm-position-mark row nil table)])
                base-positions)
           (mapcat (fn [[row-dex {:keys [assetPositions]}]]
                     (map (fn [row]
                            [(row-key row-dex (get-in row [:position :coin]))
                             (expected-vm-position-mark row row-dex table)])
                          assetPositions))
                   perp-dex-clearinghouse)))))

(defn- vm-positions-state
  [{:keys [market-by-key base-positions perp-dex-clearinghouse]}]
  {:account-info {:selected-tab :positions}
   :asset-selector {:market-by-key market-by-key}
   :webdata2 {:clearinghouseState {:assetPositions base-positions}}
   :orders {:open-orders []
            :open-orders-snapshot []
            :open-orders-snapshot-by-dex {}
            :order-history []}
   :spot {:meta nil
          :clearinghouse-state nil}
   :account {:mode :classic}
   :perp-dex-clearinghouse perp-dex-clearinghouse})

(deftest account-info-vm-fills-missing-position-mark-from-market-mark-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [case vm-case-gen]
                  (vm/reset-account-info-vm-cache!)
                  (let [rows (:positions (vm/account-info-vm (vm-positions-state case)))
                        expected (expected-vm-marks case)]
                    (and (= (count expected) (count rows))
                         (= expected (actual-marks rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
