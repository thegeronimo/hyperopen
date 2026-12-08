(ns hyperopen.portfolio.optimizer.application.setup-readiness-history-load-async-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.random :as random]
            [clojure.test.check.rose-tree :as rose]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.infrastructure.history-api-v2-client :as api-client]
            [hyperopen.portfolio.optimizer.infrastructure.history-client :as history-client]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as optimizer-effects]))

(defn- shrink-async-failure!
  [check! tree budget]
  (let [children (vec (take 40 (rose/children tree)))]
    (letfn [(try-child [i]
              (if (or (>= i (count children)) (neg? budget))
                (js/Promise.resolve (rose/root tree))
                (let [child (nth children i)]
                  (-> (check! (rose/root child))
                      (.then (fn [ok?]
                               (if ok?
                                 (try-child (inc i))
                                 (shrink-async-failure! check! child (dec budget)))))))))]
      (try-child 0))))

(defn- async-quick-check!
  [num-tests generator check!]
  (let [seed (.now js/Date)
        rngs (vec (random/split-n (random/make-random seed) num-tests))
        check* (fn [value]
                 (-> (js/Promise.resolve nil)
                     (.then (fn [_] (check! value)))
                     (.then boolean)
                     (.catch (constantly false))))]
    (letfn [(trial [i]
              (if (>= i num-tests)
                (js/Promise.resolve {:pass? true :num-tests num-tests :seed seed})
                (let [tree (gen/call-gen generator (nth rngs i) (mod i 200))]
                  (-> (check* (rose/root tree))
                      (.then (fn [ok?]
                               (if ok?
                                 (trial (inc i))
                                 (-> (shrink-async-failure! check* tree 30)
                                     (.then (fn [smallest]
                                              {:pass? false
                                               :seed seed
                                               :fail [(rose/root tree)]
                                               :shrunk {:smallest [smallest]}}))))))))))]
      (trial 0))))

(def ^:private still-pending ::still-pending)

(defn- settle-within
  [promise ms]
  (js/Promise.race
   #js [(-> promise
            (.then (fn [value] {:resolved value})
                   (fn [err] {:rejected err})))
        (js/Promise. (fn [resolve _]
                       (js/setTimeout #(resolve still-pending) ms)))]))

(defn- json-response
  [payload]
  #js {:ok true
       :status 200
       :json (fn [] (js/Promise.resolve (clj->js payload)))})

(defn- api-series
  [{:keys [lineage points? gap?]}]
  {:instrument_id "ignored"
   :lineage_kind lineage
   :series_kind "market_price"
   :points (if points?
             [{:time_ms 1000 :close 100 :return nil}
              {:time_ms 2000 :close 110 :return 0.1}]
             [])
   :funding (if gap? {:status "missing"} {:status "available" :annualized_carry 0.01})
   :warnings (if gap? [{:code "missing-candle-history"}] [])})

(defn- api-body
  [series-by-coin]
  {:contract_version "optimizer-history-api-v2"
   :request_id "rid-property"
   :status "partial"
   :series_by_instrument (into {}
                               (map (fn [[coin series]]
                                      [(str "hl:perp:" coin)
                                       (assoc (api-series series) :instrument_id (str "hl:perp:" coin))]))
                               series-by-coin)
   :warnings []})

(defn- universe-instrument
  [coin]
  {:instrument-id (str "perp:" coin)
   :market-type :perp
   :coin coin
   :optimizer-history/instrument-id (str "hl:perp:" coin)})

(def ^:private coin-pool
  ["BTC" "ETH" "SOL" "DOGE" "AVAX"])

(defn- fetch-stub
  [behaviour body calls]
  (fn [_url init]
    (swap! calls conj init)
    (case behaviour
      :hang (js/Promise. (fn [_ _]))
      :immediate (js/Promise.resolve (json-response body))
      :delayed (js/Promise. (fn [resolve _]
                              (js/setTimeout #(resolve (json-response body)) 5))))))

(defn- legacy-stubs
  [legacy-calls fail-first-candle-for]
  {:request-candle-snapshot!
   (fn [coin _opts]
     (swap! legacy-calls conj [:candle coin])
     (if (and (= coin fail-first-candle-for)
              (= 1 (count (filter #(= [:candle coin] %) @legacy-calls))))
       (js/Promise.reject (js/Error. "info endpoint blew up"))
       (js/Promise.resolve [{:time 1000 :close "100"} {:time 2000 :close "110"}])))
   :request-market-funding-history!
   (fn [coin _opts]
     (swap! legacy-calls conj [:funding coin])
     (js/Promise.resolve [{:time-ms 1000 :funding-rate-raw "0.001"}]))})

(def ^:private deadline-case-gen
  (gen/let [entry (gen/elements [:instruments :bundle :history-client :discovery-effect])
            coins (gen/vector-distinct (gen/elements coin-pool) {:min-elements 1 :max-elements 3})
            mode (gen/elements [:hang :immediate :disabled])
            positive-ms (gen/choose 1 6)
            disabled-ms (gen/elements [0 -1 -50])]
    (let [mode* (if (and (= mode :disabled) (contains? #{:history-client :discovery-effect} entry))
                  :hang
                  mode)]
      {:entry entry
       :coins coins
       :fetch (case mode* :hang :hang :immediate :immediate :disabled :delayed)
       :timeout-ms (if (= mode* :disabled) disabled-ms positive-ms)})))

(defn- run-entry!
  [{:keys [entry coins fetch timeout-ms]} fetch-calls legacy-calls store]
  (let [body (api-body (into {} (map (fn [coin] [coin {:lineage "native" :points? true}])) coins))
        fetch-fn (fetch-stub fetch body fetch-calls)
        request {:universe (mapv universe-instrument coins) :bars 30 :interval :1d :now-ms 2000}]
    (case entry
      :instruments
      (api-client/request-instruments! {:fetch-fn fetch-fn
                                        :base-url "https://history.test"
                                        :request-timeout-ms timeout-ms})
      :bundle
      (api-client/request-history-bundle! {:fetch-fn fetch-fn
                                           :base-url "https://history.test"
                                           :request-timeout-ms timeout-ms}
                                          request)
      :history-client
      (history-client/request-history-bundle!
       (merge {:optimizer-history-api {:enabled? true
                                       :base-url "https://history.test"
                                       :fallback-to-legacy? true
                                       :legacy-fallback-request-spacing-ms 0
                                       :request-timeout-ms timeout-ms}
               :fetch-fn fetch-fn}
              (legacy-stubs legacy-calls nil))
       request)
      :discovery-effect
      (binding [optimizer-effects/*optimizer-history-api-config* {:enabled? true
                                                                  :base-url "https://history.test"
                                                                  :request-timeout-ms timeout-ms}
                optimizer-effects/*optimizer-history-api-fetch* fetch-fn
                optimizer-effects/*optimizer-history-api-request-id* (constantly "rid-property")
                optimizer-effects/*now-ms* (constantly 5000)]
        (optimizer-effects/load-portfolio-optimizer-history-discovery-effect nil store)))))

(defn- timed-out?
  [err]
  (and (api-client/timeout-error? err)
       (= :timeout (aget err "status"))))

(defn- deadline-bounds-every-history-request!
  [{:keys [entry fetch] :as c}]
  (let [fetch-calls (atom [])
        legacy-calls (atom [])
        store (atom {})]
    (-> (settle-within (run-entry! c fetch-calls legacy-calls store) 250)
        (.then
         (fn [outcome]
           (let [signal (some-> (first @fetch-calls) (aget "signal"))]
             (and (seq @fetch-calls)
                  (empty? @legacy-calls)
                  (if (= :hang fetch)
                    (if (= :discovery-effect entry)
                      (let [discovery (get-in @store contracts/history-discovery-path)]
                        (and (contains? outcome :resolved)
                             (= :failed (:status discovery))
                             (str/includes? (str (get-in discovery [:error :message])) "timed out")))
                      (and (contains? outcome :rejected)
                           (timed-out? (:rejected outcome))
                           (true? (some-> signal .-aborted))))
                    (contains? outcome :resolved)))))))))

(deftest history-requests-time-out-instead-of-hanging-and-never-escalate-property-test
  (async done
    (-> (async-quick-check! 100 deadline-case-gen deadline-bounds-every-history-request!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(def ^:private gap-fill-case-gen
  (gen/let [coins (gen/vector-distinct (gen/elements coin-pool) {:min-elements 2 :max-elements 5})
            gap-count (gen/choose 1 4)
            lossless (gen/vector gen/boolean 4)]
    (let [gap-count* (min gap-count (dec (count coins)))
          gaps (subvec coins 0 gap-count*)]
      {:coins coins
       :gaps gaps
       :lossless-by-gap (zipmap gaps lossless)})))

(defn- gap-fill-degrades-only-the-gap!
  [{:keys [coins gaps lossless-by-gap]}]
  (let [legacy-calls (atom [])
        gap-set (set gaps)
        series (into {}
                     (map (fn [coin]
                            [coin (cond
                                    (not (contains? gap-set coin)) {:lineage "native" :points? true}
                                    (get lossless-by-gap coin) {:lineage "native" :points? true :gap? true}
                                    :else {:lineage "missing" :points? false :gap? true})]))
                     coins)
        lossless? (every? lossless-by-gap gaps)]
    (-> (settle-within
         (history-client/request-history-bundle!
          (merge {:optimizer-history-api {:enabled? true
                                          :base-url "https://history.test"
                                          :fallback-to-legacy? true
                                          :legacy-fallback-request-spacing-ms 0}
                  :fetch-fn (fetch-stub :immediate (api-body series) (atom []))
                  :request-id (fn [] "rid-property")}
                 (legacy-stubs legacy-calls (first gaps)))
          {:universe (mapv universe-instrument coins) :bars 30 :interval :1d :now-ms 2000})
         250)
        (.then
         (fn [outcome]
           (and (seq @legacy-calls)
                (every? (fn [[_ coin]] (contains? gap-set coin)) @legacy-calls)
                (if lossless?
                  (let [bundle (:resolved outcome)]
                    (and (some? bundle)
                         (contains? (set (map :code (:warnings bundle)))
                                    :optimizer-history-targeted-fallback-failed)
                         (every? #(contains? (get-in bundle [:api-v2-history :series-by-instrument])
                                             (str "perp:" %))
                                 coins)))
                  (and (contains? outcome :rejected)
                       (= "info endpoint blew up" (.-message (:rejected outcome)))))))))))

(deftest failed-gap-fill-degrades-only-gap-instruments-and-never-refetches-the-universe-property-test
  (async done
    (-> (async-quick-check! 100 gap-fill-case-gen gap-fill-degrades-only-the-gap!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(def ^:private spacing-ms 7)

(defn- legacy-loader-spaces-between-requests-only!
  [{:keys [coins]}]
  (let [entries (atom [])
        sleeps (atom 0)
        real-set-timeout js/setTimeout]
    (set! js/setTimeout (fn [f ms]
                          (if (= spacing-ms ms)
                            (do (swap! sleeps inc)
                                (.then (js/Promise.resolve nil) (fn [_] (f))))
                            (real-set-timeout f ms))))
    (-> (history-client/request-history-bundle!
         {:optimizer-history-api {:enabled? false
                                  :legacy-fallback-request-spacing-ms spacing-ms}
          :request-candle-snapshot! (fn [coin _]
                                      (swap! entries conj [:candle coin])
                                      (js/Promise.resolve [{:time 1000 :close "100"}
                                                           {:time 2000 :close "110"}]))
          :request-market-funding-history! (fn [coin _]
                                             (swap! entries conj [:funding coin])
                                             (js/Promise.resolve [{:time-ms 1000 :funding-rate-raw "0.001"}]))}
         {:universe (mapv (fn [coin] {:instrument-id (str "perp:" coin) :market-type :perp :coin coin})
                          coins)
          :now-ms 2000})
        (.then (fn [_]
                 (set! js/setTimeout real-set-timeout)
                 (and (= (* 2 (count coins)) (count @entries))
                      (= (dec (count @entries)) @sleeps))))
        (.catch (fn [err]
                  (set! js/setTimeout real-set-timeout)
                  (throw err))))))

(deftest legacy-loader-sleeps-between-requests-but-not-after-the-last-property-test
  (async done
    (-> (async-quick-check! 100
                            (gen/hash-map :coins (gen/vector-distinct (gen/elements coin-pool)
                                                                      {:min-elements 1 :max-elements 5}))
                            legacy-loader-spaces-between-requests-only!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))
