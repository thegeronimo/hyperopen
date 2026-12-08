(ns hyperopen.views.account-info.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.account-info.projections :as projections]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.tabs.open-orders :as open-orders]
            [hyperopen.views.account-info.vm :as vm]))

(def ^:private coin-gen (gen/elements ["BTC" "ETH" "SOL" "HYPE"]))

(def ^:private dex-gen (gen/elements [nil nil "a" "b"]))

(def ^:private positive-px-gen
  (gen/fmap (fn [n] (str (/ n 4))) (gen/choose 1 4000)))

(def ^:private trigger-px-gen
  (gen/frequency [[6 positive-px-gen]
                  [1 (gen/return "0")]
                  [1 (gen/return "")]
                  [1 (gen/return nil)]]))

(def ^:private side-gen (gen/elements [:tp :sl nil]))

(def ^:private side-style-gen (gen/elements [:tpsl-short :tpsl-long :type]))

(defn- side-fields
  [side style]
  (case [side style]
    [:tp :tpsl-short] {:tpsl "tp"}
    [:sl :tpsl-short] {:tpsl "sl"}
    [:tp :tpsl-long] {:tpsl "Take Profit"}
    [:sl :tpsl-long] {:tpsl "Stop Loss"}
    [:tp :type] {:type "Take Profit Market"}
    [:sl :type] {:type "Stop Market"}
    {:type "Limit"}))

(defn- order-spec-gen
  [idx]
  (gen/fmap
   (fn [[coin dex side style px reduce-only? position-tpsl?]]
     {:coin coin
      :dex dex
      :side side
      :trigger-px px
      :reduce-only reduce-only?
      :is-position-tpsl position-tpsl?
      :oid (inc idx)
      :style style})
   (gen/tuple coin-gen dex-gen side-gen side-style-gen trigger-px-gen gen/boolean gen/boolean)))

(def ^:private order-specs-gen
  (gen/bind (gen/choose 0 8)
            (fn [n]
              (gen/bind (gen/shuffle (vec (range n)))
                        (fn [times]
                          (gen/fmap (fn [specs]
                                      (mapv (fn [spec t]
                                              (assoc spec :time-ms (+ 1700000000000 (* 1000 t))))
                                            specs
                                            times))
                                    (apply gen/tuple (map order-spec-gen (range n)))))))))

(defn- spec->normalized-order
  [{:keys [coin dex side style trigger-px reduce-only is-position-tpsl oid time-ms]}]
  (merge {:coin coin
          :dex dex
          :oid oid
          :trigger-px trigger-px
          :reduce-only reduce-only
          :is-position-tpsl is-position-tpsl
          :time-ms time-ms
          :time time-ms
          :is-trigger true}
         (side-fields side style)))

(defn- positive-px?
  [px]
  (and (string? px) (seq px) (pos? (js/parseFloat px))))

(defn- eligible-for?
  [side position order-spec]
  (and (= side (:side order-spec))
       (positive-px? (:trigger-px order-spec))
       (or (:reduce-only order-spec) (:is-position-tpsl order-spec))
       (= (:coin position) (:coin order-spec))
       (or (nil? (:dex position))
           (nil? (:dex order-spec))
           (= (:dex position) (:dex order-spec)))))

(defn- expected-trigger-px
  [side position order-specs]
  (->> order-specs
       (filter #(eligible-for? side position %))
       (sort-by :time-ms >)
       first
       :trigger-px))

(def ^:private attach-tpsl
  (deref #'vm/attach-position-tpsl-trigger-prices))

(deftest position-tpsl-trigger-prices-follow-newest-eligible-order-per-side-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs order-specs-gen
                               position-coins (gen/vector coin-gen 1 4)
                               position-dexes (gen/vector dex-gen 4)]
                  (let [positions (mapv (fn [coin dex]
                                          {:position {:coin coin} :dex dex})
                                        position-coins
                                        position-dexes)
                        orders (mapv spec->normalized-order specs)
                        attached (attach-tpsl positions orders)]
                    (and (= (count positions) (count attached))
                         (every?
                          (fn [row]
                            (let [position {:coin (get-in row [:position :coin])
                                            :dex (:dex row)}]
                              (and (= (expected-trigger-px :tp position specs)
                                      (:position-tp-trigger-px row))
                                   (= (expected-trigger-px :sl position specs)
                                      (:position-sl-trigger-px row)))))
                          attached)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest position-tpsl-attachment-keeps-position-rows-otherwise-unchanged-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [specs order-specs-gen
                               coin coin-gen]
                  (let [position {:position {:coin coin :szi "1"} :dex nil :extra 7}
                        [row] (attach-tpsl [position] (mapv spec->normalized-order specs))]
                    (= (dissoc position :position-tp-trigger-px :position-sl-trigger-px)
                       (dissoc row :position-tp-trigger-px :position-sl-trigger-px)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private nesting-gen
  (gen/elements [:flat :t-trigger :trigger :wrapped-t-trigger :wrapped-flat]))

(def ^:private trigger-condition-gen
  (gen/elements [nil "Above" "Below" "N/A" "Price above 95"]))

(def ^:private trigger-condition-key-gen
  (gen/elements [:triggerCondition :triggerCond]))

(defn- raw-order
  [nesting {:keys [coin oid px tpsl reduce-only condition condition-key]}]
  (let [base {:coin coin :oid oid :reduceOnly reduce-only :timestamp 1700000000000}
        trigger (cond-> {:triggerPx px :tpsl tpsl}
                  (some? condition) (assoc (or condition-key :triggerCondition) condition))]
    (case nesting
      :flat (merge base trigger {:isTrigger true})
      :t-trigger (assoc base :t {:trigger trigger})
      :trigger (assoc base :trigger trigger)
      :wrapped-t-trigger {:order (assoc base :t {:trigger trigger})}
      :wrapped-flat {:order (merge base trigger {:isTrigger true})})))

(deftest normalized-open-order-trigger-fields-are-independent-of-payload-nesting-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [nesting nesting-gen
                               coin coin-gen
                               oid (gen/choose 1 1000)
                               px positive-px-gen
                               tpsl (gen/elements ["tp" "sl"])
                               reduce-only gen/boolean
                               condition trigger-condition-gen
                               condition-key trigger-condition-key-gen]
                  (let [order (projections/normalize-open-order
                               (raw-order nesting {:coin coin :oid oid :px px
                                                   :tpsl tpsl :reduce-only reduce-only
                                                   :condition condition
                                                   :condition-key condition-key}))]
                    (and (= px (:trigger-px order))
                         (= tpsl (:tpsl order))
                         (= condition (:trigger-condition order))
                         (true? (:is-trigger order))
                         (= coin (:coin order))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dex-key-gen (gen/elements [:dex-a :dex-b :dex-c "dex-d"]))

(deftest open-orders-by-dex-tags-every-row-with-its-source-dex-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [dex-keys (gen/fmap vec (gen/set dex-key-gen {:max-elements 4}))
                               shapes (gen/vector (gen/vector gen/boolean 0 3) 4)]
                  (let [by-dex (into {}
                                     (map-indexed
                                      (fn [i dex-key]
                                        [dex-key
                                         (vec (map-indexed
                                               (fn [j wrapped?]
                                                 (let [oid (+ (* 100 i) j 1)
                                                       row {:coin "BTC" :oid oid}]
                                                   (if wrapped? {:order row} row)))
                                               (nth shapes i)))]))
                                     dex-keys)
                        expected (into {}
                                       (for [[dex-key rows] by-dex
                                             row rows]
                                         [(str (or (:oid row) (get-in row [:order :oid])))
                                          (name dex-key)]))
                        actual (into {}
                                     (map (fn [row]
                                            (let [order (projections/normalize-open-order row)]
                                              [(str (:oid order)) (some-> (:dex order) name)])))
                                     (projections/open-orders-by-dex by-dex))]
                    (= expected actual))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- expected-tpsl-copy
  [tp-px sl-px]
  (letfn [(side-text [px]
            (if (positive-px? px) (shared/format-trade-price px) "--"))]
    (str (side-text tp-px) " / " (side-text sl-px))))

(def ^:private tpsl-copy-px-gen
  (gen/frequency [[6 positive-px-gen]
                  [1 (gen/return "0")]
                  [1 (gen/return "-12.5")]
                  [1 (gen/return "")]
                  [1 (gen/return nil)]]))

(def ^:private tp-trigger-location-gen
  (gen/elements [[:row :position-tp-trigger-px]
                 [:row :tp-trigger-px]
                 [:row :tpTriggerPx]
                 [:row :takeProfitPx]
                 [:position :tpTriggerPx]
                 [:position :takeProfitTriggerPx]]))

(def ^:private sl-trigger-location-gen
  (gen/elements [[:row :position-sl-trigger-px]
                 [:row :sl-trigger-px]
                 [:row :slTriggerPx]
                 [:row :stopLossPx]
                 [:position :slTriggerPx]
                 [:position :stopLossTriggerPx]]))

(defn- place-trigger
  [row [level k] px]
  (if (nil? px)
    row
    (case level
      :row (assoc row k px)
      :position (assoc-in row [:position k] px))))

(deftest position-row-tpsl-copy-shows-positive-triggers-and-dashes-otherwise-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin coin-gen
                               tp-px tpsl-copy-px-gen
                               sl-px tpsl-copy-px-gen
                               tp-location tp-trigger-location-gen
                               sl-location sl-trigger-location-gen]
                  (let [row (-> {:position {:coin coin :szi "1.0" :entryPx "10"}}
                                (place-trigger tp-location tp-px)
                                (place-trigger sl-location sl-px))]
                    (= (expected-tpsl-copy tp-px sl-px)
                       (:tpsl-copy (positions-vm/position-row-vm row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tpsl-order-type-gen
  (gen/elements ["Take Profit Market" "Take Profit Limit" "Stop Market" "Stop Limit"
                 "Stop Loss" "take market" "TAKE LIMIT" "stop market"]))

(def ^:private plain-order-type-gen
  (gen/elements ["Limit" "Market" "Scale" "TWAP" nil]))

(def ^:private open-order-tpsl-label-gen
  (gen/elements [[true "tp"] [true "sl"] [true "TP"] [true "Sl"]
                 [false nil] [false "x"] [false "tpsl"]]))

(deftest open-order-tp-sl-cell-marks-position-tpsl-and-reduce-only-tpsl-orders-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [position-tpsl? gen/boolean
                               reduce-only? gen/boolean
                               [tpsl-label? tpsl] open-order-tpsl-label-gen
                               [tpsl-type? order-type] (gen/one-of
                                                        [(gen/fmap #(vector true %) tpsl-order-type-gen)
                                                         (gen/fmap #(vector false %) plain-order-type-gen)])]
                  (let [order (cond-> {:coin "BTC"
                                       :is-position-tpsl position-tpsl?
                                       :reduce-only reduce-only?}
                                (some? tpsl) (assoc :tpsl tpsl)
                                (some? order-type) (assoc :type order-type))
                        expected (if (or position-tpsl?
                                         (and reduce-only? (or tpsl-label? tpsl-type?)))
                                   "TP/SL"
                                   "-- / --")]
                    (= expected (open-orders/format-tp-sl order)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- account-state
  [coin by-dex-orders]
  {:account-info {:selected-tab :positions}
   :webdata2 {:clearinghouseState
              {:assetPositions [{:position {:coin coin
                                            :szi "1.0"
                                            :entryPx "10"
                                            :positionValue "10"
                                            :unrealizedPnl "0.5"
                                            :returnOnEquity "0.1"
                                            :liquidationPx "5"
                                            :marginUsed "1"
                                            :cumFunding {:allTime "0"}}}]}}
   :orders {:open-orders []
            :open-orders-snapshot []
            :open-orders-snapshot-by-dex {:dex-a by-dex-orders}}
   :spot {:meta nil :clearinghouse-state nil}
   :account {:mode :classic}
   :perp-dex-clearinghouse {}})

(deftest account-info-vm-surfaces-nested-position-tpsl-triggers-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [coin coin-gen
                               tp-px positive-px-gen
                               sl-px positive-px-gen
                               tp-nesting (gen/elements [:t-trigger :wrapped-t-trigger])
                               sl-nesting (gen/elements [:t-trigger :wrapped-t-trigger])]
                  (vm/reset-account-info-vm-cache!)
                  (let [orders [(raw-order tp-nesting {:coin coin :oid 1 :px tp-px
                                                       :tpsl "tp" :reduce-only true})
                                (raw-order sl-nesting {:coin coin :oid 2 :px sl-px
                                                       :tpsl "sl" :reduce-only true})]
                        row (first (:positions (vm/account-info-vm (account-state coin orders))))]
                    (and (= tp-px (:position-tp-trigger-px row))
                         (= sl-px (:position-sl-trigger-px row))
                         (= (expected-tpsl-copy tp-px sl-px)
                            (:tpsl-copy (positions-vm/position-row-vm row)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
