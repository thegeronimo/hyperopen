(ns hyperopen.portfolio.optimizer.application.current-portfolio-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.application.history-loader :as history-loader]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.contracts.migrations :as migrations]))

(def ^:private owner-address
  "0x1111111111111111111111111111111111111111")

(def ^:private lower-alnum-gen
  (gen/elements (vec "abcdefxyz0123")))

(def ^:private upper-alnum-gen
  (gen/elements (vec "ABCDORLXYZ12")))

(def ^:private dex-gen
  (gen/fmap str/join (gen/vector lower-alnum-gen 1 4)))

(def ^:private ticker-gen
  (gen/fmap str/join (gen/vector upper-alnum-gen 1 5)))

(def ^:private dex-position-gen
  (gen/hash-map :dex dex-gen
                :ticker ticker-gen
                :prefixed? gen/boolean
                :size (gen/choose 1 50)))

(defn- dex-positions-state
  [base-ticker dex-positions]
  {:wallet {:address owner-address}
   :router {:path "/portfolio"}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "100000"}
               :assetPositions [{:position {:coin base-ticker
                                            :szi "1"
                                            :markPx "10"}}]}}
   :perp-dex-clearinghouse
   (reduce (fn [acc {:keys [dex ticker prefixed? size]}]
             (update-in acc [dex :assetPositions]
                        (fnil conj [])
                        {:position {:coin (if prefixed? (str dex ":" ticker) ticker)
                                    :szi (str size)
                                    :markPx "10"}}))
           {}
           dex-positions)
   :spot {:clearinghouse-state {:balances []}}
   :asset-selector {:market-by-key {}}})

(deftest dex-position-ids-are-prefixed-with-their-dex-exactly-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [base-ticker ticker-gen
                               dex-positions (gen/vector dex-position-gen 1 5)]
                  (let [snapshot (current-portfolio/current-portfolio-snapshot
                                  (dex-positions-state base-ticker dex-positions))
                        expected-ids (into #{(str "perp:" base-ticker)}
                                           (map (fn [{:keys [dex ticker]}]
                                                  (str "perp:" dex ":" ticker)))
                                           dex-positions)]
                    (= expected-ids (set (keys (:by-instrument snapshot)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private id-spec-gen
  (gen/one-of
   [(gen/hash-map :kind (gen/return :dex-scoped)
                  :prefix (gen/elements ["perp" "spot"])
                  :dex dex-gen
                  :ticker ticker-gen
                  :doubled? gen/boolean)
    (gen/hash-map :kind (gen/return :passthrough)
                  :id (gen/one-of
                       [(gen/fmap #(str "perp:" %) ticker-gen)
                        (gen/fmap #(str "vault:0x" %) dex-gen)
                        (gen/fmap (fn [[d t]] (str "hl:" d ":" d ":" t))
                                  (gen/tuple dex-gen ticker-gen))]))]))

(defn- rendered-id
  [{:keys [kind prefix dex ticker doubled? id]}]
  (case kind
    :dex-scoped (if doubled?
                  (str prefix ":" dex ":" dex ":" ticker)
                  (str prefix ":" dex ":" ticker))
    :passthrough id))

(defn- canonical-id
  [{:keys [kind prefix dex ticker id]}]
  (case kind
    :dex-scoped (str prefix ":" dex ":" ticker)
    :passthrough id))

(deftest canonical-doubled-dex-id-collapses-only-the-doubled-segment-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spec id-spec-gen]
                  (let [canonical (migrations/canonical-doubled-dex-id (rendered-id spec))]
                    (and (= (canonical-id spec) canonical)
                         (= canonical (migrations/canonical-doubled-dex-id canonical))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private constraint-vector-keys
  [:allowlist :blocklist :held-locks :held-position-locks])

(def ^:private constraint-map-keys
  [:asset-overrides :per-asset-overrides :perp-leverage :per-perp-leverage-caps])

(def ^:private specs-gen
  (gen/vector id-spec-gen 0 5))

(def ^:private optional-specs-gen
  (gen/one-of [(gen/return nil) specs-gen]))

(def ^:private poisoned-draft-gen
  (gen/hash-map :universe specs-gen
                :history-assumptions specs-gen
                :vectors (apply gen/tuple (repeat (count constraint-vector-keys) optional-specs-gen))
                :maps (apply gen/tuple (repeat (count constraint-map-keys) optional-specs-gen))))

(defn- keyed-by-rendered-id
  [specs value-fn]
  (into {} (map-indexed (fn [idx spec] [(rendered-id spec) (value-fn idx)])) specs))

(defn- poisoned-draft
  [{:keys [universe history-assumptions vectors maps]}]
  {:schema-version 1
   :universe (mapv (fn [spec] {:instrument-id (rendered-id spec) :market-type :perp})
                   universe)
   :history-assumptions (keyed-by-rendered-id history-assumptions
                                              (fn [idx] {:behavior :conservative
                                                         :max-weight (/ (inc idx) 100)}))
   :constraints (merge
                 (into {}
                       (keep (fn [[k specs]]
                               (when specs [k (mapv rendered-id specs)])))
                       (map vector constraint-vector-keys vectors))
                 (into {}
                       (keep (fn [[k specs]]
                               (when specs [k (keyed-by-rendered-id specs inc)])))
                       (map vector constraint-map-keys maps)))})

(defn- doubled-dex-id?
  [id]
  (let [parts (str/split (str id) #":")]
    (and (<= 4 (count parts))
         (contains? #{"perp" "spot"} (first parts))
         (= (nth parts 1) (nth parts 2)))))

(defn- canonical-vector
  [specs]
  (vec (distinct (map canonical-id specs))))

(deftest migrate-draft-repairs-every-doubled-dex-id-surface-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [draft-spec poisoned-draft-gen]
                  (let [migrated (migrations/migrate-draft (poisoned-draft draft-spec))
                        constraints* (:constraints migrated)]
                    (and (= (canonical-vector (:universe draft-spec))
                            (mapv :instrument-id (:universe migrated)))
                         (= (set (map canonical-id (:history-assumptions draft-spec)))
                            (set (keys (:history-assumptions migrated))))
                         (every? (fn [[k specs]]
                                   (if specs
                                     (= (canonical-vector specs) (get constraints* k))
                                     (not (contains? constraints* k))))
                                 (map vector constraint-vector-keys (:vectors draft-spec)))
                         (every? (fn [[k specs]]
                                   (if specs
                                     (= (set (map canonical-id specs))
                                        (set (keys (get constraints* k))))
                                     (not (contains? constraints* k))))
                                 (map vector constraint-map-keys (:maps draft-spec)))
                         (not-any? doubled-dex-id?
                                   (concat (map :instrument-id (:universe migrated))
                                           (keys (:history-assumptions migrated))
                                           (mapcat #(get constraints* %) constraint-vector-keys)
                                           (mapcat #(keys (get constraints* %)) constraint-map-keys)))
                         (= migrated (migrations/migrate-draft migrated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private catalog-coins
  ["BTC" "ETH" "SOL" "HYPE"])

(defn- market-catalog
  []
  (into {}
        (map (fn [coin]
               [(str "perp:" coin) {:key (str "perp:" coin)
                                    :market-type :perp
                                    :coin coin
                                    :symbol (str coin "-USDC")
                                    :mark "25"}]))
        catalog-coins))

(def ^:private holdings-spec-gen
  (gen/hash-map :account-value (gen/choose 1000 100000)
                :positions (gen/vector (gen/tuple (gen/elements catalog-coins)
                                                  (gen/choose -20 20))
                                       1 4)
                :dex-positions (gen/vector (gen/tuple dex-gen
                                                      (gen/elements catalog-coins)
                                                      (gen/choose 1 20))
                                           0 2)
                :spot-balances (gen/vector (gen/tuple (gen/elements ["USDC" "HYPE" "PURR"])
                                                      (gen/choose 1 500))
                                           0 3)
                :mode (gen/elements [nil :classic :unified])))

(defn- holdings-state
  [{:keys [account-value positions dex-positions spot-balances mode]} market-by-key noise]
  (cond-> {:wallet {:address owner-address}
           :router {:path "/portfolio/optimize"}
           :webdata2 {:clearinghouseState
                      {:marginSummary {:accountValue (str account-value)}
                       :assetPositions (mapv (fn [[coin size]]
                                               {:position {:coin coin :szi (str size)}})
                                             positions)}}
           :perp-dex-clearinghouse (reduce (fn [acc [dex coin size]]
                                             (update-in acc [dex :assetPositions] (fnil conj [])
                                                        {:position {:coin coin
                                                                    :szi (str size)
                                                                    :markPx "4"}}))
                                           {}
                                           dex-positions)
           :spot {:clearinghouse-state {:balances (mapv (fn [[coin total]]
                                                          {:coin coin :total (str total) :hold "0"})
                                                        spot-balances)}}
           :asset-selector {:market-by-key market-by-key}
           :websocket {:tick noise}
           :orderbooks {"BTC" {:sequence noise}}}
    mode (assoc :account {:mode mode})))

(defn- fresh-snapshot
  [state]
  (#'current-portfolio/build-current-portfolio-snapshot state))

(def ^:private other-address
  "0x2222222222222222222222222222222222222222")

(def ^:private read-slice-edit-gen
  (gen/hash-map :slice (gen/elements [:mode :position :spot :dex :catalog :address])
                :index gen/nat))

(defn- usdc-total
  [balances]
  (reduce + 0 (keep (fn [{:keys [coin total]}]
                      (when (= "USDC" coin) (js/parseFloat total)))
                    balances)))

(defn- edit-one-read-slice
  [state {:keys [slice index]}]
  (case slice
    :mode (assoc-in state [:account :mode]
                    (if (= :unified (get-in state [:account :mode])) :classic :unified))
    :position (let [rows (get-in state [:webdata2 :clearinghouseState :assetPositions])
                    idx (mod index (count rows))]
                (update-in state [:webdata2 :clearinghouseState :assetPositions idx :position :szi]
                           (fn [szi] (str (+ 100 (abs (js/parseFloat szi)))))))
    :spot (update-in state [:spot :clearinghouse-state :balances]
                     (fn [balances]
                       (conj (filterv #(not= "USDC" (:coin %)) balances)
                             {:coin "USDC"
                              :total (str (inc (usdc-total balances)))
                              :hold "0"})))
    :dex (update-in state [:perp-dex-clearinghouse "qq" :assetPositions] (fnil conj [])
                    {:position {:coin "BTC" :szi "3" :markPx "4"}})
    :catalog (update-in state [:asset-selector :market-by-key]
                        (fn [market-by-key]
                          (into {} (map (fn [[k market]] [k (assoc market :mark "31")]))
                                market-by-key)))
    :address (assoc-in state [:wallet :address] other-address)))

(deftest snapshot-is-reused-across-equal-holdings-and-never-stale-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spec holdings-spec-gen
                               edit read-slice-edit-gen
                               noise-a gen/nat
                               noise-b gen/nat]
                  (let [first-snapshot (current-portfolio/current-portfolio-snapshot
                                        (holdings-state spec (market-catalog) noise-a))
                        equal-state (holdings-state spec (market-catalog) noise-b)
                        second-snapshot (current-portfolio/current-portfolio-snapshot equal-state)
                        edited-state (edit-one-read-slice equal-state edit)
                        edited-snapshot (current-portfolio/current-portfolio-snapshot edited-state)]
                    (and (identical? first-snapshot second-snapshot)
                         (= (fresh-snapshot equal-state) second-snapshot)
                         (= (fresh-snapshot edited-state) edited-snapshot)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- bump-position-sizes
  [spec]
  (update spec :positions (fn [positions]
                            (mapv (fn [[coin size]] [coin (+ 100 (abs size))]) positions))))

(deftest rebuilding-over-the-same-catalog-never-re-resolves-a-coin-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spec holdings-spec-gen]
                  (let [market-by-key (market-catalog)
                        _ (current-portfolio/current-portfolio-snapshot
                           (holdings-state spec market-by-key 0))
                        bumped-state (holdings-state (bump-position-sizes spec) market-by-key 0)
                        original-resolve markets/resolve-market-by-coin
                        resolve-calls (atom 0)
                        rebuilt (with-redefs [markets/resolve-market-by-coin
                                              (fn [catalog coin]
                                                (swap! resolve-calls inc)
                                                (original-resolve catalog coin))]
                                  (current-portfolio/current-portfolio-snapshot bumped-state))]
                    (and (zero? @resolve-calls)
                         (= (fresh-snapshot bumped-state) rebuilt)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- candle-history
  [coins]
  (into {}
        (map-indexed (fn [idx coin]
                       [coin [{:time 1000 :close "100"}
                              {:time 2000 :close (str (+ 101 idx))}
                              {:time 3000 :close (str (+ 99 idx))}]]))
        coins))

(defn- held-row
  [coin weight]
  {:instrument-id (str "perp:" coin)
   :market-type :perp
   :coin coin
   :weight weight})

(defn- engine-request-inputs
  ([coins as-of-ms max-asset-weight]
   (engine-request-inputs coins [] as-of-ms max-asset-weight))
  ([coins held-coins as-of-ms max-asset-weight]
   {:draft {:id "draft-memo-property"
            :universe (mapv (fn [coin] {:instrument-id (str "perp:" coin)
                                        :market-type :perp
                                        :coin coin})
                            coins)
            :objective {:kind :minimum-variance}
            :constraints {:long-only? true
                          :max-asset-weight max-asset-weight}}
    :current-portfolio {:capital {:nav-usdc 1000}
                        :by-instrument (into {}
                                             (map-indexed (fn [idx coin]
                                                            [(str "perp:" coin)
                                                             (held-row coin (/ (inc idx) 10))]))
                                             held-coins)}
    :history-data (cond-> {:candle-history-by-coin (candle-history coins)
                           :funding-history-by-coin {}}
                    (seq held-coins)
                    (assoc :current-portfolio-history-data
                           {:candle-history-by-coin (candle-history held-coins)
                            :funding-history-by-coin {}}))
    :market-cap-by-coin {}
    :as-of-ms as-of-ms}))

(def ^:private memo-coins-gen
  (gen/fmap (comp vec distinct)
            (gen/vector (gen/elements ["MEMA" "MEMB" "MEMC" "MEMD"]) 1 3)))

(def ^:private held-outside-universe-coins-gen
  (gen/fmap (comp vec distinct)
            (gen/vector (gen/elements ["HELDA" "HELDB" "HELDC"]) 1 3)))

(defn- without-as-of-stamps
  [request]
  (-> request
      (dissoc :as-of-ms)
      (update :history dissoc :freshness)
      (update :current-portfolio-history dissoc :freshness)))

(defn- build-counting-align-calls
  [inputs]
  (let [original-align history-loader/align-history-inputs
        align-calls (atom 0)
        request (with-redefs [history-loader/align-history-inputs
                              (fn [align-inputs]
                                (swap! align-calls inc)
                                (original-align align-inputs))]
                  (request-builder/build-engine-request inputs))]
    [request @align-calls]))

(deftest constraint-and-as-of-edits-never-realign-history-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [coins memo-coins-gen
                               held-coins held-outside-universe-coins-gen
                               as-of-a (gen/choose 3000 900000)
                               as-of-b (gen/choose 3000 900000)
                               cap-a (gen/elements [0.5 0.8 1.0])
                               cap-b (gen/elements [0.5 0.8 1.0])]
                  (vreset! @#'request-builder/align-history-memo {})
                  (let [[first-request first-calls]
                        (build-counting-align-calls
                         (engine-request-inputs coins held-coins as-of-a cap-a))
                        [second-request second-calls]
                        (build-counting-align-calls
                         (engine-request-inputs coins held-coins as-of-b cap-b))]
                    (and (= 2 first-calls)
                         (zero? second-calls)
                         (some? (:current-portfolio-history second-request))
                         (= as-of-b (get-in second-request [:history :freshness :as-of-ms]))
                         (= (:history (without-as-of-stamps first-request))
                            (:history (without-as-of-stamps second-request)))
                         (= (:current-portfolio-history (without-as-of-stamps first-request))
                            (:current-portfolio-history (without-as-of-stamps second-request)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- readiness-state
  [coins max-asset-weight noise]
  {:portfolio
   {:optimizer
    {:draft {:id "draft-readiness-memo"
             :universe (mapv (fn [coin] {:instrument-id (str "perp:" coin)
                                         :market-type :perp
                                         :coin coin})
                             coins)
             :objective {:kind :max-sharpe}
             :return-model {:kind :historical-mean}
             :risk-model {:kind :sample-covariance}
             :constraints {:long-only? true
                           :max-asset-weight max-asset-weight}
             :metadata {:dirty? false}}
     :history-data (:history-data (engine-request-inputs coins 2500 max-asset-weight))
     :market-cap-by-coin {}
     :runtime {:as-of-ms 2500
               :stale-after-ms 60000}}}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "1000"}
               :assetPositions []}}
   :websocket {:tick noise}})

(deftest readiness-reuses-the-engine-request-across-equal-renders-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [coins memo-coins-gen
                               cap (gen/elements [0.5 0.8 1.0])
                               noise-a gen/nat
                               noise-b gen/nat]
                  (let [first-readiness (setup-readiness/build-readiness
                                         (readiness-state coins cap noise-a))
                        original-build request-builder/build-engine-request
                        build-calls (atom 0)
                        second-readiness (with-redefs [request-builder/build-engine-request
                                                       (fn [inputs]
                                                         (swap! build-calls inc)
                                                         (original-build inputs))]
                                           (setup-readiness/build-readiness
                                            (readiness-state coins cap noise-b)))]
                    (and (zero? @build-calls)
                         (= first-readiness second-readiness)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- with-wall-clock
  [now-ms f]
  (let [original-now (.-now js/Date)]
    (set! (.-now js/Date) (fn [] now-ms))
    (try
      (f)
      (finally
        (set! (.-now js/Date) original-now)))))

(deftest wall-clock-as-of-fallback-is-a-stable-five-second-bucket-property-test
  (let [current-as-of-ms #'setup-readiness/current-as-of-ms
        result (tc/quick-check
                200
                (prop/for-all [now-ms (gen/large-integer* {:min 0 :max 4000000000000})
                               offset (gen/choose 0 4999)
                               runtime-as-of (gen/large-integer* {:min 1 :max 4000000000000})]
                  (let [bucket (with-wall-clock now-ms #(current-as-of-ms {}))
                        bucket-start (with-wall-clock bucket #(current-as-of-ms {}))
                        same-bucket (with-wall-clock (+ bucket offset) #(current-as-of-ms {}))
                        explicit (with-wall-clock now-ms
                                   #(current-as-of-ms
                                     {:portfolio {:optimizer {:runtime {:as-of-ms runtime-as-of}}}}))]
                    (and (zero? (mod bucket 5000))
                         (<= bucket now-ms)
                         (< now-ms (+ bucket 5000))
                         (= bucket bucket-start same-bucket)
                         (= runtime-as-of explicit)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
