(ns hyperopen.views.account-equity.pricing-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.account-equity.pricing :as pricing]))

(defn- approx=
  [expected actual]
  (and (number? expected)
       (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (+ 1 (js/Math.abs expected))))))

(defn- both-nil-or-approx=
  [expected actual]
  (if (nil? expected)
    (nil? actual)
    (approx= expected actual)))

(def ^:private balance-rows
  {"USDC" {:total-balance 1000.0 :usdc-value 1000.0}
   "HYPE" {:total-balance 10.0 :usdc-value 400.0}})

(def ^:private usd-price
  {"USDC" 1 "HYPE" 40})

(def ^:private aggregate-fields
  {:account-value [:marginSummary :accountValue]
   :total-ntl-pos [:marginSummary :totalNtlPos]
   :total-raw-usd [:marginSummary :totalRawUsd]
   :cross-account-value [:crossMarginSummary :accountValue]
   :cross-total-ntl-pos [:crossMarginSummary :totalNtlPos]
   :cross-total-margin-used [:crossMarginSummary :totalMarginUsed]
   :maintenance-margin [:crossMaintenanceMarginUsed]})

(def ^:private cents-gen
  (gen/choose 0 100000000))

(def ^:private optional-cents-gen
  (gen/frequency [[1 (gen/return nil)]
                  [6 cents-gen]]))

(def ^:private raw-gen
  (gen/fmap (fn [values] (zipmap (keys aggregate-fields) values))
            (gen/vector optional-cents-gen (count aggregate-fields))))

(def ^:private record-gen
  (gen/hash-map :dex (gen/elements [nil "d1" "d2" "d3"])
                :quote-token (gen/elements ["USDC" "HYPE" "WOW"])
                :raw raw-gen))

(def ^:private records-gen
  (gen/vector record-gen 1 4))

(defn- cents->wire
  [cents]
  (str (/ cents 100)))

(defn- wire-record
  [{:keys [dex quote-token raw]}]
  {:dex dex
   :quote-token quote-token
   :state (reduce-kv (fn [state field cents]
                       (if (some? cents)
                         (assoc-in state (get aggregate-fields field) (cents->wire cents))
                         state))
                     {:assetPositions []}
                     raw)})

(defn- expected-total
  [records field]
  (let [contributions (keep (fn [{:keys [quote-token raw]}]
                              (let [cents (get raw field)
                                    price (get usd-price quote-token)]
                                (when (and (some? cents) (some? price))
                                  (* (/ cents 100) price))))
                            records)]
    (when (seq contributions)
      (reduce + contributions))))

(defn- aggregate
  [records]
  (pricing/aggregate-clearinghouse-usd (mapv wire-record records) balance-rows {}))

(defn- aggregate-matches-model?
  [records aggregated]
  (every? (fn [field]
            (both-nil-or-approx= (expected-total records field) (get aggregated field)))
          (keys aggregate-fields)))

(deftest aggregate-equals-per-dex-usd-sum-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [records records-gen]
                  (aggregate-matches-model? records (aggregate records))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest aggregate-ignores-record-order-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [records records-gen
                               sort-keys (gen/vector (gen/choose 0 1000) 4)]
                  (let [left (aggregate records)
                        shuffled (map second (sort-by first (map vector sort-keys records)))
                        right (aggregate shuffled)]
                    (every? (fn [field]
                              (both-nil-or-approx= (get left field) (get right field)))
                            (keys aggregate-fields)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest aggregate-is-unchanged-by-splitting-a-dex-record-in-two-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [records records-gen
                               cuts (gen/vector (gen/choose 0 100000000) 7)]
                  (let [target (first records)
                        fields (keys aggregate-fields)
                        cut-for (zipmap fields cuts)
                        head-raw (reduce (fn [raw field]
                                           (let [cents (get raw field)]
                                             (assoc raw field (when (some? cents)
                                                                (min cents (get cut-for field))))))
                                         (:raw target)
                                         fields)
                        tail-raw (reduce (fn [raw field]
                                           (let [cents (get (:raw target) field)]
                                             (assoc raw field (when (some? cents)
                                                                (- cents (get head-raw field))))))
                                         {}
                                         fields)
                        split (into [(assoc target :raw head-raw)
                                     (assoc target :raw tail-raw)]
                                    (rest records))]
                    (every? (fn [field]
                              (both-nil-or-approx= (get (aggregate records) field)
                                                   (get (aggregate split) field)))
                            fields))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest aggregate-of-a-wallet-whose-value-sits-on-named-dexes-is-nonzero-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [equity (gen/choose 1 100000000)
                               ntl (gen/choose 1 100000000)
                               maintenance (gen/choose 1 100000000)
                               dex (gen/elements ["xyz" "flx" "hna"])]
                  (let [state {:perp-dex-clearinghouse
                               {dex {:marginSummary {:accountValue (cents->wire equity)
                                                     :totalNtlPos (cents->wire ntl)}
                                     :crossMarginSummary {:accountValue (cents->wire equity)
                                                          :totalNtlPos (cents->wire ntl)
                                                          :totalMarginUsed "0.0"}
                                     :crossMaintenanceMarginUsed (cents->wire maintenance)
                                     :assetPositions []}}}
                        market-by-key {(str "perp:" dex ":AAA") {:market-type :perp
                                                                 :dex dex
                                                                 :coin (str dex ":AAA")
                                                                 :base "AAA"
                                                                 :quote "USDC"}}
                        records (pricing/clearinghouse-state-records state market-by-key)
                        aggregated (pricing/aggregate-clearinghouse-usd records balance-rows market-by-key)]
                    (and (= [dex] (mapv :dex records))
                         (approx= (/ equity 100) (:account-value aggregated))
                         (approx= (/ ntl 100) (:total-ntl-pos aggregated))
                         (approx= (/ maintenance 100) (:maintenance-margin aggregated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dex-quote
  {"d1" "USDC" "d2" "HYPE"})

(def ^:private records-state-gen
  (gen/hash-map :base (gen/elements [nil {} {:marginSummary {:accountValue "1.0"}}])
                :named (gen/fmap (fn [entries] (into {} entries))
                                 (gen/vector (gen/tuple (gen/elements ["d1" "d2"])
                                                        (gen/elements [nil {} {:marginSummary {:accountValue "2.0"}}]))
                                             0 2))))

(deftest clearinghouse-state-records-cover-every-dex-snapshot-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [base named]} records-state-gen]
                  (let [market-by-key (into {}
                                            (map (fn [[dex quote]]
                                                   [(str "perp:" dex ":AAA") {:market-type :perp
                                                                              :dex dex
                                                                              :coin (str dex ":AAA")
                                                                              :base "AAA"
                                                                              :quote quote}]))
                                            dex-quote)
                        state {:webdata2 {:clearinghouseState base}
                               :perp-dex-clearinghouse named}
                        records (pricing/clearinghouse-state-records state market-by-key)
                        expected-named (set (keep (fn [[dex snapshot]] (when (map? snapshot) dex)) named))
                        named-records (remove #(nil? (:dex %)) records)]
                    (and (= (if (map? base) 1 0) (count (filter #(nil? (:dex %)) records)))
                         (= expected-named (set (map :dex named-records)))
                         (every? #(= (get dex-quote (:dex %)) (:quote-token %)) named-records)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private panel-dex-gen
  (gen/hash-map :equity (gen/choose 1 100000000)
                :cross-equity (gen/choose 1 100000000)
                :cross-ntl (gen/choose 0 100000000)
                :margin-used (gen/choose 0 100000000)
                :maintenance (gen/choose 0 100000000)
                :pnl (gen/choose -100000 100000)))

(def ^:private panel-gen
  (gen/bind (gen/vector-distinct (gen/elements [:base "d1" "d2"]) {:min-elements 1 :max-elements 3})
            (fn [dex-ids]
              (gen/fmap (fn [dexes]
                          {:dexes (zipmap dex-ids dexes)})
                        (gen/vector panel-dex-gen (count dex-ids))))))

(def ^:private spot-cents-gen
  (gen/choose 1 100000000))

(defn- panel-clearinghouse
  [coin {:keys [equity cross-equity cross-ntl margin-used maintenance pnl raw-usd flat?]}]
  {:marginSummary {:accountValue (cents->wire equity)
                   :totalNtlPos (cents->wire cross-ntl)
                   :totalRawUsd (cents->wire (or raw-usd equity))
                   :totalMarginUsed (cents->wire margin-used)}
   :crossMarginSummary {:accountValue (cents->wire cross-equity)
                        :totalNtlPos (cents->wire cross-ntl)
                        :totalRawUsd (cents->wire cross-equity)
                        :totalMarginUsed (cents->wire margin-used)}
   :crossMaintenanceMarginUsed (cents->wire maintenance)
   :assetPositions (if flat?
                     []
                     [{:type "oneWay"
                       :position {:coin coin
                                  :unrealizedPnl (cents->wire pnl)
                                  :positionValue "0.0"
                                  :marginUsed "0.0"
                                  :leverage {:type "cross" :value 5}}}])})

(defn- dex-quote-token
  [hype-price dex]
  (if (and hype-price (= "d2" dex)) "HYPE" "USDC"))

(defn- panel-state
  [spot-cents dexes {:keys [hype-price]}]
  (let [base (get dexes :base)
        named (dissoc dexes :base)]
    (cond-> {:account {:mode :classic}
             :webdata2 (if base
                         {:clearinghouseState (panel-clearinghouse "BTC" base)}
                         {})
             :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}]
                           :universe []}
                    :clearinghouse-state {:balances [{:coin "USDC"
                                                      :token 0
                                                      :hold "0.0"
                                                      :total (cents->wire spot-cents)
                                                      :entryNtl "0"}]}}
             :asset-selector {:market-by-key
                              (cond-> (into {}
                                            (map (fn [dex]
                                                   [(str "perp:" dex ":AAA") {:market-type :perp
                                                                              :dex dex
                                                                              :coin (str dex ":AAA")
                                                                              :base "AAA"
                                                                              :quote (dex-quote-token hype-price dex)}]))
                                            ["d1" "d2"])
                                hype-price (assoc "spot:HYPE" {:market-type :spot
                                                               :coin "@107"
                                                               :base "HYPE"
                                                               :quote "USDC"
                                                               :mark hype-price}))}
             :perp-dex-clearinghouse (into {}
                                           (map (fn [[dex dex-values]]
                                                  [dex (panel-clearinghouse (str dex ":AAA") dex-values)]))
                                           named)})))

(defn- panel-metrics
  ([spot-cents dexes]
   (panel-metrics spot-cents dexes {}))
  ([spot-cents dexes opts]
   (view/reset-account-equity-metrics-cache!)
   (let [metrics (view/account-equity-metrics (panel-state spot-cents dexes opts))]
     (view/reset-account-equity-metrics-cache!)
     metrics)))

(defn- sum-cents
  [dexes k]
  (/ (reduce + 0 (map k (vals dexes))) 100))

(deftest classic-panel-reads-every-dex-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spot-cents spot-cents-gen
                               {:keys [dexes]} panel-gen]
                  (let [metrics (panel-metrics spot-cents dexes)
                        perps (sum-cents dexes :equity)
                        cross-equity (sum-cents dexes :cross-equity)
                        cross-ntl (sum-cents dexes :cross-ntl)
                        maintenance (sum-cents dexes :maintenance)]
                    (and (approx= perps (:perps-value metrics))
                         (approx= maintenance (:maintenance-margin metrics))
                         (approx= (/ maintenance cross-equity) (:cross-margin-ratio metrics))
                         (approx= (/ cross-ntl cross-equity) (:cross-account-leverage metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest classic-balance-is-account-value-minus-unrealized-pnl-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spot-cents spot-cents-gen
                               {:keys [dexes]} panel-gen]
                  (let [metrics (panel-metrics spot-cents dexes)
                        perps (sum-cents dexes :equity)
                        pnl (sum-cents dexes :pnl)]
                    (and (approx= pnl (:unrealized-pnl metrics))
                         (approx= (- perps pnl) (:base-balance metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest classic-account-value-is-spot-plus-perps-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spot-cents spot-cents-gen
                               {:keys [dexes]} panel-gen]
                  (let [metrics (panel-metrics spot-cents dexes)
                        spot (/ spot-cents 100)
                        perps (sum-cents dexes :equity)]
                    (and (approx= spot (:spot-equity metrics))
                         (approx= (+ spot perps) (:account-value-display metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private panel-with-hype-dex-gen
  (gen/bind (gen/vector-distinct (gen/elements [:base "d1"]) {:min-elements 0 :max-elements 2})
            (fn [other-ids]
              (let [dex-ids (conj other-ids "d2")]
                (gen/fmap (fn [dexes]
                            {:dexes (zipmap dex-ids dexes)})
                          (gen/vector panel-dex-gen (count dex-ids)))))))

(defn- usd-sum-cents
  [hype-price dexes k]
  (/ (reduce + 0 (map (fn [[dex values]]
                        (* (get values k)
                           (if (= "HYPE" (dex-quote-token hype-price dex)) hype-price 1)))
                      dexes))
     100))

(deftest classic-account-value-converts-named-dex-collateral-to-usd-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spot-cents spot-cents-gen
                               {:keys [dexes]} panel-with-hype-dex-gen
                               hype-price (gen/choose 2 1000)]
                  (let [metrics (panel-metrics spot-cents dexes {:hype-price hype-price})
                        spot (/ spot-cents 100)
                        perps (usd-sum-cents hype-price dexes :equity)]
                    (and (approx= perps (:perps-value metrics))
                         (approx= spot (:spot-equity metrics))
                         (approx= (+ spot perps) (:account-value-display metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest classic-flat-book-reports-zero-unrealized-pnl-whatever-the-raw-usd-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spot-cents spot-cents-gen
                               {:keys [dexes]} panel-gen
                               raw-usd-values (gen/vector cents-gen 3)]
                  (let [flat-dexes (into {}
                                         (map (fn [[dex values] raw-usd]
                                                [dex (assoc values :flat? true :raw-usd raw-usd)])
                                              dexes
                                              raw-usd-values))
                        metrics (panel-metrics spot-cents flat-dexes)
                        perps (sum-cents flat-dexes :equity)]
                    (and (approx= 0 (:unrealized-pnl metrics))
                         (approx= perps (:base-balance metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
