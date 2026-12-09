(ns hyperopen.funding.history-cache-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.history-cache :as funding-cache]))

(def ^:private hour-ms
  (* 60 60 1000))

(def ^:private letters-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ")) 1 6)))

(defn- case-variants-gen
  [text]
  (gen/elements [text (str/upper-case text) (str/lower-case text) (str/capitalize text)]))

(def ^:private padding-gen
  (gen/elements ["" " " "  " "\t"]))

(def ^:private plain-coin-case-gen
  (gen/let [base letters-gen
            spelled (case-variants-gen base)
            left padding-gen
            right padding-gen]
    {:base base :raw (str left spelled right)}))

(def ^:private dex-coin-case-gen
  (gen/let [dex letters-gen
            base (gen/fmap #(apply str %)
                           (gen/vector (gen/elements (seq "abcdefghijkABCDEFGHIJK0123")) 1 6))
            spelled-dex (case-variants-gen dex)
            left padding-gen
            right padding-gen]
    {:dex dex :base base :raw (str left spelled-dex ":" base right)}))

(deftest normalize-coin-upper-cases-plain-coins-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [base raw]} plain-coin-case-gen]
                  (= (str/upper-case base) (funding-cache/normalize-coin raw))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-coin-lower-cases-only-the-dex-prefix-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [dex base raw]} dex-coin-case-gen]
                  (= (str (str/lower-case dex) ":" base)
                     (funding-cache/normalize-coin raw))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest normalize-coin-is-idempotent-and-cache-key-ignores-prefix-case-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [dex base raw]} dex-coin-case-gen
                               {plain-raw :raw plain-base :base} plain-coin-case-gen]
                  (let [canonical (str (str/lower-case dex) ":" base)
                        normalized (funding-cache/normalize-coin raw)
                        plain-normalized (funding-cache/normalize-coin plain-raw)]
                    (and (= normalized (funding-cache/normalize-coin normalized))
                         (= plain-normalized (funding-cache/normalize-coin plain-normalized))
                         (= (funding-cache/cache-key canonical) (funding-cache/cache-key raw))
                         (= (funding-cache/cache-key plain-base) (funding-cache/cache-key plain-raw))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sync-clock-gen
  (gen/let [now-ms (gen/choose 1700000000000 1800000000000)
            min-refresh-interval-ms (gen/choose 1000 (* 6 hour-ms))
            since-last-sync-ms (gen/choose 0 999)]
    {:now-ms now-ms
     :min-refresh-interval-ms min-refresh-interval-ms
     :last-sync-ms (- now-ms since-last-sync-ms)}))

(defn- history-less-cache-gen
  [{:keys [now-ms last-sync-ms]}]
  (gen/elements [nil
                 {}
                 {:rows [] :last-sync-ms last-sync-ms}
                 {:rows [] :last-row-time-ms nil :last-sync-ms last-sync-ms}
                 {:rows [{:time "not-a-time" :fundingRate "0.0001"}
                         {:time (- now-ms hour-ms) :fundingRate "garbage"}]
                  :last-sync-ms last-sync-ms}
                 {:rows [{:coin "BTC" :time (- now-ms (* 45 24 hour-ms)) :fundingRate "0.0001"}]
                  :last-sync-ms last-sync-ms}]))

(def ^:private empty-cache-case-gen
  (gen/let [clock sync-clock-gen
            cached (history-less-cache-gen clock)
            coin (gen/elements ["BTC" "eth" "xyz:GOLD"])]
    (assoc clock :cached cached :coin coin)))

(def ^:private warm-cache-case-gen
  (gen/let [clock sync-clock-gen
            row-ages-hours (gen/vector (gen/choose 1 (* 29 24)) 1 6)
            coin (gen/elements ["BTC" "eth" "xyz:GOLD"])]
    (assoc clock
           :coin coin
           :cached {:rows (mapv (fn [age]
                                  {:coin coin
                                   :time (- (:now-ms clock) (* age hour-ms))
                                   :fundingRate "0.0001"})
                                row-ages-hours)
                    :last-sync-ms (:last-sync-ms clock)})))

(defn- run-sync!
  [{:keys [now-ms min-refresh-interval-ms cached coin]}]
  (let [requests (atom [])]
    (-> (funding-cache/sync-market-funding-history-cache!
         coin
         {:now-ms-fn (fn [] now-ms)
          :load-cache-fn (fn [_coin _opts] cached)
          :persist-cache-fn (fn [_coin _snapshot] true)
          :request-market-funding-history! (fn [_coin opts]
                                             (swap! requests conj opts)
                                             (js/Promise.resolve []))
          :min-refresh-interval-ms min-refresh-interval-ms})
        (.then (fn [result]
                 {:result (select-keys result [:source :reason :fetched-count])
                  :requests @requests})))))

(defn- check-sampled!
  [done cases run! failure]
  (-> (js/Promise.all (into-array (map (fn [case*]
                                         (.then (run! case*)
                                                (fn [outcome]
                                                  (failure case* outcome))))
                                       cases)))
      (.then (fn [outcomes]
               (let [failures (remove nil? (array-seq outcomes))]
                 (is (empty? failures) (pr-str (first failures))))
               (done)))
      (.catch (fn [err]
                (is false (str "Unexpected funding cache error: " err))
                (done)))))

(deftest sync-without-cached-history-always-fetches-property-test
  (async done
    (check-sampled! done
                    (gen/sample empty-cache-case-gen 150)
                    run-sync!
                    (fn [case* {:keys [result requests]}]
                      (when-not (and (= :network (:source result))
                                     (not= :recent-sync (:reason result))
                                     (= 1 (count requests)))
                        {:case case* :result result :requests requests})))))

(deftest sync-with-recent-cached-history-skips-the-network-property-test
  (async done
    (check-sampled! done
                    (gen/sample warm-cache-case-gen 150)
                    run-sync!
                    (fn [case* {:keys [result requests]}]
                      (when-not (and (= :cache (:source result))
                                     (= :recent-sync (:reason result))
                                     (empty? requests))
                        {:case case* :result result :requests requests})))))

(defn- run-cold-load!
  [{:keys [coin now-ms]}]
  (funding-cache/load-market-funding-history-cache
   coin
   {:local-storage-get-fn (fn [_key] nil)
    :load-indexed-db-fn (fn [_coin _now-ms _retention-window-ms] nil)
    :persist-indexed-db-fn (fn [_coin _record] true)
    :now-ms-fn (fn [] now-ms)}))

(deftest cold-loaded-cache-carries-no-sync-checkpoint-property-test
  (async done
    (check-sampled! done
                    (gen/sample (gen/let [now-ms (gen/choose 1 1800000000000)
                                          coin (gen/elements ["BTC" " eth " "xyz:GOLD" "XYZ:gold"])]
                                  {:now-ms now-ms :coin coin})
                                150)
                    run-cold-load!
                    (fn [case* snapshot]
                      (when-not (and (= [] (:rows snapshot))
                                     (nil? (:last-row-time-ms snapshot))
                                     (= 0 (:last-sync-ms snapshot)))
                        {:case case* :snapshot snapshot})))))
