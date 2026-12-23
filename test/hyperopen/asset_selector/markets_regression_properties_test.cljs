(ns hyperopen.asset-selector.markets-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.views.account-equity.pricing :as pricing]))

(def ^:private upper-letter-gen
  (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ")))

(def ^:private symbol-gen
  (gen/fmap #(apply str %) (gen/vector upper-letter-gen 3 6)))

(defn- distinct-symbols-gen
  [lo hi]
  (gen/fmap vec (gen/set symbol-gen {:min-elements lo :max-elements hi})))

(defn- spot-market
  [id base quote-token]
  {:key (str "spot:" id)
   :coin id
   :symbol (str base "/" quote-token)
   :base base
   :quote quote-token
   :market-type :spot})

(defn- perp-market
  [coin]
  {:key (str "perp:" coin)
   :coin coin
   :symbol (str coin "-USDC")
   :base coin
   :market-type :perp})

(defn- index-by-key
  [market-list]
  (into {} (map (juxt :key identity)) market-list))

(defn- run-property
  [n property]
  (let [result (tc/quick-check n property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private token-ref-style-gen
  (gen/elements [:int :string :token-id]))

(def ^:private spot-universe-scenario-gen
  (gen/bind
   (distinct-symbols-gen 2 6)
   (fn [names]
     (let [last-idx (dec (count names))
           ref-gen (gen/tuple (gen/choose 0 last-idx)
                              (gen/choose 0 last-idx)
                              token-ref-style-gen
                              token-ref-style-gen
                              (gen/elements [:at :slash])
                              symbol-gen
                              symbol-gen)]
       (gen/fmap (fn [[refs ctx-count]]
                   {:names names
                    :refs refs
                    :ctx-count (min ctx-count (count refs))})
                 (gen/tuple (gen/vector ref-gen 1 6)
                            (gen/choose 0 6)))))))

(defn- token-ref
  [style idx]
  (case style
    :int idx
    :string (str idx)
    :token-id (str "0xtoken" idx)))

(defn- spot-meta-for
  [{:keys [names refs]}]
  {:tokens (vec (map-indexed (fn [idx token-name]
                               {:index idx
                                :name token-name
                                :tokenId (str "0xtoken" idx)
                                :szDecimals 2})
                             names))
   :universe (vec (map-indexed
                   (fn [i [b q b-style q-style name-style left right]]
                     {:name (if (= :at name-style)
                              (str "@" (+ 100 i))
                              (str left "/" right))
                      :index i
                      :tokens [(token-ref b-style b) (token-ref q-style q)]})
                   refs))})

(deftest spot-markets-resolve-symbol-base-and-quote-from-token-indices-property-test
  (run-property
   150
   (prop/for-all [{:keys [names refs ctx-count] :as scenario} spot-universe-scenario-gen]
     (let [spot-meta (spot-meta-for scenario)
           ctxs (vec (repeat ctx-count {:markPx "1.5"}))
           built (markets/build-spot-markets spot-meta ctxs)
           expected (->> (map vector (:universe spot-meta) refs)
                         (filter (fn [[entry _]] (< (:index entry) ctx-count))))]
       (and (= (count expected) (count built))
            (every?
             (fn [[market [entry [b q]]]]
               (let [base (nth names b)
                     quote-token (nth names q)]
                 (and (= base (:base market))
                      (= quote-token (:quote market))
                      (= (str base "/" quote-token) (:symbol market))
                      (= (:name entry) (:coin market))
                      (= (str "spot:" (:name entry)) (:key market)))))
             (map vector built expected)))))))

(def ^:private catalog-gen
  (gen/bind
   (distinct-symbols-gen 1 6)
   (fn [perp-symbols]
     (gen/bind
      (distinct-symbols-gen 0 4)
      (fn [pair-bases]
        (gen/fmap
         (fn [spot-ids]
           (let [ids (vec (sort spot-ids))]
             {:perp-symbols perp-symbols
              :pairs (mapv #(str % "/USDC") pair-bases)
              :spot-ids (mapv #(str "@" %) ids)
              :numeric-ids (mapv str ids)}))
         (gen/set (gen/choose 0 400) {:max-elements 4})))))))

(defn- catalog-markets
  [{:keys [perp-symbols pairs spot-ids]}]
  (concat (map perp-market perp-symbols)
          (map #(spot-market % (first (str/split % #"/")) "USDC") pairs)
          (map #(spot-market % "TKN" "USDC") spot-ids)))

(deftest coin-to-market-key-and-resolution-roundtrip-for-every-market-property-test
  (run-property
   150
   (prop/for-all [catalog catalog-gen]
     (let [market-list (catalog-markets catalog)
           market-by-key (index-by-key market-list)]
       (every?
        (fn [market]
          (and (= (:key market) (markets/coin->market-key (:coin market)))
               (= market (markets/resolve-market-by-coin market-by-key (:coin market)))
               (let [candidates (markets/candidate-market-keys (:coin market))]
                 (and (= candidates (markets/candidate-market-keys (:coin market)))
                      (= candidates (vec (distinct candidates)))
                      (= (:key market) (first candidates))))))
        market-list)))))

(def ^:private non-numeric-coin-gen
  (gen/one-of
   [(gen/fmap (fn [s] {:coin s :primary :perp}) symbol-gen)
    (gen/fmap (fn [[a b]] {:coin (str a "/" b) :primary :spot}) (gen/tuple symbol-gen symbol-gen))
    (gen/fmap (fn [n] {:coin (str "@" n) :primary :spot}) (gen/choose 0 999))]))

(defn- other-type-market
  [{:keys [coin primary]}]
  (if (= :perp primary)
    {:key (str "spot:" coin) :coin coin :symbol "q1/q2" :base "q1" :quote "q2" :market-type :spot}
    {:key (str "perp:" coin) :coin coin :symbol (str coin "-USDC") :market-type :perp}))

(deftest coins-fall-back-to-the-other-market-type-key-property-test
  (run-property
   150
   (prop/for-all [{:keys [coin primary] :as scenario} non-numeric-coin-gen
                  {:keys [perp-symbols]} catalog-gen]
     (let [spot-key (str "spot:" coin)
           perp-key (str "perp:" coin)
           expected (if (= :perp primary) [perp-key spot-key] [spot-key perp-key])
           fallback-market (other-type-market scenario)
           market-by-key (index-by-key (cons fallback-market
                                             (map perp-market (remove #{coin} perp-symbols))))]
       (and (= expected (markets/candidate-market-keys coin))
            (= fallback-market (markets/resolve-market-by-coin market-by-key coin)))))))

(deftest numeric-legacy-spot-id-resolves-to-at-id-market-ahead-of-perp-property-test
  (run-property
   150
   (prop/for-all [{:keys [spot-ids numeric-ids] :as catalog} catalog-gen
                  perp-also? gen/boolean]
     (let [shadow-perps (when perp-also?
                          (map perp-market numeric-ids))
           market-by-key (index-by-key (concat (catalog-markets catalog) shadow-perps))]
       (every?
        (fn [[spot-id numeric-id]]
          (let [candidates (markets/candidate-market-keys numeric-id)]
            (and (= (str "spot:" spot-id) (first candidates))
                 (= (get market-by-key (str "spot:" spot-id))
                    (markets/resolve-market-by-coin market-by-key numeric-id))
                 (= candidates (vec (distinct candidates))))))
        (map vector spot-ids numeric-ids))))))

(def ^:private quote-pool
  ["USDC" "USDT" "USDH" "USDE" "EURC"])

(def ^:private bare-token-scenario-gen
  (gen/bind
   (distinct-symbols-gen 1 4)
   (fn [bases]
     (gen/fmap
      (fn [quote-sets]
        {:bases bases
         :quote-sets quote-sets})
      (gen/vector (gen/fmap vec (gen/set (gen/elements quote-pool)
                                         {:min-elements 1 :max-elements 4}))
                  (count bases))))))

(defn- pair-markets-for
  [{:keys [bases quote-sets]}]
  (for [[base quotes] (map vector bases quote-sets)
        q quotes]
    (spot-market (str base "/" q) base q)))

(defn- expected-quote
  [quotes]
  (if (some #{"USDC"} quotes)
    "USDC"
    (first (sort quotes))))

(deftest bare-token-resolves-to-usdc-else-smallest-quote-spot-pair-property-test
  (run-property
   150
   (prop/for-all [scenario bare-token-scenario-gen
                  lower? gen/boolean
                  seed gen/nat]
     (let [market-list (pair-markets-for scenario)
           rotation (if (seq market-list) (mod seed (count market-list)) 0)
           market-by-key (index-by-key (concat (drop rotation market-list)
                                               (take rotation market-list)))]
       (every?
        (fn [[base quotes]]
          (let [coin (if lower? (str/lower-case base) base)
                result (markets/resolve-market-by-coin market-by-key coin)]
            (and (= :spot (:market-type result))
                 (= base (:base result))
                 (= (expected-quote quotes) (:quote result))
                 (nil? (markets/resolve-market-by-coin market-by-key (str "hyna:" base)))
                 (nil? (markets/resolve-market-by-coin market-by-key (str base "/ZZZ")))
                 (nil? (markets/resolve-market-by-coin market-by-key "@9999"))
                 (nil? (markets/resolve-market-by-coin market-by-key "9999")))))
        (map vector (:bases scenario) (:quote-sets scenario)))))))

(def ^:private non-scalar-coin-gen
  (gen/one-of
   [(gen/map gen/keyword symbol-gen {:min-elements 1 :max-elements 3})
    (gen/vector symbol-gen 0 3)
    (gen/fmap set (gen/vector symbol-gen 1 3))
    (gen/return (js-obj))
    (gen/return (fn [] nil))]))

(defn- stringified-coin-markets
  [coin]
  (let [text (str coin)]
    (index-by-key
     [{:key text :coin text :market-type :perp}
      {:key (str "perp:" text) :coin text :market-type :perp}
      {:key (str "spot:" text) :coin text :market-type :spot}])))

(deftest non-scalar-coins-never-resolve-even-when-their-string-form-is-a-key-property-test
  (run-property
   150
   (prop/for-all [coin non-scalar-coin-gen]
     (let [market-by-key (stringified-coin-markets coin)]
       (and (nil? (markets/resolve-market-by-coin market-by-key coin))
            (nil? (pricing/perp-market-for-coin market-by-key coin)))))))

(deftest scalar-coins-resolve-like-their-string-form-property-test
  (run-property
   150
   (prop/for-all [{:keys [perp-symbols]} catalog-gen
                  number (gen/choose 0 999)
                  pick gen/nat]
     (let [market-by-key (index-by-key (concat (map perp-market perp-symbols)
                                               [(spot-market (str "@" number) "TKN" "USDC")]))
           symbol-text (nth perp-symbols (mod pick (count perp-symbols)))]
       (and (some? (markets/resolve-market-by-coin market-by-key number))
            (= (markets/resolve-market-by-coin market-by-key (str number))
               (markets/resolve-market-by-coin market-by-key number))
            (= (markets/resolve-market-by-coin market-by-key (str ":" symbol-text))
               (markets/resolve-market-by-coin market-by-key (keyword symbol-text))))))))

(def ^:private collision-catalog-gen
  (gen/bind
   (distinct-symbols-gen 1 5)
   (fn [tokens]
     (gen/fmap
      (fn [[perp-flags quote-sets]]
        {:perp-tokens (vec (keep (fn [[t f]] (when f t)) (map vector tokens perp-flags)))
         :spot-quotes (vec (map vector tokens quote-sets))})
      (gen/tuple (gen/vector gen/boolean (count tokens))
                 (gen/vector (gen/fmap vec (gen/set (gen/elements ["USDC" "USDH"])
                                                    {:min-elements 1}))
                             (count tokens)))))))

(defn- collision-markets
  [{:keys [perp-tokens spot-quotes]}]
  (let [spot-list (->> spot-quotes
                       (mapcat (fn [[token quotes]] (map (fn [q] [token q]) quotes)))
                       (map-indexed (fn [i [token q]]
                                      (spot-market (str "@" (+ 200 i)) token q))))]
    (concat (map perp-market perp-tokens) spot-list)))

(def ^:private coin-noise-gen
  (gen/elements ["" "@1" "@999" "12" "dex:TOKEN" "A/B" "ZZZZZZZ" nil]))

(deftest spot-resolution-never-returns-a-perp-and-prefers-the-spot-base-property-test
  (run-property
   200
   (prop/for-all [{:keys [spot-quotes] :as catalog} collision-catalog-gen
                  noise coin-noise-gen]
     (let [market-by-key (index-by-key (collision-markets catalog))
           base-index (markets/spot-market-base-index market-by-key)
           coins (concat (map first spot-quotes)
                         (map #(str "@" %) (range 200 206))
                         [noise])]
       (and
        (every?
         (fn [coin]
           (let [result (markets/resolve-spot-market-by-coin market-by-key coin)]
             (or (nil? result) (= :spot (:market-type result)))))
         coins)
        (every?
         (fn [[token quotes]]
           (let [result (markets/resolve-spot-market-by-coin market-by-key token)]
             (and (= :spot (:market-type result))
                  (= token (:base result))
                  (= (expected-quote quotes) (:quote result))
                  (= result (markets/resolve-spot-market-by-coin
                             market-by-key token base-index)))))
         spot-quotes)
        (every?
         (fn [market]
           (= market (markets/resolve-spot-market-by-coin market-by-key (:coin market))))
         (filter #(= :spot (:market-type %)) (vals market-by-key))))))))

(defn- best-spot-market-by-scan
  "The rule in plain words: of the token's pairs, USDC-quoted first, then by
   quote and key."
  [market-by-key token]
  (->> (vals market-by-key)
       (filter #(and (= :spot (:market-type %)) (= token (:base %))))
       (sort-by (juxt #(not= "USDC" (:quote %)) :quote :key))
       first))

(deftest spot-token-lookup-always-answers-from-the-catalog-it-is-given-property-test
  (run-property
   200
   (prop/for-all [{:keys [spot-quotes] :as catalog} collision-catalog-gen
                  dropped gen/nat]
     (let [before (index-by-key (collision-markets catalog))
           tokens (map first spot-quotes)
           spot-keys (vec (keep (fn [[k m]] (when (= :spot (:market-type m)) k)) before))
           delisted (nth spot-keys (mod dropped (count spot-keys)))
           after (dissoc before delisted)
           repriced (reduce #(assoc-in %1 [%2 :mark] 7) before spot-keys)
           matches-scan? (fn [market-by-key]
                           (every? #(= (best-spot-market-by-scan market-by-key %)
                                       (markets/resolve-spot-market-by-coin market-by-key %))
                                   tokens))]
       (and (every? matches-scan? [before after repriced before after])
            (every? #(= 7 (:mark (markets/resolve-spot-market-by-coin repriced %))) tokens))))))

(deftest bare-spot-token-market-only-answers-for-names-no-key-claims-property-test
  (run-property
   200
   (prop/for-all [{:keys [perp-tokens spot-quotes] :as catalog} collision-catalog-gen
                  absent symbol-gen]
     (let [market-by-key (index-by-key (collision-markets catalog))
           spot-markets (filter #(= :spot (:market-type %)) (vals market-by-key))
           known (set (map first spot-quotes))]
       (and
        (every?
         (fn [[token quotes]]
           (let [result (markets/bare-spot-token-market market-by-key token)]
             (if (some #{token} perp-tokens)
               (nil? result)
               (and (= :spot (:market-type result))
                    (= token (:base result))
                    (= (expected-quote quotes) (:quote result))
                    (some? (markets/resolve-market-by-coin market-by-key (:coin result)))))))
         spot-quotes)
        (every? #(nil? (markets/bare-spot-token-market market-by-key (:coin %)))
                spot-markets)
        (or (contains? known absent)
            (nil? (markets/bare-spot-token-market market-by-key absent)))
        (nil? (markets/bare-spot-token-market {} absent))
        (nil? (markets/bare-spot-token-market
               (index-by-key (map perp-market perp-tokens)) absent)))))))
