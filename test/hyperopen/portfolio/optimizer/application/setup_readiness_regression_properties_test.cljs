(ns hyperopen.portfolio.optimizer.application.setup-readiness-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-order-table :as order-table]))

(defn- two-point-history
  [coin]
  [coin [{:time 1000 :close "100"} {:time 2000 :close "110"}]])

(defn- readiness-state
  [{:keys [instruments history-coins market-by-key explicit-prices]}]
  {:asset-selector {:market-by-key (or market-by-key {})}
   :portfolio
   {:optimizer
    {:draft (cond-> {:universe instruments
                     :objective {:kind :minimum-variance}
                     :return-model {:kind :historical-mean}
                     :risk-model {:kind :diagonal-shrink}
                     :constraints {:long-only? true}}
              (seq explicit-prices)
              (assoc :execution-assumptions {:prices-by-id explicit-prices}))
     :runtime {:as-of-ms 2500
               :stale-after-ms 5000
               :funding-periods-per-year 1095}
     :history-data {:candle-history-by-coin (into {} (map two-point-history) history-coins)
                    :funding-history-by-coin {}}}}})

(def ^:private positive-price-gen
  (gen/fmap (fn [n] (/ n 8)) (gen/choose 1 80000)))

(def ^:private mark-raw-gen
  (gen/one-of
   [(gen/return [::absent nil])
    (gen/fmap (fn [p] [(str p) p]) positive-price-gen)
    (gen/elements [[nil nil] ["0" 0] ["-3" -3] ["abc" nil] ["" nil] ["  " nil]])]))

(def ^:private mark-shown-gen
  (gen/one-of
   [(gen/return [::absent nil])
    (gen/fmap (fn [p] [p p]) positive-price-gen)
    (gen/elements [[nil nil] [0 0] [-3 -3]])]))

(def ^:private mark-entry-gen
  (gen/let [[raw raw-parsed] mark-raw-gen
            [shown shown-parsed] mark-shown-gen]
    {:entry (cond-> {}
              (not= ::absent raw) (assoc :markRaw raw)
              (not= ::absent shown) (assoc :mark shown))
     :expected (let [px (if (some? raw-parsed) raw-parsed shown-parsed)]
                 (when (and (number? px) (pos? px)) px))}))

(def ^:private optional-mark-entry-gen
  (gen/frequency [[1 (gen/return nil)] [5 mark-entry-gen]]))

(def ^:private dex-coin-pool
  ["xyz:SILVER" "xyz:BABA" "xyz:TSLA" "km:GOLD"])

(def ^:private plain-coin-pool
  ["BTC" "ETH" "SOL"])

(defn- strip-dex
  [coin]
  (last (str/split coin #":")))

(def ^:private perp-spec-gen
  (gen/let [coin (gen/elements (into plain-coin-pool dex-coin-pool))
            id-form (gen/elements [:canonical :dex-stripped :bare-coin])]
    (let [catalog-key (str "perp:" coin)
          instrument-id (case id-form
                          :canonical catalog-key
                          :dex-stripped (str "perp:" (strip-dex coin))
                          :bare-coin coin)]
      {:coin coin
       :catalog-key catalog-key
       :instrument {:instrument-id instrument-id :market-type :perp :coin coin}})))

(def ^:private native-mark-case-gen
  (gen/let [specs (gen/vector-distinct-by :coin perp-spec-gen {:min-elements 1 :max-elements 4})
            marks (gen/vector optional-mark-entry-gen (count specs))
            decoys (gen/vector (gen/one-of [(gen/return nil) positive-price-gen]) (count specs))
            explicit (gen/vector (gen/frequency [[3 (gen/return nil)] [1 positive-price-gen]])
                                 (count specs))]
    {:specs (mapv (fn [spec mark decoy price]
                    (assoc spec :mark mark :decoy decoy :explicit price))
                  specs marks decoys explicit)}))

(defn- native-mark-state
  [{:keys [specs]}]
  (readiness-state
   {:instruments (mapv :instrument specs)
    :history-coins (map :coin specs)
    :market-by-key (merge
                    (into {}
                          (keep (fn [{:keys [coin decoy]}]
                                  (when decoy
                                    [(str "spot:" coin) {:coin coin :markRaw (str decoy)}])))
                          specs)
                    (into {}
                          (keep (fn [{:keys [coin catalog-key mark]}]
                                  (when mark
                                    [catalog-key (assoc (:entry mark) :coin coin)])))
                          specs))
    :explicit-prices (into {}
                           (keep (fn [{:keys [instrument explicit]}]
                                   (when explicit [(:instrument-id instrument) explicit])))
                           specs)}))

(defn- universe-entry-for
  [universe {:keys [coin]}]
  (first (filter #(= coin (:coin %)) universe)))

(deftest native-mark-seeds-execution-price-from-own-catalog-entry-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [c native-mark-case-gen]
                  (let [request (:request (setup-readiness/build-readiness (native-mark-state c)))
                        prices (get-in request [:execution-assumptions :prices-by-id])
                        universe (:universe request)]
                    (and (= (count (:specs c)) (count universe))
                         (every?
                          (fn [{:keys [explicit mark] :as spec}]
                            (let [entry (universe-entry-for universe spec)]
                              (and (some? entry)
                                   (= (or explicit (:expected mark))
                                      (get prices (:instrument-id entry))))))
                          (:specs c))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private signature-request-gen
  (gen/hash-map :requested-universe (gen/return [{:instrument-id "perp:BTC"}])
                :universe (gen/return [{:instrument-id "perp:BTC"}])
                :objective (gen/return {:kind :minimum-variance})
                :execution-assumptions
                (gen/hash-map :fallback-slippage-bps (gen/choose 0 50)
                              :fee-mode (gen/elements [:taker :maker]))))

(def ^:private live-map-gen
  (gen/map (gen/elements ["perp:BTC" "perp:ETH" "spot:@1" "perp:xyz:SILVER"])
           positive-price-gen
           {:max-elements 4}))

(deftest input-signature-ignores-live-prices-and-book-contexts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [request signature-request-gen
                               prices-a live-map-gen
                               prices-b live-map-gen
                               books-a live-map-gen
                               books-b live-map-gen]
                  (let [with (fn [prices books]
                               (-> request
                                   (assoc-in [:execution-assumptions :prices-by-id] prices)
                                   (assoc-in [:execution-assumptions :cost-contexts-by-id] books)))
                        bare (contracts/optimizer-input-signature request)]
                    (and (= bare (contracts/optimizer-input-signature (with prices-a books-a)))
                         (= bare (contracts/optimizer-input-signature (with prices-b books-b)))
                         (= bare (contracts/optimizer-input-signature (with prices-a {})))
                         (= bare (contracts/optimizer-input-signature (with {} books-b)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private bps-gen
  (gen/fmap #(/ % 4) (gen/choose 0 400)))

(def ^:private cost-row-case-gen
  (gen/let [order-type (gen/elements [:market :limit :passive])
            via-override? gen/boolean
            side (gen/elements [:buy :sell])
            split? gen/boolean
            spread-bps bps-gen
            impact-bps bps-gen
            spread-usd bps-gen
            impact-usd bps-gen
            fee-bps bps-gen
            fee-usd bps-gen]
    {:model (if via-override?
              {:default-order-type :market :overrides {"row-1" order-type}}
              {:default-order-type order-type})
     :order-type order-type
     :row {:row-id "row-1"
           :side side
           :delta-notional-usd 5000
           :cost (cond-> {:slippage-bps (+ spread-bps impact-bps)
                          :estimated-slippage-usd (+ spread-usd impact-usd)
                          :fee-bps fee-bps
                          :estimated-fee-usd fee-usd
                          :maker-fee-bps fee-bps
                          :maker-fee-usd fee-usd}
                   split? (assoc :spread-bps spread-bps
                                 :spread-usd spread-usd
                                 :impact-bps impact-bps
                                 :impact-usd impact-usd))}}))

(def ^:private split-keys
  [:spread-bps :spread-usd :impact-bps :impact-usd])

(deftest cost-breakdown-reports-unknown-spread-instead-of-zero-when-unsplittable-property-test
  (let [cost-breakdown #'order-table/cost-breakdown
        cost-breakdown-strip #'order-table/cost-breakdown-strip
        result (tc/quick-check
                200
                (prop/for-all [{:keys [model row order-type]} cost-row-case-gen]
                  (let [breakdown (cost-breakdown model row)
                        strip (cost-breakdown-strip model row)
                        crossing? (= :market order-type)
                        splittable? (and crossing? (some? (get-in row [:cost :spread-usd])))
                        unsplit-note? (some? (hiccup/find-by-data-role
                                              strip
                                              "portfolio-optimizer-execution-cost-unsplit"))
                        strip-text (hiccup/node-text strip)]
                    (and (= crossing? (:crossing? breakdown))
                         (= splittable? (boolean (:splittable? breakdown)))
                         (if splittable?
                           (= (select-keys (:cost row) split-keys)
                              (select-keys breakdown split-keys))
                           (every? nil? (map breakdown split-keys)))
                         (= (and crossing? (not splittable?)) unsplit-note?)
                         (= splittable? (str/includes? strip-text "Spread crossing"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
