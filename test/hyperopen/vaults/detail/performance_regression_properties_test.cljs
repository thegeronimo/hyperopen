(ns hyperopen.vaults.detail.performance-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.application.ui-state :as ui-state]
            [hyperopen.vaults.detail.performance :as performance]
            [hyperopen.views.vaults.detail-vm.chart-section :as chart-section]
            [hyperopen.views.vaults.list-view.controls :as controls]))

(def ^:private presets
  [:day :week :month :three-month :six-month :one-year :two-year :all-time])

(def ^:private derived-range-months
  {:three-month 3
   :six-month 6
   :one-year 12
   :two-year 24})

(def ^:private derived-range-gen
  (gen/elements (keys derived-range-months)))

(def ^:private day-ms
  86400000)

(defn- months-before
  [time-ms months]
  (let [date (js/Date. time-ms)]
    (js/Date.UTC (.getUTCFullYear date)
                 (- (.getUTCMonth date) months)
                 (.getUTCDate date)
                 (.getUTCHours date)
                 (.getUTCMinutes date)
                 (.getUTCSeconds date)
                 (.getUTCMilliseconds date))))

(def ^:private history-gen
  (gen/let [end-day (gen/choose 19000 20500)
            steps (gen/vector (gen/tuple (gen/choose 1 20)
                                         (gen/choose 0 86399999)
                                         (gen/double* {:infinite? false :NaN? false :min 0 :max 1e6})
                                         (gen/double* {:infinite? false :NaN? false :min -1e5 :max 1e5}))
                              2 60)]
    (let [step-count (count steps)
          rows (loop [idx 0
                      day (- end-day (reduce + (map first steps)))
                      acc []]
                 (if (= idx step-count)
                   acc
                   (let [[gap jitter account pnl] (nth steps idx)
                         day* (+ day gap)]
                     (recur (inc idx)
                            day*
                            (conj acc {:time-ms (+ (* day* day-ms) (quot jitter 2) idx)
                                       :account account
                                       :pnl pnl})))))]
      rows)))

(defn- all-time-details
  [rows]
  {:portfolio {:all-time {:accountValueHistory (mapv (fn [{:keys [time-ms account]}] [time-ms account]) rows)
                          :pnlHistory (mapv (fn [{:keys [time-ms pnl]}] [time-ms pnl]) rows)}}})

(defn- close?
  [a b]
  (< (js/Math.abs (- a b)) 1e-6))

(deftest derived-range-window-keeps-calendar-window-and-rebases-pnl-property-test
  (let [property (prop/for-all [rows history-gen
                                range-key derived-range-gen]
                   (let [summary (performance/portfolio-summary (all-time-details rows) range-key)
                         cutoff (months-before (:time-ms (last rows))
                                               (get derived-range-months range-key))
                         window (filterv #(>= (:time-ms %) cutoff) rows)
                         base-pnl (:pnl (first window))]
                     (and (= (mapv :time-ms window)
                             (mapv first (:accountValueHistory summary)))
                          (= (mapv :time-ms window)
                             (mapv first (:pnlHistory summary)))
                          (every? true? (map (fn [row [_ account]] (close? (:account row) account))
                                             window
                                             (:accountValueHistory summary)))
                          (every? true? (map (fn [row [_ pnl]] (close? (- (:pnl row) base-pnl) pnl))
                                             window
                                             (:pnlHistory summary)))
                          (= (:time-ms (last rows))
                             (first (last (:accountValueHistory summary)))))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest derived-range-windows-nest-from-shortest-to-longest-property-test
  (let [property (prop/for-all [rows history-gen]
                   (let [times-of (fn [range-key]
                                    (->> (performance/portfolio-summary (all-time-details rows) range-key)
                                         :accountValueHistory
                                         (mapv first)))
                         ordered (mapv times-of [:three-month :six-month :one-year :two-year])
                         all-times (mapv :time-ms rows)]
                     (and (every? (fn [[shorter longer]]
                                    (every? (set longer) shorter))
                                  (partition 2 1 ordered))
                          (every? (set all-times) (last ordered)))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest derived-range-pnl-rebasing-preserves-consecutive-differences-property-test
  (let [property (prop/for-all [rows history-gen
                                range-key derived-range-gen]
                   (let [summary (performance/portfolio-summary (all-time-details rows) range-key)
                         pnl-values (mapv second (:pnlHistory summary))
                         cutoff (months-before (:time-ms (last rows))
                                               (get derived-range-months range-key))
                         window (filterv #(>= (:time-ms %) cutoff) rows)]
                     (and (close? 0 (first pnl-values))
                          (every? true?
                                  (map (fn [[a b] [x y]]
                                         (close? (- (:pnl y) (:pnl x)) (- b a)))
                                       (partition 2 1 pnl-values)
                                       (partition 2 1 window))))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-snapshot-range-normalizer-fixes-every-preset-property-test
  (let [property (prop/for-all [range-key (gen/elements presets)]
                   (and (= range-key (ui-state/normalize-vault-snapshot-range range-key))
                        (= range-key (ui-state/normalize-vault-snapshot-range (name range-key)))
                        (= range-key (ui-state/normalize-vault-snapshot-range
                                      (ui-state/normalize-vault-snapshot-range range-key)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-snapshot-range-normalizer-accepts-aliases-and-defaults-garbage-property-test
  (let [aliases {"3m" :three-month "6m" :six-month "1y" :one-year "2y" :two-year
                 "allTime" :all-time "ALLTIME" :all-time}
        alias-property (prop/for-all [[text expected] (gen/elements (vec aliases))]
                         (= expected (ui-state/normalize-vault-snapshot-range text)))
        garbage-property (prop/for-all [text gen/string-alphanumeric]
                           (= :month (ui-state/normalize-vault-snapshot-range (str "zz-" text))))
        arbitrary-property (prop/for-all [value (gen/one-of [gen/string gen/keyword (gen/return nil) gen/small-integer])]
                             (let [normalized (ui-state/normalize-vault-snapshot-range value)]
                               (and (some (set presets) [normalized])
                                    (= normalized (ui-state/normalize-vault-snapshot-range normalized)))))]
    (doseq [property [alias-property garbage-property arbitrary-property]]
      (let [result (tc/quick-check 100 property)]
        (is (true? (:pass? result)) (pr-str (:shrunk result)))))))

(defn- range-menu-options
  [tree]
  (mapv (fn [button]
          (let [[label marker] (hiccup/collect-strings button)
                [action range-key] (first (get-in button [1 :on :click]))]
            {:action action
             :range range-key
             :label label
             :on? (= "ON" marker)}))
        (hiccup/find-all-nodes tree #(and (= :button (first %))
                                          (some? (get-in % [1 :on :click]))))))

(defn- range-menu-trigger-text
  [tree]
  (last (hiccup/collect-strings (hiccup/find-by-data-role tree "vaults-range-menu-trigger"))))

(deftest vault-range-selectors-label-and-mark-the-selected-preset-property-test
  (let [property (prop/for-all [selected (gen/elements presets)]
                   (let [tree (controls/range-menu selected)
                         options (range-menu-options tree)
                         active (filterv :on? options)
                         detail-option (some #(when (= selected (:value %)) %)
                                             @#'chart-section/chart-timeframe-options)]
                     (and (every? #(= :actions/set-vaults-snapshot-range (:action %)) options)
                          (= presets (mapv :range options))
                          (= [selected] (mapv :range active))
                          (= (:label (first active)) (range-menu-trigger-text tree))
                          (= (:label (first active)) (:label detail-option)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
