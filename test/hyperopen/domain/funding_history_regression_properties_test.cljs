(ns hyperopen.domain.funding-history-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.funding-actions :as funding-actions]
            [hyperopen.api.endpoints.account.funding-history :as funding-history-endpoint]
            [hyperopen.domain.funding-history :as funding-history]
            [hyperopen.platform :as platform]))

(def ^:private coin-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 1 6)))

(def ^:private decimal-gen
  (gen/fmap (fn [n] (str (/ n 1000)))
            (gen/choose -9000000 9000000)))

(def ^:private record-gen
  (gen/let [time (gen/choose 1 2000000000000)
            coin coin-gen
            szi decimal-gen
            usdc decimal-gen
            rate decimal-gen]
    {:time time :coin coin :szi szi :usdc usdc :fundingRate rate}))

(defn- nested-row
  [{:keys [time] :as record}]
  {:time time :delta (assoc (dissoc record :time) :type "funding")})

(defn- typeless-delta-row
  [{:keys [time] :as record}]
  {:time time :delta (dissoc record :time)})

(defn- flat-row
  [record]
  record)

(def ^:private shape-fns
  [nested-row typeless-delta-row flat-row])

(def ^:private junk-row-gen
  (gen/elements [nil 42 "row" [] {:delta {:type "deposit" :usdc "5"}} {:time 1} {}]))

(defn- expected-fields
  [{:keys [time coin szi usdc fundingRate]}]
  {:time-ms time
   :coin coin
   :position-size-raw (js/parseFloat szi)
   :payment-usdc-raw (js/parseFloat usdc)
   :funding-rate-raw (js/parseFloat fundingRate)
   :source :info})

(defn- row-fields
  [row]
  (select-keys row [:time-ms :coin :position-size-raw :payment-usdc-raw :funding-rate-raw :source]))

(deftest every-wire-shape-of-a-funding-record-normalizes-to-the-same-row-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [record record-gen]
                  (let [rows (map #(funding-history/normalize-info-funding-row (% record)) shape-fns)]
                    (and (every? some? rows)
                         (apply = rows)
                         (= (expected-fields record) (row-fields (first rows)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalizing-rows-keeps-every-valid-row-in-order-and-drops-junk-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [entries (gen/vector (gen/tuple record-gen
                                                              (gen/choose 0 2)
                                                              junk-row-gen)
                                                   0 12)]
                  (let [raw (vec (mapcat (fn [[record shape junk]]
                                           [junk ((nth shape-fns shape) record)])
                                         entries))
                        normalized (funding-history/normalize-info-funding-rows raw)]
                    (= (map (comp expected-fields first) entries)
                       (map row-fields normalized)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest non-funding-delta-types-are-dropped-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [record record-gen
                               delta-type (gen/elements ["deposit" "withdraw" "liquidation" "vaultCreate"])]
                  (nil? (funding-history/normalize-info-funding-row
                         {:time (:time record)
                          :delta (assoc (dissoc record :time) :type delta-type)}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private wrapper-fns
  [identity
   (fn [rows] (list* rows))
   (fn [rows] {:data rows})
   (fn [rows] {:fundings rows})
   (fn [rows] {:userFunding rows})
   (fn [rows] {:userFundings rows})
   (fn [rows] {:data {:fundings rows}})
   (fn [rows] {:data {:userFunding rows}})
   (fn [rows] {:data {:userFundings rows}})])

(deftest every-payload-wrapper-unwraps-to-the-same-row-seq-property-test
  (let [funding-history-seq @#'funding-history-endpoint/funding-history-seq
        result (tc/quick-check
                150
                (prop/for-all [records (gen/vector record-gen 1 8)
                               wrapper-idx (gen/choose 0 (dec (count wrapper-fns)))]
                  (let [rows (mapv flat-row records)
                        payload ((nth wrapper-fns wrapper-idx) rows)
                        unwrapped (funding-history-seq payload)]
                    (and (= rows (vec unwrapped))
                         (= (count records)
                            (count (funding-history/normalize-info-funding-rows unwrapped)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled-thenable
  [value]
  #js {:then (fn [on-fulfilled] (on-fulfilled value))})

(defn- paged-post-info
  [records shape-idx wrap]
  (fn [body _opts]
    (let [start (or (get body "startTime") 0)]
      (settled-thenable
       (wrap (mapv (nth shape-fns shape-idx)
                   (filter #(>= (:time %) start) records)))))))

(deftest requesting-funding-history-ingests-every-wrapped-payload-row-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [records (gen/vector record-gen 1 8)
                               shape-idx (gen/choose 0 (dec (count shape-fns)))
                               wrapper-idx (gen/choose 0 (dec (count wrapper-fns)))]
                  (let [rows (funding-history-endpoint/request-user-funding-history!
                              (paged-post-info records shape-idx (nth wrapper-fns wrapper-idx))
                              funding-history/normalize-info-funding-rows
                              funding-history/sort-funding-history-rows
                              "0xabc"
                              0
                              nil
                              {:wait-ms-fn (fn [_] (settled-thenable nil))})]
                    (and (sequential? rows)
                         (= (frequencies (map expected-fields records))
                            (frequencies (map row-fields rows)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest default-funding-history-window-starts-at-zero-and-ends-now-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [now (gen/choose 1 4000000000000)]
                  (with-redefs [platform/now-ms (fn [] now)]
                    (let [state (funding-actions/default-funding-history-state)
                          filters (:filters state)]
                      (and (= 0 (:start-time-ms filters))
                           (= now (:end-time-ms filters))
                           (= filters (:draft-filters state)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private recognised-wrapper-keys
  #{:data :fundings :userFunding :userFundings})

(def ^:private non-sequential-value-gen
  (gen/one-of [(gen/return nil)
               gen/small-integer
               gen/boolean
               gen/string-alphanumeric
               gen/keyword
               (gen/set gen/small-integer {:max-elements 3})]))

(def ^:private unrecognised-key-gen
  (gen/such-that #(not (contains? recognised-wrapper-keys %)) gen/keyword))

(def ^:private unrecognised-map-gen
  (gen/map unrecognised-key-gen
           (gen/one-of [non-sequential-value-gen
                        (gen/vector record-gen 0 3)])
           {:max-elements 4}))

(def ^:private recognised-keys-holding-non-sequential-values-gen
  (gen/map (gen/elements [:fundings :userFunding :userFundings])
           non-sequential-value-gen
           {:max-elements 3}))

(def ^:private unrecognised-payload-gen
  (gen/one-of
   [non-sequential-value-gen
    unrecognised-map-gen
    (gen/let [base unrecognised-map-gen
              shadowed recognised-keys-holding-non-sequential-values-gen
              data (gen/one-of [non-sequential-value-gen
                                unrecognised-map-gen
                                recognised-keys-holding-non-sequential-values-gen])
              with-data? gen/boolean]
      (cond-> (merge base shadowed)
        with-data? (assoc :data data)))]))

(deftest unrecognised-payloads-unwrap-to-no-rows-property-test
  (let [funding-history-seq @#'funding-history-endpoint/funding-history-seq
        result (tc/quick-check
                200
                (prop/for-all [payload unrecognised-payload-gen]
                  (let [unwrapped (funding-history-seq payload)]
                    (and (sequential? unwrapped)
                         (empty? unwrapped)
                         (= [] (funding-history/normalize-info-funding-rows unwrapped))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
