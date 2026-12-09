(ns hyperopen.views.trading-chart.utils.chart-interop.visible-range-persistence-wiring-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.views.trading-chart.derived-cache :as derived-cache]
            [hyperopen.views.trading-chart.utils.chart-interop :as ci]
            [hyperopen.views.trading-chart.utils.chart-interop.visible-range-persistence :as persistence]
            [hyperopen.views.trading-chart.vm :as vm]))

(def ^:private hour-ms 3600000)
(def ^:private base-time-ms 1700000000000)

(defn- raw-candles
  [n]
  (vec (for [i (range n)]
         {:t (+ base-time-ms (* i hour-ms)) :o "100" :h "101" :l "99" :c "100" :v "10"})))

(defn- chart-state
  [asset raw]
  {:active-asset asset
   :active-market {:price-decimals 2}
   :asset-selector {:market-by-key {}}
   :candles {asset {:1h raw}}
   :chart-options {:selected-timeframe :1h
                   :selected-chart-type :candlestick
                   :active-indicators {}
                   :volume-visible? true}
   :orders {:open-orders [] :fills []}
   :trading-settings {:show-chart-trades? false}})

(defn- vm-persistence-deps
  [asset raw]
  (derived-cache/reset-derived-cache!)
  (get-in (vm/chart-view-model (chart-state asset raw) (fn [_ _] nil))
          [:chart-runtime-options :persistence-deps]))

(defn- recording-chart
  [calls*]
  (let [record (fn [kind] (fn [range] (swap! calls* conj [kind (js->clj range :keywordize-keys true)])))
        handler* (atom nil)
        time-scale #js {:setVisibleRange (record :time)
                        :setVisibleLogicalRange (record :logical)
                        :fitContent (fn [] (swap! calls* conj [:fit]))
                        :setRightOffset (fn [bars] (swap! calls* conj [:right-offset bars]))
                        :scrollToRealTime (fn [] (swap! calls* conj [:scroll-to-real-time]))
                        :subscribeVisibleLogicalRangeChange (fn [h] (reset! handler* h))
                        :unsubscribeVisibleLogicalRangeChange (fn [_] nil)}]
    {:chart #js {:timeScale (fn [] time-scale)}
     :handler* handler*}))

(defn- persist-through-facade!
  [store* deps {:keys [from to]}]
  (let [{:keys [chart handler*]} (recording-chart (atom []))
        cleanup (ci/subscribe-visible-range-persistence!
                 chart :1h
                 (assoc deps
                        :storage-set! (fn [key value] (swap! store* assoc key value))
                        :debounce-ms 0
                        :set-timeout-fn (fn [f _] (f) :timeout-id)
                        :clear-timeout-fn (fn [_] nil)))]
    (@handler* #js {:from from :to to})
    (cleanup)))

(defn- recent-default-calls
  [n]
  (cond
    (> n 120) [[:fit] [:logical {:from (- n 120) :to (+ n 7)}]]
    (= n 1) [[:fit] [:logical {:from -2 :to 2}]]
    :else [[:fit] [:right-offset 8] [:scroll-to-real-time]]))

(defn- recentered
  [n {:keys [from to]}]
  (let [last-index (dec n)
        to* (if (< to last-index) (+ last-index 8) to)]
    {:from (- to* (- to from)) :to to*}))

(def ^:private asset-gen
  (gen/elements ["BTC" "ETH" "HYPE" "@107" "xyz:GOLD" "km:BTC" "kPEPE"]))

(def ^:private wiring-gen
  (gen/bind (gen/tuple (gen/choose 1 200) asset-gen asset-gen gen/boolean)
            (fn [[n viewed other same-asset?]]
              (gen/fmap (fn [[a b]]
                          (let [[from to] (sort [a b])]
                            {:n n
                             :viewed viewed
                             :writer (if same-asset? viewed other)
                             :range {:from from :to (if (= from to) (inc to) to)}}))
                        (gen/tuple (gen/choose -20 (+ n 18))
                                   (gen/choose -20 (+ n 18)))))))

(defn- load-from-local-storage-only
  [asset timeframe opts]
  (persistence/load-persisted-visible-range!
   asset timeframe
   (assoc opts
          :load-indexed-db-fn (fn [_ _] (js/Promise.resolve nil))
          :persist-indexed-db-fn (fn [_ _ _] (js/Promise.resolve nil)))))

(defn- wiring-case-failure
  [{:keys [n viewed writer range] :as sample}]
  (let [raw (raw-candles n)
        writer-deps (vm-persistence-deps writer raw)
        viewed-deps (vm-persistence-deps viewed raw)
        store* (atom {})
        calls* (atom [])
        _ (persist-through-facade! store* writer-deps range)]
    (-> (ci/apply-persisted-visible-range!
         (:chart (recording-chart calls*))
         :1h
         (assoc viewed-deps
                :storage-get (fn [key] (get @store* key))
                :load-persisted-visible-range-fn load-from-local-storage-only))
        (.then (fn [applied?]
                 (let [same? (= viewed writer)
                       ok? (and (= viewed (:asset viewed-deps))
                                (= n (count (:candles viewed-deps)))
                                (= 1 (count @store*))
                                (if same?
                                  (and (true? applied?)
                                       (= [[:logical (recentered n range)]] @calls*))
                                  (and (false? applied?)
                                       (= (recent-default-calls n) @calls*))))]
                   (when-not ok?
                     {:sample sample :applied? applied? :calls @calls* :keys (keys @store*)})))))))

(deftest vm-persistence-deps-restore-only-the-viewed-assets-range-through-the-facade-property-test
  (async done
    (-> (js/Promise.all (clj->js (mapv wiring-case-failure (gen/sample wiring-gen 120))))
        (.then (fn [results]
                 (let [failures (remove nil? (array-seq results))]
                   (is (empty? failures) (pr-str (first failures))))
                 (done)))
        (.catch (async-support/unexpected-error done)))))
