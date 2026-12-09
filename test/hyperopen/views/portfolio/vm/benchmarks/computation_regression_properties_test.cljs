(ns hyperopen.views.portfolio.vm.benchmarks.computation-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.portfolio.vm.benchmarks.computation :as computation]))

(def ^:private day-ms
  86400000)

(def ^:private base-ms
  1704067200000)

(def ^:private trader-address
  "0x7c930969fcf3e5a5c78bcf2e1cefda3f53e3c8fd")

(def ^:private vault-address
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private day-offsets-gen
  (gen/fmap (fn [offsets] (vec (sort offsets)))
            (gen/set (gen/choose 0 30) {:min-elements 2 :max-elements 6})))

(def ^:private pnl-gen
  (gen/fmap #(/ % 4) (gen/choose -200 1200)))

(defn- history-for
  [offsets pnls]
  (let [times (mapv #(+ base-ms (* % day-ms)) offsets)
        pnl-rows (mapv vector times pnls)
        value-rows (mapv (fn [t pnl] [t (+ 100 pnl)]) times pnls)]
    {:times times
     :pnls pnls
     :summary {:pnlHistory pnl-rows
               :accountValueHistory value-rows}}))

(def ^:private history-gen
  (gen/bind day-offsets-gen
            (fn [offsets]
              (gen/fmap (fn [pnls] (history-for offsets (assoc pnls 0 0)))
                        (gen/vector pnl-gen (count offsets))))))

(defn- context-for
  [state strategy-summary coin]
  (computation/benchmark-computation-context state
                                             strategy-summary
                                             :all
                                             :month
                                             {:selected-coins [coin]}))

(defn- trader-state
  [strategy-summary trader-summary]
  {:portfolio {:summary-by-key {:month strategy-summary}
               :trader-benchmarks-by-address
               {trader-address {:summary-by-key {:month trader-summary}}}}})

(defn- vault-state
  [strategy-summary vault-summary]
  {:portfolio {:summary-by-key {:month strategy-summary}}
   :vaults {:benchmark-details-by-address
            {vault-address {:portfolio {:month vault-summary}}}}})

(defn- rows-match-history?
  [rows {:keys [times pnls]}]
  (and (= times (mapv first rows))
       (every? true?
               (map (fn [expected [_ actual]]
                      (< (js/Math.abs (- expected actual)) 1e-6))
                    pnls
                    rows))))

(deftest trader-benchmark-rows-keep-native-timestamps-regardless-of-strategy-grid-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [strategy history-gen
                               other-strategy history-gen
                               trader history-gen]
                  (let [coin (str "trader:" trader-address)
                        rows-for (fn [strategy*]
                                   (get (:benchmark-cumulative-rows-by-coin
                                         (context-for (trader-state (:summary strategy*)
                                                                    (:summary trader))
                                                      (:summary strategy*)
                                                      coin))
                                        coin))
                        rows (rows-for strategy)]
                    (and (rows-match-history? rows trader)
                         (= rows (rows-for other-strategy))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-benchmark-rows-keep-native-timestamps-regardless-of-strategy-grid-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [strategy history-gen
                               other-strategy history-gen
                               vault history-gen]
                  (let [coin (str "vault:" vault-address)
                        rows-for (fn [strategy*]
                                   (get (:benchmark-cumulative-rows-by-coin
                                         (context-for (vault-state (:summary strategy*)
                                                                   (:summary vault))
                                                      (:summary strategy*)
                                                      coin))
                                        coin))
                        rows (rows-for strategy)]
                    (and (rows-match-history? rows vault)
                         (= rows (rows-for other-strategy))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private empty-strategy-summary-gen
  (gen/elements [{}
                 {:pnlHistory [] :accountValueHistory []}
                 {:pnlHistory nil :accountValueHistory nil}]))

(deftest trader-and-vault-benchmark-rows-survive-empty-strategy-series-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [empty-summary empty-strategy-summary-gen
                               trader history-gen
                               vault history-gen]
                  (let [trader-coin (str "trader:" trader-address)
                        vault-coin (str "vault:" vault-address)
                        trader-context (context-for (trader-state empty-summary (:summary trader))
                                                    empty-summary
                                                    trader-coin)
                        vault-context (context-for (vault-state empty-summary (:summary vault))
                                                   empty-summary
                                                   vault-coin)]
                    (and (empty? (:strategy-cumulative-rows trader-context))
                         (empty? (:strategy-cumulative-rows vault-context))
                         (rows-match-history?
                          (get (:benchmark-cumulative-rows-by-coin trader-context) trader-coin)
                          trader)
                         (rows-match-history?
                          (get (:benchmark-cumulative-rows-by-coin vault-context) vault-coin)
                          vault)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hour-ms
  3600000)

(defn- candles-around-strategy-end-gen
  [end-ms]
  (gen/bind (gen/tuple (gen/choose 1 48)
                       (gen/choose 1 240)
                       (gen/set (gen/choose (* -32 24) (* 10 24)) {:max-elements 12}))
            (fn [[hours-before-window hours-after-end hour-offsets]]
              (let [offsets (-> hour-offsets
                                (conj (- (+ (* 30 24) hours-before-window)))
                                (conj hours-after-end)
                                sort
                                vec)]
                (gen/fmap (fn [closes]
                            (mapv (fn [offset close]
                                    {:t (+ end-ms (* offset hour-ms)) :c close})
                                  offsets
                                  closes))
                          (gen/vector (gen/choose 10 500) (count offsets)))))))

(def ^:private strategy-and-candles-gen
  (gen/bind history-gen
            (fn [strategy]
              (gen/fmap (fn [candles] [strategy candles])
                        (candles-around-strategy-end-gen (last (:times strategy)))))))

(deftest market-benchmark-rows-follow-candles-up-to-strategy-end-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[strategy candles] strategy-and-candles-gen]
                  (let [state (assoc (trader-state (:summary strategy) (:summary strategy))
                                     :candles {"SPY" {:1h candles}})
                        context (context-for state (:summary strategy) "SPY")
                        rows (get (:benchmark-cumulative-rows-by-coin context) "SPY")
                        end-ms (last (:times strategy))
                        [anchor-ms anchor-value] (first rows)
                        later (rest rows)
                        anchor-close (:c (last (filter #(<= (:t %) anchor-ms) candles)))
                        expected-later (filter #(and (> (:t %) anchor-ms) (<= (:t %) end-ms))
                                               candles)]
                    (and (seq rows)
                         (some #(> (:t %) end-ms) candles)
                         (== 0 anchor-value)
                         (<= anchor-ms end-ms)
                         (every? #(<= (first %) end-ms) rows)
                         (= (mapv :t expected-later) (mapv first later))
                         (every? true?
                                 (map (fn [{:keys [c]} [_ value]]
                                        (< (js/Math.abs (- value (* 100 (- (/ c anchor-close) 1))))
                                           1e-6))
                                      expected-later
                                      later))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
