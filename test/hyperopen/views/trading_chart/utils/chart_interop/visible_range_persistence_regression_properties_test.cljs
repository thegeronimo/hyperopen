(ns hyperopen.views.trading-chart.utils.chart-interop.visible-range-persistence-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.views.trading-chart.runtime]
            [hyperopen.views.trading-chart.utils.chart-interop.visible-range-persistence :as persistence]))

(def ^:private overhang 24)
(def ^:private right-offset 8)
(def ^:private base-time-sec 1700000000)

(defn- recenter
  [range candles]
  (#'persistence/recenter-persisted-range-on-live-edge range candles))

(defn- candles-at
  [n interval-sec ms?]
  (vec (for [i (range n)]
         (let [sec (+ base-time-sec (* i interval-sec))]
           {:time (if ms? (* 1000 sec) sec)
            :open 1 :high 2 :low 0 :close 1 :volume 1}))))

(def ^:private interval-gen
  (gen/elements [60 300 3600 86400]))

(def ^:private logical-recenter-gen
  (gen/bind (gen/choose 1 500)
            (fn [n]
              (gen/fmap (fn [[a b]]
                          (let [[from to] (sort [a b])]
                            {:n n :from from :to to}))
                        (gen/tuple (gen/choose -50 (+ n 50))
                                   (gen/choose -50 (+ n 50)))))))

(def ^:private time-recenter-gen
  (gen/bind (gen/tuple (gen/choose 1 500) interval-gen gen/boolean)
            (fn [[n interval ms?]]
              (gen/fmap (fn [[a b]]
                          (let [[from to] (sort [a b])]
                            {:n n :interval interval :ms? ms? :from from :to to}))
                        (gen/tuple (gen/choose -50 (+ n 50))
                                   (gen/choose -50 (+ n 50)))))))

(deftest logical-recenter-preserves-width-and-shows-newest-bar-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [n from to]} logical-recenter-gen]
                  (let [candles (candles-at n 60 false)
                        last-index (dec n)
                        out (recenter {:kind :logical :from from :to to} candles)]
                    (and (= (- to from) (- (:to out) (:from out)))
                         (>= (:to out) (min to last-index))
                         (if (< to last-index)
                           (= (+ last-index right-offset) (:to out))
                           (= {:kind :logical :from from :to to} out))
                         (>= (:to out) last-index)
                         (= out (recenter out candles))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest time-recenter-preserves-width-and-shows-newest-bar-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [n interval ms? from to]} time-recenter-gen]
                  (let [step (if (= 1 n) 1 interval)
                        candles (candles-at n interval ms?)
                        last-time (+ base-time-sec (* (dec n) interval))
                        at (fn [idx] (+ base-time-sec (* idx step)))
                        range {:kind :time :from (at from) :to (at to)}
                        out (recenter range candles)]
                    (and (= (- (:to range) (:from range)) (- (:to out) (:from out)))
                         (if (< (:to range) last-time)
                           (= (+ last-time (* step right-offset)) (:to out))
                           (= range out))
                         (>= (:to out) last-time)
                         (= out (recenter out candles))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- fake-chart
  [calls*]
  (let [record (fn [kind] (fn [range] (swap! calls* conj [kind (js->clj range :keywordize-keys true)])))
        time-scale #js {:setVisibleRange (record :time)
                        :setVisibleLogicalRange (record :logical)
                        :fitContent (fn [] (swap! calls* conj [:fit]))
                        :setRightOffset (fn [bars] (swap! calls* conj [:right-offset bars]))
                        :scrollToRealTime (fn [] (swap! calls* conj [:scroll-to-real-time]))}]
    #js {:timeScale (fn [] time-scale)}))

(defn- recent-default-calls
  [n]
  (cond
    (> n 120) [[:fit] [:logical {:from (- n 120) :to (+ n 7)}]]
    (= n 1) [[:fit] [:logical {:from -2 :to 2}]]
    :else [[:fit] [:right-offset 8] [:scroll-to-real-time]]))

(defn- stored-json
  [{:keys [kind from to missing?]}]
  (when-not missing?
    (js/JSON.stringify #js {:kind (name kind) :from from :to to})))

(defn- with-missing-records
  [sample-gen]
  (gen/frequency [[9 sample-gen]
                  [1 (gen/fmap (fn [sample] (assoc sample :missing? true)) sample-gen)]]))

(defn- load-from-local-storage-only
  [asset timeframe opts]
  (persistence/load-persisted-visible-range!
   asset timeframe
   (assoc opts
          :load-indexed-db-fn (fn [_ _] (js/Promise.resolve nil))
          :persist-indexed-db-fn (fn [_ _ _] (js/Promise.resolve nil)))))

(defn- apply-persisted
  [persisted candles]
  (let [calls* (atom [])]
    (-> (persistence/apply-persisted-visible-range!
         (fake-chart calls*)
         :1h
         {:asset "BTC"
          :candles candles
          :storage-get (fn [_] (stored-json persisted))
          :load-persisted-visible-range-fn load-from-local-storage-only})
        (.then (fn [applied?] {:applied? applied? :calls @calls*})))))

(def ^:private logical-apply-gen
  (gen/bind (gen/choose 1 200)
            (fn [n]
              (gen/fmap (fn [[a b]]
                          (let [[from to] (sort [a b])]
                            {:n n :from from :to to}))
                        (gen/one-of
                         [(gen/tuple (gen/choose -80 (+ n 120))
                                     (gen/choose -80 (+ n 120)))
                          (gen/tuple (gen/choose (- overhang) (+ n (dec overhang)))
                                     (gen/choose (- overhang) (+ n (dec overhang))))])))))

(def ^:private time-apply-gen
  (gen/bind (gen/tuple (gen/choose 1 200) interval-gen gen/boolean)
            (fn [[n interval ms?]]
              (gen/fmap (fn [[a b]]
                          (let [[from to] (sort [a b])]
                            {:n n :interval interval :ms? ms? :from from :to to}))
                        (gen/one-of
                         [(gen/tuple (gen/choose -80 (+ n 120))
                                     (gen/choose -80 (+ n 120)))
                          (gen/tuple (gen/choose (- overhang) (+ n (dec overhang)))
                                     (gen/choose (- overhang) (+ n (dec overhang))))])))))

(defn- in-domain?
  [n idx]
  (<= (- overhang) idx (+ (dec n) overhang)))

(defn- logical-case-failure
  [{:keys [n from to missing?] :as sample}]
  (let [persisted {:kind :logical :from from :to to :missing? missing?}
        restorable? (and (not missing?) (< from to))
        in-domain-range? (and (in-domain? n from) (in-domain? n to))
        last-index (dec n)
        expected (if in-domain-range?
                   (let [expected-to (if (< to last-index) (+ last-index right-offset) to)]
                     {:from (- expected-to (- to from)) :to expected-to})
                   (let [expected-to (+ last-index right-offset)]
                     {:from (max 0 (- expected-to (- to from))) :to expected-to}))]
    (-> (apply-persisted persisted (candles-at n 60 false))
        (.then (fn [{:keys [applied? calls]}]
                 (let [ok? (if restorable?
                             (and (true? applied?) (= [[:logical expected]] calls))
                             (and (false? applied?) (= (recent-default-calls n) calls)))]
                   (when-not ok? {:sample sample :applied? applied? :calls calls})))))))

(defn- time-case-failure
  [{:keys [n interval ms? from to missing?] :as sample}]
  (let [step (if (= 1 n) 1 interval)
        at (fn [idx] (+ base-time-sec (* idx step)))
        persisted {:kind :time :from (at from) :to (at to) :missing? missing?}
        restorable? (and (not missing?) (< from to))
        in-domain-range? (and (in-domain? n from) (in-domain? n to))
        last-time (+ base-time-sec (* (dec n) interval))
        width (- (at to) (at from))
        expected (if in-domain-range?
                   (let [expected-to (if (< (at to) last-time) (+ last-time (* step right-offset)) (at to))]
                     {:from (- expected-to width) :to expected-to})
                   (let [expected-to (+ last-time (* step right-offset))]
                     {:from (max base-time-sec (- expected-to width)) :to expected-to}))]
    (-> (apply-persisted persisted (candles-at n interval ms?))
        (.then (fn [{:keys [applied? calls]}]
                 (let [ok? (if restorable?
                             (and (true? applied?) (= [[:time expected]] calls))
                             (and (false? applied?) (= (recent-default-calls n) calls)))]
                   (when-not ok? {:sample sample :applied? applied? :calls calls})))))))

(defn- run-cases
  [samples case-failure]
  (-> (js/Promise.all (clj->js (mapv case-failure samples)))
      (.then (fn [results] (vec (remove nil? (array-seq results)))))))

(deftest persisted-logical-range-keeps-its-width-on-the-live-edge-property-test
  (async done
    (-> (run-cases (gen/sample (with-missing-records logical-apply-gen) 150) logical-case-failure)
        (.then (fn [failures]
                 (is (empty? failures) (pr-str (first failures)))
                 (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest persisted-time-range-keeps-its-span-on-the-live-edge-property-test
  (async done
    (-> (run-cases (gen/sample (with-missing-records time-apply-gen) 150) time-case-failure)
        (.then (fn [failures]
                 (is (empty? failures) (pr-str (first failures)))
                 (done)))
        (.catch (async-support/unexpected-error done)))))

(def ^:private asset-gen
  (gen/such-that #(not= "default" %)
                 (gen/one-of
                  [(gen/not-empty gen/string-alphanumeric)
                   (gen/elements ["BTC" "ETH" "BTC/USD" "a b" "xyz:1" "@107" "km:BTC" "a%3Ab"])
                   (gen/not-empty gen/string)])
                 100))

(def ^:private timeframe-gen
  (gen/elements [:1m :5m :1h :4h :1d :1w]))

(defn- requested-load-key
  [asset timeframe]
  (let [requested (atom nil)]
    (-> (persistence/load-persisted-visible-range!
         asset timeframe {:storage-get (fn [key] (reset! requested key) nil)
                          :load-indexed-db-fn (fn [_ _] nil)
                          :persist-indexed-db-fn (fn [_ _ _] nil)})
        (.catch (fn [_] nil)))
    @requested))

(defn- written-subscribe-key
  [asset timeframe]
  (let [handler* (atom nil)
        writes (atom [])
        time-scale #js {:getVisibleLogicalRange (fn [] #js {:from 1 :to 5})
                        :subscribeVisibleLogicalRangeChange (fn [h] (reset! handler* h))
                        :unsubscribeVisibleLogicalRangeChange (fn [_] nil)}
        chart #js {:timeScale (fn [] time-scale)}
        cleanup (persistence/subscribe-visible-range-persistence!
                 chart timeframe
                 {:asset asset
                  :storage-set! (fn [key _] (swap! writes conj key))
                  :debounce-ms 0
                  :set-timeout-fn (fn [f _] (f) :timeout-id)
                  :clear-timeout-fn (fn [_] nil)})]
    (@handler* #js {:from 1 :to 5})
    (cleanup)
    (first @writes)))

(deftest storage-keys-never-collide-across-assets-or-timeframes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [asset-a asset-gen
                               asset-b asset-gen
                               timeframe-a timeframe-gen
                               timeframe-b timeframe-gen]
                  (let [key-a (requested-load-key asset-a timeframe-a)
                        key-b (requested-load-key asset-b timeframe-b)]
                    (and (string? key-a)
                         (string? key-b)
                         (= (= [asset-a timeframe-a] [asset-b timeframe-b])
                            (= key-a key-b))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest persisted-range-write-key-round-trips-with-the-read-key-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [asset asset-gen
                               timeframe timeframe-gen]
                  (= (requested-load-key asset timeframe)
                     (written-subscribe-key asset timeframe))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private persist-events-gen
  (gen/vector (gen/tuple gen/boolean
                         (gen/choose -50 500)
                         (gen/choose 0 100))
              1 8))

(defn- run-persist-events
  [events]
  (let [handler* (atom nil)
        pending* (atom nil)
        allow* (atom true)
        writes (atom [])
        notified (atom 0)
        time-scale #js {:subscribeVisibleLogicalRangeChange (fn [h] (reset! handler* h))
                        :unsubscribeVisibleLogicalRangeChange (fn [_] nil)}
        chart #js {:timeScale (fn [] time-scale)}
        _ (persistence/subscribe-visible-range-persistence!
           chart :1h
           {:asset "BTC"
            :storage-set! (fn [_ value]
                            (swap! writes conj (js->clj (js/JSON.parse value) :keywordize-keys true)))
            :allow-persist-fn (fn [] @allow*)
            :on-visible-range-change! (fn [] (swap! notified inc))
            :set-timeout-fn (fn [f _] (reset! pending* f) :timeout-id)
            :clear-timeout-fn (fn [_] (reset! pending* nil))})]
    (doseq [[allow? from width] events]
      (reset! allow* allow?)
      (@handler* #js {:from from :to (+ from width)}))
    (reset! allow* true)
    (when-let [flush @pending*]
      (reset! pending* nil)
      (flush))
    {:writes @writes :notified @notified}))

(deftest range-captured-while-persist-is-disallowed-is-never-written-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [events persist-events-gen]
                  (let [{:keys [writes notified]} (run-persist-events events)
                        allowed (filterv first events)
                        [_ last-from last-width] (peek allowed)]
                    (if (seq allowed)
                      (= [{:kind "logical" :from last-from :to (+ last-from last-width)}] writes)
                      (and (empty? writes)
                           (= (count events) notified))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- restore-stale?
  [state candles]
  (#'hyperopen.views.trading-chart.runtime/restore-stale-for-candles? state candles))

(defn- seed-state
  [tried? seed-candles]
  {:visible-range-restore-tried? tried?
   :visible-range-restore-candle-count (count seed-candles)
   :visible-range-restore-oldest-time-ms (* 1000 (apply min (map :time seed-candles)))})

(def ^:private restore-scenario-gen
  (gen/tuple (gen/choose 1 60) (gen/choose 1 40) (gen/choose 0 40) gen/boolean))

(deftest restore-is-stale-only-when-older-history-lands-on-a-partial-seed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[seed-n prepended appended tried?] restore-scenario-gen]
                  (let [seed (candles-at seed-n 60 false)
                        older (vec (for [i (range 1 (inc prepended))]
                                     (assoc (first seed) :time (- base-time-sec (* i 60)))))
                        newer (vec (for [i (range appended)]
                                     (assoc (first seed) :time (+ base-time-sec (* (+ seed-n i) 60)))))
                        state (seed-state tried? seed)
                        partial-seed? (< seed-n 32)]
                    (and (= (and tried? partial-seed?) (restore-stale? state (into older seed)))
                         (false? (restore-stale? state (into seed newer)))
                         (false? (restore-stale? state seed))
                         (false? (restore-stale? (seed-state false seed) (into older seed)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
