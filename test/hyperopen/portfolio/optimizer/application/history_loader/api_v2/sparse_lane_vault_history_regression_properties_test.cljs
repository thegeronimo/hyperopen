(ns hyperopen.portfolio.optimizer.application.history-loader.api-v2.sparse-lane-vault-history-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.default-assumptions :as default-assumption-actions]
            [hyperopen.portfolio.optimizer.application.default-assumptions :as default-assumptions]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2 :as api-v2]
            [hyperopen.portfolio.optimizer.application.history-loader.normalization :as normalization]
            [hyperopen.portfolio.optimizer.application.view-model :as view-model]
            [hyperopen.portfolio.optimizer.application.view-model.setup-history-assumption-queue :as queue-vm]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private day-ms (* 24 60 60 1000))

(def ^:private hour-ms (* 60 60 1000))

(def ^:private d0 (.getTime (js/Date. "2024-08-01T00:00:00.000Z")))

(def ^:private now-ms (.getTime (js/Date. "2026-10-16T00:00:00.000Z")))

(defn- day [n] (+ d0 (* n day-ms)))

(defn- vault-address [idx] (str "0x" (apply str (repeat 40 (str idx)))))

(defn- vault-instrument
  [idx]
  (let [address (vault-address idx)]
    {:instrument-id (str "vault:" address)
     :market-type :vault
     :coin (str "vault:" address)
     :vault-address address}))

(defn- backend-vault-id [idx] (str "hl:vault:" (vault-address idx)))

(defn- api-series
  [backend-id times-ms]
  {:instrument_id backend-id
   :lineage_kind "native"
   :series_kind "market_price"
   :points (vec (map-indexed (fn [idx time-ms]
                               {:time_ms time-ms
                                :close (+ 100 (* 0.5 (mod idx 5)))
                                :return (when (pos? idx) 0.001)})
                             times-ms))
   :funding {:status "available" :annualized_carry 0}
   :warnings []})

(defn- vault-times
  [{:keys [samples gap-days start-day offset-ms]}]
  (mapv #(+ (day (+ start-day (* % gap-days))) offset-ms) (range samples)))

(def ^:private lane-vault-gen
  (gen/let [samples (gen/choose 30 60)
            gap-days (gen/choose 4 20)
            start-day (gen/choose 0 30)
            midnight? gen/boolean
            offset-ms (gen/choose 1 (dec day-ms))]
    {:samples samples
     :gap-days gap-days
     :start-day start-day
     :offset-ms (if midnight? 0 offset-ms)}))

(defn- ids-of [instruments] (set (map :instrument-id instruments)))

(defn- align-vaults-only
  [vault-times-by-idx]
  (let [vault-idxs (sort (keys vault-times-by-idx))
        universe (mapv #(assoc (vault-instrument %) :optimizer-history/instrument-id (backend-vault-id %))
                       vault-idxs)
        normalized (api-v2/normalize-history-bundle
                    {:universe universe}
                    {:contract_version "optimizer-history-api-v2"
                     :status "ok"
                     :common_calendar []
                     :return_calendar []
                     :aligned_returns_by_instrument {}
                     :series_by_instrument
                     (into {}
                           (map (fn [idx]
                                  [(backend-vault-id idx)
                                   (api-series (backend-vault-id idx) (get vault-times-by-idx idx))]))
                           vault-idxs)
                     :warnings []})]
    [universe (api-v2/align-api-v2-history-inputs
               {:universe universe :api-v2-history normalized :min-observations 2})]))

(deftest all-sparse-vault-universe-keeps-every-vault-on-the-lane-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [vaults (gen/vector lane-vault-gen 1 4)]
                  (let [times-by-idx (into {} (map-indexed (fn [idx vault] [idx (vault-times vault)])) vaults)
                        [universe aligned] (align-vaults-only times-by-idx)
                        vault-ids (set (map :instrument-id universe))]
                    (and (= vault-ids (ids-of (:eligible-instruments aligned)))
                         (empty? (:excluded-instruments aligned))
                         (= vault-ids (set (:off-calendar-instrument-ids aligned)))
                         (= (sort (distinct (mapcat val times-by-idx)))
                            (:freshness-calendar aligned))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- summary
  ([samples gap-ms]
   (summary samples gap-ms 0.01))
  ([samples gap-ms amplitude]
   (let [times (mapv #(- now-ms (* gap-ms (- samples 1 %))) (range samples))
         values (mapv #(* 100000 (+ 1 (* 0.002 %) (* amplitude (js/Math.sin %)))) (range samples))]
     {:accountValueHistory (mapv (fn [t v] [t (str v)]) times values)
      :pnlHistory (mapv (fn [t v] [t (str (- v 100000))]) times values)})))

(def ^:private vault-portfolio-gen
  (gen/let [all-time-samples (gen/choose 20 90)
            all-time-gap-hours (gen/choose 12 400)
            month-samples (gen/choose 20 47)
            month? gen/boolean]
    (cond-> {:all-time (summary all-time-samples (* all-time-gap-hours hour-ms))}
      month? (assoc :month (summary month-samples (* 16 hour-ms))))))

(def ^:private young-vault-gen
  (gen/let [idx (gen/choose 0 9)
            samples (gen/choose 8 29)
            gap-hours (gen/choose 6 60)
            amplitude-bp (gen/choose 50 500)]
    (let [s (summary samples (* gap-hours hour-ms) (/ amplitude-bp 10000))]
      {:instrument (vault-instrument idx)
       :samples samples
       :details {:portfolio {:month s :all-time s}}})))

(def ^:private btc-instrument
  {:instrument-id "perp:BTC" :market-type :perp :coin "BTC"})

(def ^:private new-perp-instrument
  {:instrument-id "perp:NEW" :market-type :perp :coin "NEW"})

(defn- vault-details-state
  [instrument details]
  (assoc-in {} (conj contracts/history-data-path :vault-details-by-address (:vault-address instrument))
            details))

(deftest young-vault-card-recommends-its-own-measured-history-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [instrument samples details]} young-vault-gen]
                  (let [universe [btc-instrument new-perp-instrument instrument]
                        expected (default-assumptions/vault-own-history-recommendation instrument details)
                        readiness {:request {:requested-universe universe
                                             :universe universe
                                             :objective {:kind :minimum-variance}
                                             :history {:eligible-instruments universe
                                                       :raw-price-series-by-instrument
                                                       {"perp:BTC" (vec (repeat 1079 {:close 1}))
                                                        "perp:NEW" (vec (repeat 40 {:close 1}))
                                                        (:instrument-id instrument) (vec (repeat samples {:close 1}))}}}
                                   :blocking-warnings []}
                        model (view-model/history-assumption-cards
                               (vault-details-state instrument details)
                               {:universe universe :objective {:kind :minimum-variance} :history-assumptions {}}
                               readiness
                               {:status :succeeded :request-signature {:universe universe}})
                        card-for (fn [id] (some #(when (= id (:instrument-id %)) %) (:cards model)))
                        rec (:recommendation (card-for (:instrument-id instrument)))]
                    (and (some? expected)
                         (some? (card-for "perp:NEW"))
                         (nil? (:recommendation (card-for "perp:NEW")))
                         (= :conservative (:approach rec))
                         (= "Use its own history" (:approach-label rec))
                         (= (:volatility expected) (:volatility rec))
                         (= default-assumptions/own-history-max-weight (:max-weight rec))
                         (true? (:applicable? rec))
                         (= 1 (:recommended-count model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- candles
  [n]
  (mapv (fn [i] {:time i :close "100"}) (range n)))

(defn- saved-assumptions
  [effects]
  (let [[_ path-values] (some #(when (= :effects/save-many (first %)) %) effects)]
    (some (fn [[path value]] (when (= path contracts/draft-history-assumptions-path) value))
          path-values)))

(deftest bulk-apply-configures-young-vaults-from-their-own-history-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [instrument details]} young-vault-gen]
                  (let [universe [btc-instrument new-perp-instrument instrument]
                        expected (default-assumptions/vault-own-history-recommendation instrument details)
                        state (-> (vault-details-state instrument details)
                                  (assoc-in (conj contracts/history-data-path :candle-history-by-coin)
                                            {"BTC" (candles 40) "NEW" (candles 20)})
                                  (assoc-in contracts/draft-path
                                            {:universe universe
                                             :objective {:kind :minimum-variance}
                                             :history-assumptions {}
                                             :metadata {:dirty? false}})
                                  (assoc-in contracts/history-load-state-path
                                            {:status :succeeded :request-signature {:universe universe}}))
                        assumptions (saved-assumptions
                                     (default-assumption-actions/pending-recommended-apply-effects state))
                        entry (get assumptions (:instrument-id instrument))]
                    (and (some? expected)
                         (= #{(:instrument-id instrument)} (set (keys assumptions)))
                         (= :conservative (:behavior entry))
                         (= (:volatility expected) (:volatility entry))
                         (= default-assumptions/own-history-max-weight (:max-weight entry))
                         (= :vault-own-history (get-in entry [:metadata :source]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private irregular-rows-gen
  (gen/let [steps (gen/vector (gen/tuple (gen/choose 1 400) (gen/choose -40 40)) 0 30)]
    (reduce (fn [rows [dt-hours move]]
              (let [{:keys [time-ms close]} (peek rows)]
                (conj rows {:time-ms (+ time-ms (* dt-hours hour-ms))
                            :close (* close (+ 1 (/ move 1000)))})))
            [{:time-ms now-ms :close 100}]
            steps)))

(deftest own-history-volatility-is-scale-free-and-needs-five-intervals-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows irregular-rows-gen
                               scale (gen/choose 1 1000)]
                  (let [vol (default-assumptions/annualized-volatility rows)
                        scaled (default-assumptions/annualized-volatility
                                (mapv #(update % :close * scale) rows))]
                    (and (or (>= (dec (count rows)) default-assumptions/own-history-min-returns)
                             (nil? vol))
                         (if (some? vol)
                           (and (pos? vol)
                                (some? scaled)
                                (< (js/Math.abs (- vol scaled)) (* 1e-9 (max 1 vol))))
                           (nil? scaled))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-own-history-recommendation-applies-as-measured-conservative-entry-property-test
  (let [guardrails #'queue-vm/seed-guardrails-summary
        label (fn [x] (str "<" x ">"))
        result (tc/quick-check
                100
                (prop/for-all [portfolio vault-portfolio-gen
                               idx (gen/choose 0 9)
                               existing? gen/boolean]
                  (let [instrument-id (str "vault:" (vault-address idx))
                        rec (default-assumptions/vault-own-history-recommendation
                             {:instrument-id instrument-id :market-type :vault}
                             {:portfolio portfolio})
                        existing {:behavior :proxy :members []}
                        plan (default-assumptions/recommendation-plan
                              {:discovery {}
                               :assumptions (if existing? {instrument-id existing} {})
                               :universe-ids #{instrument-id}
                               :resolve-member (constantly nil)
                               :targets [{:instrument-id instrument-id :recommendation rec}]})
                        entry (get-in plan [:assumptions instrument-id])]
                    (and (nil? (default-assumptions/vault-own-history-recommendation
                                {:instrument-id "perp:BTC" :market-type :perp}
                                {:portfolio portfolio}))
                         (some? rec)
                         (pos? (:volatility rec))
                         (= default-assumptions/own-history-max-weight (:max-weight rec))
                         (str/includes? (guardrails rec label) (label (:volatility rec)))
                         (str/includes? (guardrails rec label) (label (:max-weight rec)))
                         (if existing?
                           (and (= existing entry)
                                (= [{:instrument-id instrument-id :reason :already-configured}]
                                   (:skipped plan)))
                           (and (= :conservative (:behavior entry))
                                (= (:volatility rec) (:volatility entry))
                                (= (:max-weight rec) (:max-weight entry))
                                (= :vault-own-history (get-in entry [:metadata :source]))
                                (= [{:instrument-id instrument-id :held []}] (:applied plan))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private one-year-cutoff-ms (.getTime (js/Date. "2025-10-16T00:00:00.000Z")))

(def ^:private two-year-cutoff-ms (.getTime (js/Date. "2024-10-16T00:00:00.000Z")))

(def ^:private window-edge-sampling-gen
  (gen/let [span-hours (gen/elements [(* 365 24) (* 730 24)])
            intervals (gen/elements [20 24 30 40 60 73])]
    {:samples (inc intervals) :gap-hours (/ span-hours intervals)}))

(def ^:private window-sampling-gen
  (gen/frequency
   [[4 (gen/let [samples (gen/choose 20 90)
                 gap-hours (gen/choose 12 900)]
         {:samples samples :gap-hours gap-hours})]
    [1 window-edge-sampling-gen]]))

(def ^:private window-portfolio-gen
  (gen/let [{:keys [samples gap-hours] :as sampling} window-sampling-gen
            month-samples (gen/choose 20 47)
            month? gen/boolean]
    {:sampling sampling
     :portfolio (cond-> {:all-time (summary samples (* gap-hours hour-ms))}
                  month? (assoc :month (summary month-samples (* 16 hour-ms))))}))

(defn- sample-times
  [{:keys [samples gap-hours]}]
  (mapv #(- now-ms (* gap-hours hour-ms (- samples 1 %))) (range samples)))

(defn- reaches-back-past?
  [times cutoff-ms]
  (boolean (some #(<= % cutoff-ms) times)))

(defn- clipped-times
  [times cutoff-ms]
  (if (reaches-back-past? times cutoff-ms)
    (into [cutoff-ms] (filter #(> % cutoff-ms)) times)
    times))

(defn- median-of
  [values]
  (let [sorted (vec (sort values))
        mid (quot (count sorted) 2)]
    (if (odd? (count sorted))
      (nth sorted mid)
      (/ (+ (nth sorted (dec mid)) (nth sorted mid)) 2))))

(defn- lane-ready-times?
  [times]
  (let [span-days (/ (- (peek times) (first times)) day-ms)
        gap-days (mapv (fn [[a b]] (/ (- b a) day-ms)) (partition 2 1 times))]
    (and (>= (count times) 30)
         (>= span-days 90)
         (or (> (median-of gap-days) 3)
             (< (/ (count gap-days) span-days) 0.5)))))

(defn- expected-leading-windows
  [sampling]
  (let [all-time (sample-times sampling)
        two-year (clipped-times all-time two-year-cutoff-ms)
        one-year (clipped-times all-time one-year-cutoff-ms)
        lane (cond
               (lane-ready-times? two-year) [:sparse-two-year two-year]
               (lane-ready-times? all-time) [:sparse-all-time all-time]
               :else nil)
        derived (when (and (reaches-back-past? all-time one-year-cutoff-ms)
                           (>= (count one-year) 3))
                  [:derived-one-year one-year])
        derived-leads? (or (nil? lane)
                           (and derived (lane-ready-times? one-year)))
        ordered (remove nil? (if derived-leads? [derived lane] [lane derived]))]
    (if (and (seq ordered) (apply = (map second ordered)))
      (vec (take 1 ordered))
      (vec ordered))))

(deftest vault-windows-lead-with-the-shallowest-lane-ready-clip-unless-one-year-qualifies-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [sampling portfolio]} window-portfolio-gen]
                  (let [expected (expected-leading-windows sampling)
                        candidates (mapv (juxt :source #(mapv :time-ms (:history %)))
                                         (normalization/vault-history-candidates
                                          {:portfolio portfolio}))]
                    (and (= expected (vec (take (count expected) candidates)))
                         (not-any? #{:sparse-two-year :sparse-all-time :derived-one-year}
                                   (map first (drop (count expected) candidates)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
