(ns hyperopen.portfolio.optimizer.contracts.migrations-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.contracts.migrations :as migrations]))

(def ^:private owner-address
  "0x1111111111111111111111111111111111111111")

(def ^:private dex-gen
  (gen/one-of [(gen/elements ["xyz" "flx" "vntl" "km" "dex-a"])
               (gen/fmap #(apply str %)
                         (gen/vector (gen/elements (seq "abcdefghjk")) 1 4))]))

(def ^:private bare-coin-gen
  (gen/one-of [(gen/elements ["ORCL" "AAPL" "BTC" "SOL" "XYZ100" "GOLD"])
               (gen/fmap #(apply str %)
                         (gen/vector (gen/elements (seq "ABCDEFGH0123")) 1 5))]))

(def ^:private family-gen
  (gen/elements ["perp" "spot"]))

(defn- reference-canonical
  [id]
  (if (string? id)
    (let [[_ family dex rest*] (re-matches #"^(perp|spot):([^:]+):([^:]+:.*)$" id)]
      (if (and family (str/starts-with? rest* (str dex ":")))
        (str family ":" dex ":" (subs rest* (inc (count dex))))
        id))
    id))

(defn- doubled-dex-id?
  [id]
  (not= id (reference-canonical id)))

(def ^:private dex-scoped-id-gen
  (gen/let [family family-gen
            dex dex-gen
            coin bare-coin-gen
            doubled? gen/boolean]
    {:canonical (str family ":" dex ":" coin)
     :stored (if doubled?
               (str family ":" dex ":" dex ":" coin)
               (str family ":" dex ":" coin))}))

(def ^:private plain-id-gen
  (gen/let [coin bare-coin-gen
            shape (gen/elements [:perp :spot-pair :hip3 :vault])]
    (let [id (case shape
               :perp (str "perp:" coin)
               :spot-pair (str "spot:" coin "/USDC")
               :hip3 (str "hl:hip3:xyz:" coin)
               :vault (str "vault:0x" (str/lower-case coin)))]
      {:canonical id :stored id})))

(def ^:private id-case-gen
  (gen/frequency [[3 dex-scoped-id-gen]
                  [1 plain-id-gen]]))

(deftest canonical-doubled-dex-id-collapses-exactly-one-repeated-dex-segment-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [canonical stored]} id-case-gen]
                  (let [once (migrations/canonical-doubled-dex-id stored)]
                    (and (= canonical once)
                         (= canonical (migrations/canonical-doubled-dex-id canonical))
                         (= once (migrations/canonical-doubled-dex-id once))
                         (not (doubled-dex-id? once))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private constraint-id-vector-keys
  [:allowlist :blocklist :held-locks :held-position-locks])

(def ^:private constraint-id-map-keys
  [:asset-overrides :per-asset-overrides :perp-leverage :per-perp-leverage-caps])

(def ^:private twin-gen
  (gen/let [family family-gen
            dex dex-gen
            coin bare-coin-gen]
    {:canonical (str family ":" dex ":" coin)
     :doubled (str family ":" dex ":" dex ":" coin)}))

(def ^:private twin-pairs-gen
  (gen/vector twin-gen 1 2))

(defn- twin-ids-in-random-order-gen
  [twins]
  (gen/fmap (fn [canonical-first-flags]
              (mapcat (fn [{:keys [canonical doubled]} canonical-first?]
                        (if canonical-first? [canonical doubled] [doubled canonical]))
                      twins
                      canonical-first-flags))
            (gen/vector gen/boolean (count twins))))

(def ^:private id-vector-gen
  (gen/let [cases (gen/vector id-case-gen 0 4)
            twins twin-pairs-gen
            twin-ids (twin-ids-in-random-order-gen twins)
            ids (gen/shuffle (concat (map :stored cases) twin-ids))]
    (vec ids)))

(defn- distinct-by-canonical
  [ids]
  (:out (reduce (fn [{:keys [seen out] :as acc} id]
                  (let [canonical (reference-canonical id)]
                    (if (contains? seen canonical)
                      acc
                      {:seen (conj seen canonical) :out (conj out id)})))
                {:seen #{} :out []}
                ids)))

(defn- id-keyed-map-gen
  [value-for]
  (gen/let [cases (gen/vector id-case-gen 0 3)
            twins twin-pairs-gen
            canonical-first-flags (gen/vector gen/boolean 2)]
    (let [singles (distinct-by-canonical (map :stored cases))
          single-canonicals (set (map reference-canonical singles))
          fresh-twins (->> twins
                           (remove #(contains? single-canonicals (:canonical %)))
                           (reduce (fn [acc twin]
                                     (if (some #(= (:canonical twin) (:canonical %)) acc)
                                       acc
                                       (conj acc twin)))
                                   []))
          twin-keys (mapcat (fn [{:keys [canonical doubled]} canonical-first?]
                              (if canonical-first? [canonical doubled] [doubled canonical]))
                            fresh-twins
                            canonical-first-flags)
          ks (concat singles twin-keys)]
      (reduce (fn [m [k n]] (assoc m k (value-for n)))
              {}
              (map vector ks (range))))))

(def ^:private draft-gen
  (gen/let [universe-cases (gen/vector id-case-gen 0 5)
            universe-twins twin-pairs-gen
            universe-twin-ids (twin-ids-in-random-order-gen universe-twins)
            universe-ids (gen/shuffle (concat (map :stored universe-cases) universe-twin-ids))
            history-assumptions (id-keyed-map-gen (fn [n] {:behavior :conservative :tag n}))
            id-vectors (gen/vector id-vector-gen (count constraint-id-vector-keys))
            id-maps (gen/vector (id-keyed-map-gen (fn [n] {:max-weight 0.5 :tag n}))
                                (count constraint-id-map-keys))]
    {:universe (mapv (fn [tag stored]
                       {:instrument-id stored
                        :tag tag
                        :market-type :perp
                        :shortable? true})
                     (range)
                     universe-ids)
     :history-assumptions history-assumptions
     :constraints (merge {:long-only? false}
                         (zipmap constraint-id-vector-keys id-vectors)
                         (zipmap constraint-id-map-keys id-maps))}))

(defn- first-tag-per-canonical-id
  [universe]
  (:tags (reduce (fn [{:keys [seen] :as acc} {:keys [instrument-id tag]}]
                   (let [id (reference-canonical instrument-id)]
                     (if (contains? seen id)
                       acc
                       (-> acc
                           (update :seen conj id)
                           (update :tags conj tag)))))
                 {:seen #{} :tags []}
                 universe)))

(defn- canonical-entry-per-id
  [by-id]
  (reduce (fn [acc [id entry]]
            (let [canonical (reference-canonical id)]
              (if (contains? by-id canonical)
                (assoc acc canonical (get by-id canonical))
                (assoc acc canonical entry))))
          {}
          (seq by-id)))

(defn- canonical-surfaces-match?
  [draft migrated]
  (and (= (vec (distinct (map (comp reference-canonical :instrument-id) (:universe draft))))
          (mapv :instrument-id (:universe migrated)))
       (= (first-tag-per-canonical-id (:universe draft))
          (mapv :tag (:universe migrated)))
       (= (canonical-entry-per-id (:history-assumptions draft))
          (:history-assumptions migrated))
       (every? (fn [k]
                 (= (vec (distinct (map reference-canonical (get-in draft [:constraints k]))))
                    (get-in migrated [:constraints k])))
               constraint-id-vector-keys)
       (every? (fn [k]
                 (= (canonical-entry-per-id (get-in draft [:constraints k]))
                    (get-in migrated [:constraints k])))
               constraint-id-map-keys)))

(defn- every-migrated-id
  [migrated]
  (concat (map :instrument-id (:universe migrated))
          (keys (:history-assumptions migrated))
          (mapcat #(get-in migrated [:constraints %]) constraint-id-vector-keys)
          (mapcat #(keys (get-in migrated [:constraints %])) constraint-id-map-keys)))

(deftest migrate-draft-leaves-no-doubled-dex-id-on-any-id-surface-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [draft draft-gen]
                  (let [migrated (migrations/migrate-draft draft)]
                    (and (canonical-surfaces-match? draft migrated)
                         (not-any? doubled-dex-id? (every-migrated-id migrated))
                         (= migrated (migrations/migrate-draft migrated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private positions-gen
  (gen/let [dexes (gen/fmap (comp vec distinct) (gen/vector dex-gen 1 4))
            coins (gen/vector bare-coin-gen (count dexes))
            prefixed (gen/vector gen/boolean (count dexes))
            sizes (gen/vector (gen/choose 1 500) (count dexes))]
    (mapv (fn [dex coin prefixed? size]
            {:dex dex
             :bare-coin coin
             :feed-coin (if prefixed? (str dex ":" coin) coin)
             :size size})
          dexes coins prefixed sizes)))

(defn- snapshot-state
  [positions]
  {:wallet {:address owner-address}
   :router {:path "/portfolio"}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "100000"}
                                   :assetPositions []}}
   :perp-dex-clearinghouse
   (into {}
         (map (fn [{:keys [dex feed-coin size]}]
                [dex {:assetPositions [{:position {:coin feed-coin
                                                   :szi (str size)
                                                   :positionValue (str (* 10 size))
                                                   :markPx "10"}}]}]))
         positions)
   :spot {:clearinghouse-state {:balances []}}
   :asset-selector {:market-by-key {}}})

(deftest snapshot-perp-ids-carry-the-dex-prefix-exactly-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [positions positions-gen]
                  (let [snapshot (current-portfolio/current-portfolio-snapshot
                                  (snapshot-state positions))
                        ids (set (map :instrument-id (:exposures snapshot)))]
                    (and (= (set (map (fn [{:keys [dex bare-coin]}]
                                        (str "perp:" dex ":" bare-coin))
                                      positions))
                            ids)
                         (not-any? doubled-dex-id? ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
