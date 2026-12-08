(ns hyperopen.portfolio.optimizer.application.history-loader.api-v2.sparse-lane-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2 :as api-v2]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2.sparse-lane :as sparse-lane]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model :as view-model]
            [hyperopen.portfolio.optimizer.application.view-model.setup :as setup-vm]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe-vm]
            [hyperopen.portfolio.optimizer.defaults :as defaults]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.domain.returns :as returns]))

(def ^:private day-ms (* 24 60 60 1000))

(def ^:private hour-ms (* 60 60 1000))

(def ^:private d0 (.getTime (js/Date. "2024-08-01T00:00:00.000Z")))

(defn- day [n] (+ d0 (* n day-ms)))

(defn- vault-address [idx] (str "0x" (apply str (repeat 40 (str idx)))))

(defn- vault-instrument
  [idx]
  (let [address (vault-address idx)]
    {:instrument-id (str "vault:" address)
     :market-type :vault
     :coin (str "vault:" address)
     :vault-address address
     :optimizer-history/instrument-id (str "hl:vault:" address)}))

(defn- perp-instrument
  [coin]
  {:instrument-id (str "perp:" coin)
   :market-type :perp
   :coin coin
   :optimizer-history/instrument-id (str "hl:perp:" coin)})

(defn- close-at [idx] (+ 100 (* 0.5 (mod idx 5))))

(defn- api-series
  ([backend-id times-ms]
   (api-series backend-id times-ms "available"))
  ([backend-id times-ms funding-status]
   {:instrument_id backend-id
    :lineage_kind "native"
    :series_kind "market_price"
    :points (vec (map-indexed (fn [idx time-ms]
                                {:time_ms time-ms
                                 :close (close-at idx)
                                 :return (when (pos? idx) 0.001)})
                              times-ms))
    :funding (cond-> {:status funding-status}
               (= "available" funding-status) (assoc :annualized_carry 0))
    :warnings []}))

(defn- vault-details
  [times-ms]
  {:portfolio
   {:all-time
    {:accountValueHistory (vec (map-indexed (fn [idx t] [t (* 1000 (close-at idx))]) times-ms))
     :pnlHistory (vec (map-indexed (fn [idx t] [t (* 1000 (- (close-at idx) 100))]) times-ms))}}})

(defn- lane-instrument
  [{:keys [kind via-legacy?]}]
  (if (= kind :perp)
    (perp-instrument "SPRS")
    (cond-> (vault-instrument 0)
      via-legacy? (dissoc :optimizer-history/instrument-id))))

(defn- history-bundle
  [universe series-by-backend-id calendar aligned-returns-by-backend-id]
  (api-v2/normalize-history-bundle
   {:universe universe}
   {:contract_version "optimizer-history-api-v2"
    :status "ok"
    :common_calendar calendar
    :return_calendar (vec (rest calendar))
    :aligned_returns_by_instrument aligned-returns-by-backend-id
    :series_by_instrument series-by-backend-id
    :warnings []}))

(defn- dense-series
  [coins times]
  (into {}
        (map (fn [coin]
               [(str "hl:perp:" coin) (api-series (str "hl:perp:" coin) times)]))
        coins))

(defn- dense-universe-inputs
  [{:keys [dense-days young-days lane aligned-returns?]}]
  (let [dense-coins ["BTC" "ETH"]
        dense-times (mapv day (range dense-days))
        lane-instrument* (when lane (lane-instrument lane))
        lane-backend-id (:optimizer-history/instrument-id lane-instrument*)
        universe (vec (concat (map perp-instrument dense-coins)
                              (when (seq young-days) [(perp-instrument "YNG")])
                              (when lane-instrument* [lane-instrument*])))
        series (cond-> (dense-series dense-coins dense-times)
                 (seq young-days)
                 (assoc "hl:perp:YNG" (api-series "hl:perp:YNG" (mapv day young-days)))

                 (and lane (not (:via-legacy? lane)))
                 (assoc lane-backend-id (api-series lane-backend-id (:times lane) (:funding lane))))
        aligned (if aligned-returns?
                  (into {}
                        (map (fn [coin]
                               [(str "hl:perp:" coin)
                                {:instrument_id (str "hl:perp:" coin)
                                 :returns (vec (repeat (dec dense-days) 0.001))}]))
                        dense-coins)
                  {})]
    {:universe universe
     :api-v2-history (history-bundle universe series dense-times aligned)
     :vault-details-by-address (when (:via-legacy? lane)
                                 {(vault-address 0) (vault-details (:times lane))})
     :min-observations 2}))

(defn- align
  [scenario]
  (api-v2/align-api-v2-history-inputs (dense-universe-inputs scenario)))

(def ^:private align-without-lane (memoize align))

(defn- vault-times
  [{:keys [samples gap-days start-day offset-ms]}]
  (mapv #(+ (day (+ start-day (* % gap-days))) offset-ms) (range samples)))

(def ^:private lane-sampling-gen
  (gen/let [samples (gen/choose 30 60)
            gap-days (gen/choose 4 20)
            start-day (gen/choose 0 30)
            midnight? gen/boolean
            offset-ms (gen/choose 1 (dec day-ms))]
    {:samples samples
     :gap-days gap-days
     :start-day start-day
     :offset-ms (if midnight? 0 offset-ms)}))

(def ^:private lane-member-gen
  (gen/let [sampling lane-sampling-gen
            kind (gen/elements [:vault :perp])
            funding (gen/elements ["available" "missing"])
            via-legacy? gen/boolean]
    {:kind kind
     :times (vault-times sampling)
     :funding funding
     :via-legacy? (and (= kind :vault) via-legacy?)}))

(def ^:private dense-with-lane-member-gen
  (gen/let [dense-days (gen/choose 30 100)
            young? gen/boolean
            young-length (gen/choose 2 10)
            aligned-returns? gen/boolean
            lane lane-member-gen]
    {:dense-days dense-days
     :young-days (when young?
                   (vec (range (+ dense-days 5) (+ dense-days 5 young-length))))
     :aligned-returns? aligned-returns?
     :lane lane}))

(defn- ids-of [instruments] (set (map :instrument-id instruments)))

(defn- expected-lane-funding-status
  [{:keys [kind funding]}]
  (cond
    (= "available" funding) :available
    (= :perp kind) :missing
    :else :not-applicable))

(defn- has-warning?
  [warnings code instrument-id]
  (boolean (some #(and (= code (:code %)) (= instrument-id (:instrument-id %))) warnings)))

(def ^:private lane-disclosure-codes
  #{:sparse-native-history :optimizer-history-api-legacy-fallback})

(defn- lane-disclosures-read-as-notes?
  [universe warnings via-legacy?]
  (let [groups (filterv #(contains? lane-disclosure-codes (:code %))
                        (setup-vm/group-readiness-warnings
                         {:request {:requested-universe universe}
                          :warnings warnings}))
        codes (set (map :code groups))]
    (and (contains? codes :sparse-native-history)
         (= (boolean via-legacy?) (contains? codes :optimizer-history-api-legacy-fallback))
         (every? #(= :info (:severity %)) groups))))

(def ^:private dense-only-keys
  [:calendar :return-calendar :return-intervals :history-window :alignment-source
   :price-series-by-instrument :return-series-by-instrument])

(deftest lane-member-joins-universe-without-touching-dense-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [lane dense-days] :as scenario} dense-with-lane-member-gen]
                  (let [lane-id (:instrument-id (lane-instrument lane))
                        universe (:universe (dense-universe-inputs scenario))
                        with-lane (align scenario)
                        without-lane (align-without-lane (dissoc scenario :lane))
                        warnings (:warnings with-lane)]
                    (and (= (mapv day (range dense-days)) (:calendar without-lane))
                         (= (select-keys without-lane dense-only-keys)
                            (select-keys with-lane dense-only-keys))
                         (= (conj (ids-of (:eligible-instruments without-lane)) lane-id)
                            (ids-of (:eligible-instruments with-lane)))
                         (not (contains? (ids-of (:excluded-instruments with-lane)) lane-id))
                         (= [lane-id] (:off-calendar-instrument-ids with-lane))
                         (true? (get-in with-lane [:cadence-by-instrument lane-id :off-calendar?]))
                         (contains? (set (:instrument-ids
                                          (returns/estimate-expected-returns {:history with-lane})))
                                    lane-id)
                         (or (:via-legacy? lane)
                             (= (expected-lane-funding-status lane)
                                (get-in with-lane [:funding-by-instrument lane-id :status])))
                         (= (and (= :perp (:kind lane)) (= "missing" (:funding lane)))
                            (has-warning? warnings :funding-history-missing lane-id))
                         (lane-disclosures-read-as-notes? universe warnings (:via-legacy? lane))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private candidate-gen
  (gen/let [kind (gen/elements [:uniform :dense-daily])
            samples (gen/choose 20 60)
            gap-hours (gen/choose 61 480)
            offset-ms (gen/choose 0 (dec day-ms))
            aligned? gen/boolean]
    {:kind kind
     :samples samples
     :gap-ms (if (= kind :dense-daily) day-ms (* gap-hours hour-ms))
     :offset-ms offset-ms
     :aligned? aligned?}))

(defn- candidate-points
  [{:keys [samples gap-ms offset-ms]}]
  (mapv (fn [idx]
          {:time-ms (+ d0 offset-ms (* idx gap-ms))
           :close (+ 100 (* 0.5 (mod idx 3)))
           :return (when (pos? idx) 0.001)})
        (range samples)))

(defn- lane-eligible-by-construction?
  [{:keys [kind samples gap-ms aligned?]}]
  (and (= kind :uniform)
       (not aligned?)
       (>= samples 30)
       (>= (* (dec samples) gap-ms) (* 90 day-ms))))

(deftest off-calendar-ids-are-exactly-the-unaligned-long-sparse-candidates-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector candidate-gen 1 6)]
                  (let [ids (mapv #(str "vault:c" %) (range (count specs)))
                        candidates (mapv (fn [id spec]
                                           {:instrument-id id :series {:points (candidate-points spec)}})
                                         ids specs)
                        aligned-ids (set (keep-indexed #(when (:aligned? %2) (nth ids %1)) specs))
                        expected (set (keep-indexed #(when (lane-eligible-by-construction? %2) (nth ids %1))
                                                    specs))]
                    (= expected
                       (sparse-lane/off-calendar-ids candidates #(contains? aligned-ids %))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest series-under-observation-or-span-floor-never-qualifies-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [samples (gen/choose 2 60)
                               span-hours (gen/choose 1 (dec (* 90 24)))
                               short-samples (gen/choose 2 29)
                               gap-hours (gen/choose 61 480)]
                  (and (nil? (sparse-lane/lane-cadence
                              (candidate-points {:samples samples
                                                 :gap-ms (js/Math.floor (/ (* span-hours hour-ms) (dec samples)))
                                                 :offset-ms 0})))
                       (nil? (sparse-lane/lane-cadence
                              (candidate-points {:samples short-samples
                                                 :gap-ms (* gap-hours hour-ms)
                                                 :offset-ms 0}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest off-calendar-members-never-anchor-a-proxy-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [flags (gen/vector (gen/tuple gen/boolean gen/boolean) 1 8)]
                  (let [ids (mapv #(str "asset:" %) (range (count flags)))
                        pick (fn [pred] (keep-indexed #(when (pred %2) (nth ids %1)) flags))]
                    (= (set (pick (fn [[assumed? off?]] (and (not assumed?) (not off?)))))
                       (request-builder/usable-proxy-id-set
                        (mapv (fn [id] {:instrument-id id}) ids)
                        (into {} (map (fn [id] [id {:behavior :conservative}])) (pick first))
                        (vec (pick second)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sparse-member-gen
  (gen/let [interval-count (gen/choose 0 400)
            sparse? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            off-calendar? gen/boolean]
    {:interval-count interval-count :sparse? sparse? :off-calendar? off-calendar?}))

(defn- encoded-upper-bounds
  [members]
  (let [ids (mapv #(str "asset:" %) (range (count members)))]
    (:upper-bounds
     (constraints/encode-constraints
      {:universe (mapv (fn [id] {:instrument-id id}) ids)
       :history {:cadence-by-instrument
                 (zipmap ids (map (fn [{:keys [interval-count sparse? off-calendar?]}]
                                    (cond-> {:kind :sparse :sparse? sparse? :interval-count interval-count}
                                      off-calendar? (assoc :off-calendar? true)))
                                  members))}
       :constraints {:long-only? false :max-asset-weight 1}}))))

(deftest off-calendar-sparse-member-is-always-capped-in-encoded-constraints-property-test
  (let [cap constraints/unknown-sparse-history-max-weight
        result (tc/quick-check
                150
                (prop/for-all [members (gen/vector sparse-member-gen 1 6)]
                  (let [bounds (encoded-upper-bounds members)
                        on-calendar-bounds (encoded-upper-bounds (mapv #(assoc % :off-calendar? false) members))]
                    (every? true?
                            (map (fn [{:keys [interval-count sparse? off-calendar?]} bound on-calendar-bound]
                                   (cond
                                     (not sparse?) (= 1 bound on-calendar-bound)
                                     (not off-calendar?) (= on-calendar-bound bound)
                                     (>= interval-count 60) (and (= 1 on-calendar-bound) (= cap bound))
                                     :else (and (= on-calendar-bound bound) (<= bound cap))))
                                 members bounds on-calendar-bounds)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- all-lane-history-data
  [samplings]
  (let [universe (mapv vault-instrument (range (count samplings)))
        series (into {}
                     (map (fn [instrument sampling]
                            (let [backend-id (:optimizer-history/instrument-id instrument)]
                              [backend-id (api-series backend-id (vault-times sampling))]))
                          universe samplings))]
    {:universe universe
     :history-data {:api-v2-history (history-bundle universe series [] {})}}))

(deftest all-lane-universe-freshness-reads-its-own-latest-sample-property-test
  (let [align-history #'request-builder/align-history
        result (tc/quick-check
                100
                (prop/for-all [samplings (gen/vector lane-sampling-gen 1 3)
                               stale-after-days (gen/choose 1 10)
                               age-hours (gen/choose 0 480)]
                  (let [{:keys [universe history-data]} (all-lane-history-data samplings)
                        latest-ms (apply max (mapcat vault-times samplings))
                        stale-after-ms (* stale-after-days day-ms)
                        age-ms (* age-hours hour-ms)
                        aligned (align-history {:universe universe
                                                :history-data history-data
                                                :as-of-ms (+ latest-ms age-ms)
                                                :stale-after-ms stale-after-ms})
                        freshness (:freshness aligned)]
                    (and (empty? (:calendar aligned))
                         (= latest-ms (:latest-common-ms freshness))
                         (= age-ms (:age-ms freshness))
                         (= (> age-ms stale-after-ms) (:stale? freshness))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private thin-id "perp:THIN")

(defn- proxied-thin-draft
  [universe proxy-ids]
  (-> (defaults/default-draft)
      (assoc :id "draft-lane-proxy"
             :universe universe
             :objective {:kind :minimum-variance}
             :history-assumptions {thin-id {:behavior :proxy
                                            :expected-return 0.0
                                            :volatility 0.8
                                            :max-weight 0.05
                                            :proxy {:instrument-ids proxy-ids
                                                    :relationship-strength :high
                                                    :prior-weights nil}}})))

(defn- lane-proxy-request
  [{:keys [dense-days sampling proxy-picks]}]
  (let [vault (vault-instrument 0)
        vault-id (:instrument-id vault)
        candidates ["perp:BTC" "perp:ETH" vault-id]
        proxy-ids (vec (keep-indexed #(when %2 (nth candidates %1)) proxy-picks))
        dense-times (mapv day (range dense-days))
        universe [(perp-instrument "BTC") (perp-instrument "ETH") vault (perp-instrument "THIN")]
        series (assoc (dense-series ["BTC" "ETH"] dense-times)
                      (:optimizer-history/instrument-id vault)
                      (api-series (:optimizer-history/instrument-id vault) (vault-times sampling))
                      "hl:perp:THIN"
                      (api-series "hl:perp:THIN" (subvec dense-times (- dense-days 10))))
        draft (proxied-thin-draft universe proxy-ids)]
    {:universe universe
     :draft draft
     :lane-anchored? (contains? (set proxy-ids) vault-id)
     :vault-id vault-id
     :request (request-builder/build-engine-request
               {:draft draft
                :history-data {:api-v2-history (history-bundle universe series dense-times {})}
                :market-cap-by-coin {}
                :as-of-ms (day dense-days)})}))

(def ^:private lane-proxy-scenario-gen
  (gen/let [dense-days (gen/choose 20 40)
            sampling lane-sampling-gen
            proxy-picks (gen/such-that #(some true? %) (gen/vector gen/boolean 3))]
    {:dense-days dense-days :sampling sampling :proxy-picks proxy-picks}))

(deftest off-calendar-member-never-anchors-a-proxy-in-engine-readiness-or-cards-property-test
  (let [readiness-warnings #'setup-readiness/assumption-readiness-warnings
        result (tc/quick-check
                100
                (prop/for-all [scenario lane-proxy-scenario-gen]
                  (let [{:keys [universe draft request lane-anchored? vault-id]} (lane-proxy-request scenario)
                        warnings (readiness-warnings universe request draft)
                        thin-warning (some #(when (= thin-id (:instrument-id %)) %) warnings)
                        cards (:cards (view-model/history-assumption-cards
                                       {} draft
                                       {:request request :blocking-warnings warnings}
                                       {:status :succeeded :request-signature {:universe universe}}))
                        thin-card (some #(when (= thin-id (:instrument-id %)) %) cards)]
                    (and (contains? (set (:off-calendar-instrument-ids (:history request))) vault-id)
                         (= (not lane-anchored?) (contains? (ids-of (:universe request)) thin-id))
                         (= lane-anchored? (= :proxy-history (:missing thin-warning)))
                         (= (when lane-anchored? [vault-id]) (seq (:proxy-instrument-ids thin-warning)))
                         (some? thin-card)
                         (= (not lane-anchored?) (:engine-applied? thin-card))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private readiness-asset-gen
  (gen/let [kind (gen/elements [:lane-vault :thin :dense :on-calendar-sparse])
            observations (gen/choose 2 59)
            elapsed-days (gen/choose 90 900)]
    {:kind kind :observations observations :elapsed-days elapsed-days}))

(deftest off-calendar-vault-is-sparse-not-short-and-never-needs-a-proxy-property-test
  (let [short-warnings #'setup-readiness/short-history-assumption-warnings
        result (tc/quick-check
                150
                (prop/for-all [assets (gen/vector readiness-asset-gen 1 6)]
                  (let [assets (vec (cons {:kind :dense :observations 400 :elapsed-days 400} assets))
                        ids (mapv #(str "asset:" %) (range (count assets)))
                        by-id (zipmap ids assets)
                        lane? #(= :lane-vault (:kind (by-id %)))
                        universe (mapv (fn [id] {:instrument-id id :market-type :vault}) ids)
                        history {:raw-price-series-by-instrument
                                 (into {} (map (fn [id] [id (vec (repeat (:observations (by-id id)) {}))])) ids)
                                 :off-calendar-instrument-ids (filterv lane? ids)
                                 :cadence-by-instrument
                                 (into {} (map (fn [id]
                                                 [id {:sparse? (contains? #{:lane-vault :on-calendar-sparse} (:kind (by-id id)))
                                                      :off-calendar? (lane? id)
                                                      :elapsed-days (:elapsed-days (by-id id))}]))
                                       ids)}
                        readiness {:request {:history history}}
                        thin? #(< (:observations (by-id %)) 30)
                        expected-required (set (filter #(and (thin? %) (not (lane? %))) ids))]
                    (and (= expected-required (universe-vm/assumption-required-ids {} readiness universe))
                         (= expected-required
                            (set (map :instrument-id (short-warnings universe {:history history} {} {}))))
                         (every? (fn [id]
                                   (= (if (lane? id) :sparse :short)
                                      (universe-vm/history-adequacy :aligned {} readiness (nth universe (.indexOf ids id)))))
                                 (rest ids))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

