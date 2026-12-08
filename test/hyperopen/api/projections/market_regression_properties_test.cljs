(ns hyperopen.api.projections.market-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.errors :as api-errors]
            [hyperopen.api.projections.market :as market]))

(def ^:private coin-gen
  (gen/elements ["BTC" "ETH" "xyz:NVDA" "@107"]))

(def ^:private interval-gen
  (gen/elements [:1m :1h :4h :1d]))

(def ^:private candle-row-gen
  (gen/let [t (gen/choose 1 50)
            close (gen/choose 1 1000)]
    {:t t :c (str close)}))

(def ^:private candle-rows-gen
  (gen/vector candle-row-gen 0 6))

(def ^:private slot-gen
  (gen/one-of [(gen/return nil)
               candle-rows-gen
               (gen/fmap seq candle-rows-gen)
               (gen/let [rows candle-rows-gen
                         error (gen/elements [nil "older failure"])]
                 {:rows rows :error error :error-category (when error :network)})
               (gen/fmap (fn [rows] {:data rows}) candle-rows-gen)]))

(def ^:private error-gen
  (gen/one-of [(gen/fmap #(js/Error. %) gen/string-alphanumeric)
               gen/string-alphanumeric
               (gen/fmap (fn [message] {:message message}) gen/string-alphanumeric)]))

(defn- stored-rows
  [slot]
  (cond
    (sequential? slot) (vec slot)
    (map? slot) (vec (or (some #(when (sequential? %) %)
                               [(:data slot) (:rows slot) (:candles slot)])
                         []))
    :else []))

(defn- state-with-slot
  [coin interval slot]
  (cond-> {:candles {"OTHER" {:1h [{:t 1 :c "9"}]}}
           :unrelated {:kept true}}
    (some? slot) (assoc-in [:candles coin interval] slot)))

(defn- without-slot
  [candles coin interval]
  (let [remaining (dissoc (get candles coin) interval)]
    (if (empty? remaining)
      (dissoc candles coin)
      (assoc candles coin remaining))))

(defn- apply-error-safely
  [state coin interval err]
  (try
    {:state (market/apply-candle-snapshot-error state coin interval err)}
    (catch :default thrown
      {:thrown thrown})))

(deftest candle-error-never-throws-and-keeps-stored-rows-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [coin coin-gen
                        interval interval-gen
                        slot slot-gen
                        err error-gen]
           (let [state (state-with-slot coin interval slot)
                 {next-state :state thrown :thrown} (apply-error-safely state coin interval err)
                 entry (get-in next-state [:candles coin interval])]
             (and (nil? thrown)
                  (map? entry)
                  (= (stored-rows slot) (stored-rows entry))
                  (= (select-keys (api-errors/normalize-error err) [:message :category])
                     {:message (:error entry) :category (:error-category entry)})
                  (= (dissoc state :candles) (dissoc next-state :candles))
                  (= (without-slot (:candles state) coin interval)
                     (without-slot (:candles next-state) coin interval))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rows-by-time
  [rows]
  (reduce (fn [acc row] (assoc acc (:t row) row)) {} rows))

(deftest candle-success-after-error-merges-preserved-rows-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [coin coin-gen
                        interval interval-gen
                        warm-rows candle-rows-gen
                        incoming-rows candle-rows-gen
                        err error-gen]
           (let [warm (market/apply-candle-snapshot-success {} coin interval warm-rows 0)
                 {failed :state thrown :thrown} (apply-error-safely warm coin interval err)
                 recovered (when failed
                             (market/apply-candle-snapshot-success failed coin interval incoming-rows 0))
                 recovered-rows (get-in recovered [:candles coin interval])]
             (and (nil? thrown)
                  (vector? recovered-rows)
                  (= (rows-by-time (concat warm-rows incoming-rows))
                     (rows-by-time recovered-rows))
                  (apply < 0 (map :t recovered-rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
