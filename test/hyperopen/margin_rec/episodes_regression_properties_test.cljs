(ns hyperopen.margin-rec.episodes-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.margin-rec.episodes :as episodes]
            [hyperopen.views.account-info.margin-recommendation-panel :as panel]))

(def ^:private hour-ms 3600000)

(def ^:private minute-ms 60000)

(defn- side-for
  [delta]
  (if (pos? delta) "B" "A"))

(def ^:private order-gen
  (gen/let [units (gen/choose 1 6)
            sell? gen/boolean
            parts (gen/choose 1 8)
            gap-hours (gen/choose 1 200)
            oid? gen/boolean
            weights (gen/vector (gen/choose 1 5) 8)
            spacing-fractions (gen/vector (gen/choose 0 1000) 8)]
    {:delta (if sell? (- units) units)
     :parts (min parts units)
     :gap-ms (* gap-hours hour-ms)
     :oid? oid?
     :weights weights
     :spacing-fractions spacing-fractions}))

(def ^:private coin-history-gen
  (gen/let [start-hours (gen/choose 0 1000)
            with-start-position? gen/boolean
            orders (gen/vector order-gen 1 16)]
    {:start-ms (* start-hours hour-ms)
     :with-start-position? with-start-position?
     :orders orders}))

(defn- split-units
  [units parts weights]
  (let [base (vec (repeat parts 1))
        extra (- units parts)]
    (reduce (fn [acc i]
              (update acc (mod (nth weights (mod i (count weights))) parts) inc))
            base
            (range extra))))

(defn- partial-offsets
  [{:keys [parts gap-ms oid? spacing-fractions]}]
  (let [step-cap (if oid?
                   (/ (/ gap-ms 2) (max 1 parts))
                   minute-ms)]
    (reductions +
                0
                (map (fn [fraction]
                       (js/Math.floor (* step-cap (/ fraction 1000))))
                     (take (dec parts) (rest spacing-fractions))))))

(defn- history->rows
  [coin-index {:keys [coin start-ms with-start-position? orders]}]
  (loop [orders orders
         t start-ms
         net 0
         order-index 0
         whole []
         split []]
    (if-let [{:keys [delta parts weights gap-ms oid?] :as order} (first orders)]
      (let [oid (when oid? (+ (* 1000 coin-index) order-index 1))
            row (fn [time-ms start sz-delta]
                  (cond-> {:coin coin
                           :time time-ms
                           :side (side-for sz-delta)
                           :sz (str (js/Math.abs sz-delta))}
                    with-start-position? (assoc :startPosition (str start))
                    oid (assoc :oid oid)))
            sign (if (neg? delta) -1 1)
            sizes (split-units (js/Math.abs delta) parts weights)
            offsets (partial-offsets order)
            partial-rows (loop [sizes sizes
                                offsets offsets
                                running net
                                rows []]
                           (if-let [size (first sizes)]
                             (recur (rest sizes)
                                    (rest offsets)
                                    (+ running (* sign size))
                                    (conj rows (row (+ t (first offsets))
                                                    running
                                                    (* sign size))))
                             rows))]
        (recur (rest orders)
               (+ t gap-ms)
               (+ net delta)
               (inc order-index)
               (conj whole (row t net delta))
               (into split partial-rows)))
      {:whole whole :split split})))

(def ^:private split-scenario-gen
  (gen/fmap (fn [histories]
              (let [built (map-indexed history->rows histories)]
                {:coins (distinct (map :coin histories))
                 :whole (vec (mapcat :whole built))
                 :split (vec (mapcat :split built))}))
            (gen/let [coins (gen/shuffle ["TSM" "xyz:TSM" "ETH" "SOL" "xyz:NVDA"])
                      histories (gen/vector coin-history-gen 1 4)]
              (mapv #(assoc %2 :coin %1) coins histories))))

(defn- coin-fills
  [rows coin]
  (filter #(= coin (:coin %)) (keep episodes/normalize-fill rows)))

(defn- close-to?
  [a b]
  (<= (js/Math.abs (- a b)) (* 1e-9 (max 1 (js/Math.abs a) (js/Math.abs b)))))

(defn- same-horizon?
  [a b]
  (and (= (:source a) (:source b))
       (= (:samples a) (:samples b))
       (close-to? (:hours a) (:hours b))))

(deftest splitting-orders-into-partial-fills-never-changes-the-horizon-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [coins whole split]} split-scenario-gen]
                  (every? (fn [coin]
                            (same-horizon? (episodes/horizon-hours whole coin)
                                           (episodes/horizon-hours split coin)))
                          (cons nil coins))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest coalesced-partial-fills-reproduce-the-whole-order-gaps-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [coins whole split]} split-scenario-gen]
                  (every? (fn [coin]
                            (= (episodes/intervention-gaps-for-coin
                                (episodes/coalesce-fills (coin-fills whole coin)))
                               (episodes/intervention-gaps-for-coin
                                (episodes/coalesce-fills (coin-fills split coin)))))
                          coins)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private raw-fill-gen
  (gen/let [t (gen/choose 0 (* 4 hour-ms))
            side (gen/elements ["B" "A"])
            sz (gen/choose 1 9)
            oid (gen/one-of [(gen/return nil) (gen/choose 1 4)])]
    (cond-> {:coin "TSM" :time t :side side :sz (str sz)}
      oid (assoc :oid oid))))

(deftest coalesce-fills-conserves-net-change-and-never-adds-fills-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector raw-fill-gen 0 30)]
                  (let [fills (keep episodes/normalize-fill rows)
                        merged (episodes/coalesce-fills fills)]
                    (and (<= (count merged) (count fills))
                         (close-to? (reduce + 0 (map :delta fills))
                                    (reduce + 0 (map :delta merged)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- quantile-r7
  [values p]
  (let [sorted (vec (sort values))
        h (* p (dec (count sorted)))
        lo (js/Math.floor h)
        hi (js/Math.ceil h)]
    (+ (nth sorted lo)
       (* (- h lo) (- (nth sorted hi) (nth sorted lo))))))

(defn- clamp-hours
  [hours]
  (-> hours
      (max episodes/min-horizon-hours)
      (min episodes/max-horizon-hours)))

(def ^:private held-market-gen
  (gen/let [holds (gen/vector (gen/choose 1000 (* 300 hour-ms)) 1 10)
            idles (gen/vector (gen/choose 1000 (* 48 hour-ms)) 10)]
    {:holds holds :idles idles}))

(def ^:private scalp-market-gen
  (gen/let [holds (gen/vector (gen/choose 1000 120000) 1 150)
            idles (gen/vector (gen/choose 1000 30000) 10)]
    {:holds holds :idles idles}))

(def ^:private other-market-gen
  (gen/let [market (gen/one-of [held-market-gen scalp-market-gen])
            short? gen/boolean]
    (assoc market :short? short?)))

(def ^:private thin-target-gen
  (gen/let [holds (gen/vector (gen/choose 1000 (* 300 hour-ms)) 0 7)
            idles (gen/vector (gen/choose 1000 (* 48 hour-ms)) 10)
            short? gen/boolean]
    {:holds holds :idles idles :short? short?}))

(defn- market-rows
  [coin {:keys [holds idles short?]}]
  (let [open-side (if short? "A" "B")
        close-side (if short? "B" "A")
        start (if short? -1 1)]
    (loop [holds holds
           i 0
           t 0
           rows []]
      (if-let [hold (first holds)]
        (let [close-t (+ t hold)
              idle (nth idles (mod i (count idles)))]
          (recur (rest holds)
                 (inc i)
                 (+ close-t idle)
                 (conj rows
                       {:coin coin :time t :side open-side :sz "1" :startPosition "0"}
                       {:coin coin :time close-t :side close-side :sz "1"
                        :startPosition (str start)})))
        rows))))

(def ^:private account-scenario-gen
  (gen/let [target thin-target-gen
            others (gen/vector other-market-gen 0 7)]
    {:target target
     :others (vec (map-indexed (fn [i market] (assoc market :coin (str "M" i)))
                               others))}))

(defn- scenario-rows
  [{:keys [target others]}]
  (vec (concat (market-rows "TARGET" target)
               (mapcat #(market-rows (:coin %) %) others))))

(defn- reference-account-horizon
  [{:keys [target others]}]
  (let [market-horizons (->> (cons target others)
                             (map :holds)
                             (filter seq)
                             (map #(/ (quantile-r7 % 0.8) hour-ms)))]
    (if (>= (count market-horizons) 3)
      {:source :account
       :samples (count market-horizons)
       :hours (clamp-hours (quantile-r7 market-horizons 0.5))}
      {:source :default
       :samples 0
       :hours episodes/default-horizon-hours})))

(deftest thin-position-horizon-is-the-median-of-per-market-horizons-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario account-scenario-gen]
                  (same-horizon? (reference-account-horizon scenario)
                                 (episodes/horizon-hours (scenario-rows scenario)
                                                         "TARGET"))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- lowest-horizon-market-index
  [others]
  (->> others
       (map-indexed (fn [i {:keys [holds]}]
                      [i (quantile-r7 holds 0.8)]))
       (apply min-key second)
       first))

(deftest extra-scalping-in-the-fastest-market-cannot-move-the-account-horizon-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [target others] :as scenario} account-scenario-gen
                               scalps (gen/vector (gen/choose 1000 5000) 1 300)]
                  (let [index (when (seq others) (lowest-horizon-market-index others))
                        floor-hold (when index
                                     (apply min (:holds (nth others index))))
                        extra (map #(min % floor-hold) (or scalps []))
                        inflated (if index
                                   (update-in scenario [:others index :holds]
                                              #(vec (concat % extra)))
                                   scenario)
                        before (episodes/horizon-hours (scenario-rows scenario) "TARGET")
                        after (episodes/horizon-hours (scenario-rows inflated) "TARGET")
                        target-horizon (when (seq (:holds target))
                                         (quantile-r7 (:holds target) 0.8))
                        lowest-still-lowest? (or (nil? target-horizon)
                                                 (nil? index)
                                                 (<= (quantile-r7 (:holds (nth others index)) 0.8)
                                                     target-horizon))]
                    (or (not= :account (:source before))
                        (not lowest-still-lowest?)
                        (close-to? (:hours before) (:hours after))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- traded-market-count
  [{:keys [target others]}]
  (count (filter (comp seq :holds) (cons target others))))

(defn- basis-counts-markets?
  [basis market-count]
  (some? (re-find (re-pattern (str "(^|\\D)" market-count " markets\\b")) basis)))

(deftest account-horizon-copy-counts-the-markets-it-was-drawn-from-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario account-scenario-gen]
                  (let [horizon (episodes/horizon-hours (scenario-rows scenario) "TARGET")
                        basis (:basis (panel/horizon-copy horizon))]
                    (or (not= :account (:source horizon))
                        (basis-counts-markets? basis (traded-market-count scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
