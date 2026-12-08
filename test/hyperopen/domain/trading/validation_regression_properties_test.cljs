(ns hyperopen.domain.trading.validation-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.validation :as validation]
            [hyperopen.state.trading :as trading]
            [hyperopen.views.account-info.tabs.twap :as twap-tab]
            [hyperopen.views.trade.order-form-vm :as vm]))

(def ^:private minutes-per-day 1440)

(def ^:private shortest-twap-runtime-minutes 5)

(def ^:private longest-twap-runtime-minutes (* 7 minutes-per-day))

(def ^:private runtime-invalid-message
  (validation/validation-error-message :twap/runtime-invalid))

(def ^:private twap-runtime-gen
  (gen/hash-map :days (gen/choose 0 8)
                :hours (gen/choose 0 30)
                :minutes (gen/choose 0 120)))

(defn- runtime-in-venue-range? [{:keys [days hours minutes]}]
  (<= shortest-twap-runtime-minutes
      (+ (* days minutes-per-day) (* hours 60) minutes)
      longest-twap-runtime-minutes))

(def ^:private twap-context
  {:active-asset "BTC"
   :market {:coin "BTC" :market-type :perp :szDecimals 4 :mark 100}
   :orderbook {:bids [{:px "99" :sz "5"}]
               :asks [{:px "101" :sz "5"}]}})

(defn- twap-form [runtime side]
  {:type :twap
   :side side
   :size "2"
   :twap (assoc runtime :randomize false)})

(deftest twap-runtime-error-names-no-required-field-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [runtime twap-runtime-gen
                               side (gen/elements [:buy :sell])]
                  (let [errors (validation/validate-order-form twap-context (twap-form runtime side))
                        codes (set (map :code errors))]
                    (if (runtime-in-venue-range? runtime)
                      (and (not (contains? codes :twap/runtime-invalid))
                           (empty? (validation/submit-required-fields errors)))
                      (and (contains? codes :twap/runtime-invalid)
                           (empty? (validation/submit-required-fields errors)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- twap-ticket-state [runtime side]
  {:active-asset "BTC"
   :active-market {:coin "BTC"
                   :quote "USDC"
                   :mark 100
                   :maxLeverage 40
                   :market-type :perp
                   :szDecimals 4}
   :orderbooks {"BTC" {:bids [{:px "99"}]
                       :asks [{:px "101"}]}}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                   :totalMarginUsed "250"}}}
   :order-form (merge (trading/default-order-form)
                      {:type :twap
                       :side side
                       :size "2"
                       :twap (merge (:twap (trading/default-order-form))
                                    runtime
                                    {:randomize false})})
   :order-form-ui (merge (trading/default-order-form-ui)
                         {:entry-mode :pro
                          :size-input-mode :base
                          :size-display "2"})})

(deftest twap-ticket-explains-out-of-range-runtime-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [runtime twap-runtime-gen
                               side (gen/elements [:buy :sell])]
                  (let [submit (:submit (vm/order-form-vm (twap-ticket-state runtime side)))]
                    (if (runtime-in-venue-range? runtime)
                      (not= runtime-invalid-message (:tooltip submit))
                      (and (true? (:disabled? submit))
                           (= :validation-errors (:reason submit))
                           (= runtime-invalid-message (:tooltip submit)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private optional-price-gen
  (gen/one-of [(gen/return nil)
               (gen/double* {:min 0.01 :max 100000 :NaN? false :infinite? false})]))

(def ^:private twap-row-common-gen
  (gen/hash-map :coin (gen/elements ["BTC" "ETH" "xyz:GOLD" "PURR/USDC"])
                :side (gen/elements ["B" "A" "S" nil])
                :size (gen/double* {:min 0 :max 1000 :NaN? false :infinite? false})
                :executed-size (gen/double* {:min 0 :max 1000 :NaN? false :infinite? false})
                :average-price optional-price-gen
                :trigger-px optional-price-gen
                :stop-price optional-price-gen
                :reduce-only? gen/boolean))

(def ^:private twap-active-row-gen
  (gen/fmap (fn [[row twap-id created]]
              (assoc row
                     :twap-id twap-id
                     :creation-time-ms created
                     :running-label "1h 2m / 4h"))
            (gen/tuple twap-row-common-gen gen/nat (gen/choose 1600000000000 1900000000000))))

(def ^:private twap-history-row-gen
  (gen/fmap (fn [[row time-ms status-key tooltip randomize?]]
              (assoc row
                     :time-ms time-ms
                     :status-key status-key
                     :status-label (name status-key)
                     :status-tooltip tooltip
                     :randomize? randomize?
                     :total-runtime-label "4h"))
            (gen/tuple twap-row-common-gen
                       (gen/choose 1600000000000 1900000000000)
                       (gen/elements [:activated :finished :terminated :error])
                       (gen/elements [nil "Insufficient margin"])
                       gen/boolean)))

(def ^:private twap-tab-case-gen
  (gen/one-of
   [(gen/hash-map :subtab (gen/elements [:active nil])
                  :rows (gen/vector twap-active-row-gen 1 6)
                  :read-only? gen/boolean)
    (gen/hash-map :subtab (gen/return :history)
                  :rows (gen/vector twap-history-row-gen 1 6)
                  :read-only? gen/boolean)]))

(defn- render-twap-tab [{:keys [subtab rows read-only?]}]
  (twap-tab/twap-tab-content
   (cond-> {:twap-state (cond-> {} subtab (assoc :selected-subtab subtab))
            :read-only? read-only?}
     (= :history subtab) (assoc :twap-history-rows rows)
     (not= :history subtab) (assoc :twap-active-rows rows))))

(defn- grid-node? [node]
  (and (vector? node)
       (map? (second node))
       (coll? (:class (second node)))
       (some #{"grid"} (:class (second node)))))

(defn- grid-track-count [node]
  (let [template (get-in (second node) [:style :grid-template-columns])]
    (if (string? template)
      (count (remove str/blank? (str/split template #"\s+")))
      0)))

(defn- grid-cell-count [node]
  (count (remove nil? (drop 2 node))))

(deftest twap-tab-grid-rows-declare-one-inline-track-per-cell-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [subtab rows read-only?] :as tab-case} twap-tab-case-gen]
                  (let [grids (filter grid-node? (tree-seq coll? seq (render-twap-tab tab-case)))
                        expected-cells (cond
                                         (= :history subtab) 10
                                         read-only? 8
                                         :else 9)]
                    (and (= (inc (count rows)) (count grids))
                         (every? #(= expected-cells (grid-cell-count %) (grid-track-count %)) grids)
                         (apply = (map #(get-in (second %) [:style :grid-template-columns]) grids))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
