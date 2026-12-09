(ns hyperopen.portfolio.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.actions :as actions]
            [hyperopen.vaults.actions :as vault-actions]
            [hyperopen.views.account-equity-view :as account-equity-view]
            [hyperopen.views.portfolio.vm :as vm]
            [hyperopen.views.portfolio.vm.benchmarks.computation :as computation]
            [hyperopen.views.portfolio.vm.history :as vm-history]))

(def ^:private hex-chars "0123456789abcdefABCDEF")

(def ^:private address-gen
  (gen/fmap (fn [chars] (str "0x" (apply str chars)))
            (gen/vector (gen/elements (seq hex-chars)) 40)))

(def ^:private distinct-addresses-gen
  (gen/fmap (fn [addresses]
              (vec (distinct (map str/lower-case addresses))))
            (gen/vector address-gen 2 4)))

(def ^:private vault-address-gen
  (gen/fmap (fn [chars] (str "vault:0x" (apply str chars)))
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(def ^:private benchmark-coin-gen
  (gen/one-of [(gen/elements ["SPY" "QQQ" "ETH" "BTC"])
               vault-address-gen
               (gen/fmap #(str "trader:" %) address-gen)]))

(def ^:private time-range-gen
  (gen/elements [:day :week :month :three-month :six-month :one-year :two-year :all-time]))

(defn- run-property
  [n property]
  (let [result (tc/quick-check n property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- save-many-writes
  [effects]
  (some (fn [effect]
          (when (= :effects/save-many (first effect))
            (into {} (map (fn [[path value]] [path value])) (second effect))))
        effects))

(deftest select-portfolio-benchmark-closes-suggestions-overlay-property-test
  (run-property
   150
   (prop/for-all [coin benchmark-coin-gen
                  prior (gen/vector benchmark-coin-gen 0 3)
                  open? gen/boolean
                  range time-range-gen
                  search (gen/elements ["" "sp" "0xabc"])]
     (let [state {:portfolio-ui {:returns-benchmark-coins prior
                                 :returns-benchmark-search search
                                 :returns-benchmark-suggestions-open? open?
                                 :summary-time-range range}}
           writes (save-many-writes (actions/select-portfolio-returns-benchmark state coin))]
       (boolean
        (and (false? (get writes [:portfolio-ui :returns-benchmark-suggestions-open?]))
             (= "" (get writes [:portfolio-ui :returns-benchmark-search]))
             (some #{(actions/normalize-portfolio-returns-benchmark-coin coin)}
                   (get writes [:portfolio-ui :returns-benchmark-coins]))))))))

(deftest select-vault-detail-benchmark-closes-suggestions-overlay-property-test
  (run-property
   150
   (prop/for-all [coin benchmark-coin-gen
                  prior (gen/vector benchmark-coin-gen 0 3)
                  open? gen/boolean
                  search (gen/elements ["" "sp" "0xabc"])]
     (let [state {:vaults-ui {:detail-returns-benchmark-coins prior
                              :detail-returns-benchmark-search search
                              :detail-returns-benchmark-suggestions-open? open?}}
           writes (save-many-writes (vault-actions/select-vault-detail-returns-benchmark state coin))]
       (boolean
        (and (false? (get writes [:vaults-ui :detail-returns-benchmark-suggestions-open?]))
             (= "" (get writes [:vaults-ui :detail-returns-benchmark-search]))
             (some #{(actions/normalize-portfolio-returns-benchmark-coin coin)}
                   (get writes [:vaults-ui :detail-returns-benchmark-coins]))))))))

(defn- fetch-effect?
  [effect]
  (= :effects/api-fetch-trader-portfolio-benchmark (first effect)))

(def ^:private trader-fetch-scenario-gen
  (gen/let [addresses distinct-addresses-gen
            current-idx (gen/choose 0 (dec (count addresses)))
            flags (gen/vector (gen/elements [:none :cached :loading]) (count addresses))
            upper? gen/boolean
            repeated? gen/boolean]
    {:addresses addresses
     :current (nth addresses current-idx)
     :flags (zipmap addresses flags)
     :upper? upper?
     :repeated? repeated?}))

(defn- trader-fetch-state
  [{:keys [addresses current flags upper? repeated?]}]
  (let [render (fn [address]
                 (str "trader:" (if upper?
                                  (str "0x" (str/upper-case (subs address 2)))
                                  address)))
        coins (cond-> (mapv render addresses)
                repeated? (into (map render addresses)))]
    {:account-context {:spectate-mode {:active? true :address current}}
     :portfolio-ui {:returns-benchmark-coins coins}
     :portfolio {:trader-benchmarks-by-address
                 (into {} (keep (fn [[address flag]]
                                  (when (= :cached flag)
                                    [address {:summary-by-key {}}])))
                       flags)
                 :loading {:trader-benchmarks-by-address
                           (into {} (keep (fn [[address flag]]
                                            (when (= :loading flag)
                                              [address true])))
                                 flags)}}}))

(deftest trader-benchmark-fetch-effects-skip-current-cached-and-loading-addresses-property-test
  (run-property
   200
   (prop/for-all [scenario trader-fetch-scenario-gen]
     (let [{:keys [addresses current flags]} scenario
           expected (->> addresses
                         (remove #(or (= % current) (not= :none (get flags %))))
                         (mapv (fn [address]
                                 [:effects/api-fetch-trader-portfolio-benchmark address])))]
       (= expected
          (actions/ensure-portfolio-trader-benchmark-effects (trader-fetch-state scenario)))))))

(deftest selecting-own-account-as-trader-benchmark-never-fetches-property-test
  (run-property
   150
   (prop/for-all [address address-gen
                  prior (gen/vector (gen/elements ["SPY" "ETH"]) 0 2)]
     (let [state {:account-context {:spectate-mode {:active? true
                                                    :address (str/lower-case address)}}
                  :portfolio-ui {:returns-benchmark-coins prior}}
           effects (actions/select-portfolio-returns-benchmark state (str "trader:" address))]
       (not-any? fetch-effect? effects)))))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private base-ms
  (.getTime (js/Date. "2024-01-01T00:00:00.000Z")))

(defn- summary-from-pnl
  [pnls]
  {:month {:pnlHistory (vec (map-indexed (fn [i pnl] [(+ base-ms (* i day-ms)) pnl]) pnls))
           :accountValueHistory (vec (map-indexed (fn [i _] [(+ base-ms (* i day-ms)) (+ 100 (* 3 i))]) pnls))
           :vlm 0}})

(def ^:private pnls-gen
  (gen/fmap (fn [values] (into [0] values))
            (gen/vector (gen/choose -40 80) 2 6)))

(def ^:private stub-equity
  (fn [_]
    {:spot-equity 10
     :perps-value 10
     :cross-account-value 10
     :unrealized-pnl 0}))

(deftest self-trader-benchmark-reads-viewed-account-summary-property-test
  (with-redefs [account-equity-view/account-equity-metrics stub-equity]
    (run-property
     100
     (prop/for-all [self-address address-gen
                    other-address address-gen
                    pnls pnls-gen]
       (let [self (str/lower-case self-address)
             other (str/lower-case other-address)
             summary (summary-from-pnl pnls)
             coin (str "trader:" self)
             self-state {:account-context {:spectate-mode {:active? true :address self}}
                         :portfolio {:summary-by-key summary}}
             other-state {:account-context {:spectate-mode {:active? true :address other}}
                          :portfolio {:trader-benchmarks-by-address
                                      {self {:summary-by-key summary}}}}
             rows-of (fn [state]
                       (get (computation/benchmark-cumulative-return-rows-by-coin
                             state :all :month [coin] nil nil nil)
                            coin))
             self-rows (rows-of self-state)]
         (boolean
          (or (= self other)
              (and (seq self-rows)
                   (= self-rows (rows-of other-state))))))))))

(deftest portfolio-vm-benchmark-cache-follows-viewed-account-property-test
  (with-redefs [account-equity-view/account-equity-metrics stub-equity]
    (run-property
     50
     (prop/for-all [address-a address-gen
                    address-b address-gen
                    pnls pnls-gen]
       (let [a (str/lower-case address-a)
             b (str/lower-case address-b)
             coin (str "trader:" a)
             benchmarks {a {:summary-by-key (summary-from-pnl
                                             (map-indexed (fn [i p] (+ (* 3 p) (* 7 i))) pnls))}}
             state-for (fn [viewed]
                         {:account {:mode :classic}
                          :account-context {:spectate-mode {:active? true :address viewed}}
                          :portfolio-ui {:summary-scope :all
                                         :summary-time-range :month
                                         :chart-tab :returns
                                         :returns-benchmark-coins [coin]
                                         :returns-benchmark-coin coin}
                          :portfolio {:summary-by-key (summary-from-pnl pnls)
                                      :trader-benchmarks-by-address benchmarks}})
             series-of (fn [state]
                         (->> (get-in (vm/portfolio-vm state) [:chart :series])
                              (filter #(= :benchmark-0 (:id %)))
                              first
                              :points))]
         (vm/reset-portfolio-vm-cache!)
         (let [fresh (series-of (state-for b))]
           (vm/reset-portfolio-vm-cache!)
           (series-of (state-for a))
           (let [after-switch (series-of (state-for b))]
             (vm/reset-portfolio-vm-cache!)
             (boolean (or (= a b) (= fresh after-switch))))))))))

(defn- approx=
  [a b]
  (< (js/Math.abs (- a b)) 1e-6))

(def ^:private benchmark-rows-gen
  (gen/fmap (fn [percents]
              (vec (map-indexed (fn [i percent] [(* (inc i) 1000) percent]) percents)))
            (gen/vector (gen/double* {:min -90 :max 500 :NaN? false :infinite? false}) 1 8)))

(deftest aligned-summary-return-rows-rebase-to-first-aligned-factor-property-test
  (run-property
   200
   (prop/for-all [rows benchmark-rows-gen
                  start (gen/choose 0 9)
                  steps (gen/vector (gen/choose 1 1500) 1 6)]
     (let [times (vec (reductions + (* start 1000) steps))
           aligned (vm-history/aligned-summary-return-rows rows (mapv (fn [t] {:time-ms t}) times))
           value-at (fn [t]
                      (some->> rows (filter #(<= (first %) t)) last second))
           first-value (some value-at times)
           anchor (some-> first-value (#(+ 1 (/ % 100))))]
       (every? true?
               (map (fn [[t out]]
                      (approx= (+ 1 (/ out 100))
                               (/ (+ 1 (/ (value-at t) 100)) anchor)))
                    aligned))))))

(deftest aligned-summary-return-rows-start-at-zero-property-test
  (run-property
   200
   (prop/for-all [rows benchmark-rows-gen
                  steps (gen/vector (gen/choose 1 1500) 1 6)]
     (let [times (vec (reductions + 1000 steps))
           aligned (vm-history/aligned-summary-return-rows rows (mapv (fn [t] {:time-ms t}) times))]
       (or (empty? aligned)
           (approx= 0 (second (first aligned))))))))
