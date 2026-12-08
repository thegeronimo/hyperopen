(ns hyperopen.portfolio.optimizer.application.spot-token-labels-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.application.engine.payload :as payload]
            [hyperopen.portfolio.optimizer.application.spot-token-labels :as spot-token-labels]))

(def ^:private owner-address
  "0x1111111111111111111111111111111111111111")

(def ^:private token-name-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 2 6)))

(def ^:private spot-meta-case-gen
  (gen/let [token-indices (gen/vector-distinct (gen/choose 1 500) {:min-elements 2 :max-elements 6})
            names (gen/vector-distinct token-name-gen {:num-elements (count token-indices)})
            pair-numbers (gen/vector-distinct (gen/choose 1 600) {:min-elements 1 :max-elements 4})
            entry-indices (gen/vector (gen/choose 0 900) (count pair-numbers))
            base-picks (gen/vector (gen/choose 0 100) (count pair-numbers))]
    (let [tokens (mapv (fn [i n] {:index i :name n}) token-indices names)
          by-index (zipmap token-indices names)
          pairs (mapv (fn [k entry-index pick]
                        (let [base-index (nth token-indices (mod pick (count token-indices)))]
                          {:coin (str "@" k)
                           :base-index base-index
                           :base-name (get by-index base-index)
                           :entry {:name (str "@" k) :index entry-index :tokens [base-index 0]}}))
                      pair-numbers entry-indices base-picks)]
      {:spot-meta {:tokens (into [{:index 0 :name "USDC"}] tokens)
                   :universe (mapv :entry pairs)}
       :pairs pairs
       :by-index by-index
       :missing-index (inc (apply max token-indices))})))

(deftest display-fields-name-the-base-token-for-every-token-form-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [spot-meta pairs]} spot-meta-case-gen]
                  (let [resolver (spot-token-labels/resolver spot-meta)]
                    (every?
                     (fn [{:keys [coin base-index base-name]}]
                       (let [expected {:base base-name :symbol (str base-name "/USDC")}
                             results (map #(spot-token-labels/display-fields resolver coin %)
                                          [nil base-index (str base-index) (str "@" base-index)])]
                         (every? (fn [fields]
                                   (and (= expected fields)
                                        (not (str/starts-with? (:base fields) "@"))
                                        (not (str/starts-with? (:symbol fields) "@"))))
                                 results)))
                     pairs))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest display-fields-prefer-balance-token-and-return-nil-when-unnamed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [spot-meta pairs by-index missing-index]} spot-meta-case-gen
                               other-pick (gen/choose 0 100)]
                  (let [resolver (spot-token-labels/resolver spot-meta)
                        other-index (nth (sort (keys by-index)) (mod other-pick (count by-index)))
                        coin (:coin (first pairs))
                        other-name (get by-index other-index)
                        expected {:base other-name :symbol (str other-name "/USDC")}
                        token-forms [other-index
                                     (str other-index)
                                     (str "@" other-index)
                                     (str " @" other-index " ")]]
                    (and (every? #(= expected (spot-token-labels/display-fields resolver coin %))
                                 token-forms)
                         (every? #(= expected (spot-token-labels/display-fields resolver "@9999" %))
                                 token-forms)
                         (nil? (spot-token-labels/display-fields resolver "@9999" "@"))
                         (nil? (spot-token-labels/display-fields resolver "@9999" (str missing-index)))
                         (nil? (spot-token-labels/display-fields resolver "@9999" nil))
                         (nil? (spot-token-labels/display-fields resolver "@9999" missing-index))
                         (nil? (spot-token-labels/display-fields resolver "@9999" (str "@" missing-index)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private market-base-kind-gen
  (gen/elements [:missing :blank :at-reference :healthy :market-absent]))

(defn- snapshot-state
  [spot-meta {:keys [coin base-index]} kind token-mode]
  (let [market (case kind
                 :market-absent nil
                 :missing {:key (str "spot:" coin) :market-type :spot :coin coin :mark "0.5"}
                 :blank {:key (str "spot:" coin) :market-type :spot :coin coin :base "  "
                         :symbol "" :mark "0.5"}
                 :at-reference {:key (str "spot:" coin) :market-type :spot :coin coin
                                :base coin :symbol coin :mark "0.5"}
                 :healthy {:key (str "spot:" coin) :market-type :spot :coin coin
                           :base "HEALTHY" :symbol "HEALTHY/USDC" :mark "0.5"})
        balance (cond-> {:coin coin :total "10" :hold "0"}
                  (= token-mode :number) (assoc :token base-index)
                  (= token-mode :string) (assoc :token (str base-index))
                  (= token-mode :at-string) (assoc :token (str "@" base-index)))]
    {:wallet {:address owner-address}
     :router {:path "/portfolio"}
     :spot {:meta spot-meta
            :clearinghouse-state {:balances [balance]}}
     :asset-selector {:market-by-key (if market {(:key market) market} {})}}))

(defn- snapshot-for
  [{:keys [spot-meta]} pair kind token-mode]
  (current-portfolio/current-portfolio-snapshot (snapshot-state spot-meta pair kind token-mode)))

(deftest spot-exposure-base-falls-back-to-spot-meta-only-when-catalog-degraded-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [c spot-meta-case-gen
                               pick (gen/choose 0 100)
                               kind market-base-kind-gen
                               token-mode (gen/elements [:none :number :string :at-string])]
                  (let [pair (nth (:pairs c) (mod pick (count (:pairs c))))
                        snapshot (snapshot-for c pair kind token-mode)
                        exposure (get (:by-instrument snapshot) (str "spot:" (:coin pair)))]
                    (case kind
                      :market-absent
                      (and (empty? (:by-instrument snapshot))
                           (empty? (:exposures snapshot)))

                      :healthy
                      (and (= "HEALTHY" (:base exposure))
                           (= "HEALTHY/USDC" (:symbol exposure)))

                      (and (= (:base-name pair) (:base exposure))
                           (= (str (:base-name pair) "/USDC") (:symbol exposure)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-exposure-label-refreshes-when-spot-meta-arrives-after-balances-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [c spot-meta-case-gen
                               pick (gen/choose 0 100)
                               kind (gen/elements [:missing :blank :at-reference])
                               token-mode (gen/elements [:none :number :string :at-string])
                               early-meta (gen/elements [nil {} {:tokens [] :universe []}])]
                  (let [pair (nth (:pairs c) (mod pick (count (:pairs c))))
                        instrument-id (str "spot:" (:coin pair))
                        early (current-portfolio/current-portfolio-snapshot
                               (snapshot-state early-meta pair kind token-mode))
                        late (current-portfolio/current-portfolio-snapshot
                              (snapshot-state (:spot-meta c) pair kind token-mode))
                        early-base (get-in early [:by-instrument instrument-id :base])
                        late-exposure (get-in late [:by-instrument instrument-id])]
                    (and (not= (:base-name pair) early-base)
                         (= (:base-name pair) (:base late-exposure))
                         (= (str (:base-name pair) "/USDC") (:symbol late-exposure))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest held-spot-label-resolves-token-symbol-and-yields-to-selected-label-property-test
  (let [labels-by-instrument #'payload/labels-by-instrument
        result (tc/quick-check
                200
                (prop/for-all [c spot-meta-case-gen
                               selected-coins (gen/vector (gen/elements ["BTC" "ETH" "SOL"]) 1 3)
                               overlap-flags (gen/vector gen/boolean 4)
                               curated-label token-name-gen]
                  (let [held (mapv (fn [{:keys [coin base-name]}]
                                     {:instrument-id (str "spot:" coin)
                                      :market-type :spot
                                      :coin coin
                                      :base base-name
                                      :symbol (str base-name "/USDC")})
                                   (:pairs c))
                        overlapping (keep-indexed (fn [i instrument]
                                                    (when (nth overlap-flags i false) instrument))
                                                  held)
                        overlap-ids (set (map :instrument-id overlapping))
                        curated (str "SEL" curated-label)
                        selected (into (mapv (fn [coin] {:instrument-id (str "perp:" coin)
                                                         :market-type :perp
                                                         :coin coin})
                                             (distinct selected-coins))
                                       (map #(assoc % :base curated :symbol (str curated "/USDC"))
                                            overlapping))
                        request {:universe selected
                                 :requested-universe selected
                                 :current-portfolio-universe held}
                        ids (mapv :instrument-id held)
                        labels (labels-by-instrument request ids)]
                    (every? (fn [{:keys [instrument-id base]}]
                              (let [label (get labels instrument-id)]
                                (and (= (if (contains? overlap-ids instrument-id) curated base) label)
                                     (not (str/starts-with? label "@")))))
                            held))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
