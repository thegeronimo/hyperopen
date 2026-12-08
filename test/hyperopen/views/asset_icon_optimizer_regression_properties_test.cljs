(ns hyperopen.views.asset-icon-optimizer-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model.frontier :as frontier]
            [hyperopen.portfolio.optimizer.application.view-model.rebalance :as rebalance]
            [hyperopen.portfolio.optimizer.application.view-model.results :as results]
            [hyperopen.portfolio.optimizer.ids :as ids]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.asset-icon :as asset-icon]
            [hyperopen.views.portfolio.optimize.frontier-callout :as frontier-callout]
            [hyperopen.views.portfolio.optimize.frontier-overlay-markers :as overlay-markers]))

(def ^:private base-url
  "https://app.hyperliquid.xyz/coins/")

(def ^:private upper-gen
  (gen/elements (vec "ABCDEFGHIJLMNOPQRSTUVWXYZ")))

(def ^:private digit-gen
  (gen/elements (vec "0123456789")))

(def ^:private alpha-base-gen
  (gen/fmap #(apply str %) (gen/vector upper-gen 2 6)))

(def ^:private alnum-base-gen
  (gen/fmap (fn [[letters digits]] (str (apply str letters) (apply str digits)))
            (gen/tuple (gen/vector upper-gen 1 4)
                       (gen/vector digit-gen 1 3))))

(def ^:private dex-gen
  (gen/elements ["xyz" "hyna" "flx" "vntl" "cash" "km" "abcd" "dex"]))

(def ^:private unprefixed-dex-gen
  (gen/elements ["xyz" "hyna" "flx" "vntl" "cash" "abcd" "dex"]))

(def ^:private indexed-coin-gen
  (gen/fmap #(str "@" %) gen/nat))

(defn- passes?
  [result]
  (is (true? (:pass? result)) (pr-str (:shrunk result))))

(def ^:private prefix-gen
  (gen/fmap #(str/join ":" %)
            (gen/vector (gen/elements ["hl" "hip3" "perp" "spot"]) 0 3)))

(defn- with-prefixes
  [prefixes core]
  (if (seq prefixes)
    (str prefixes ":" core)
    core))

(def ^:private core-coin-gen
  (gen/one-of [(gen/fmap (fn [[dex base]] (str dex ":" base))
                         (gen/tuple dex-gen alpha-base-gen))
               alpha-base-gen
               (gen/fmap (fn [[base quote-sym]] (str base "/" quote-sym))
                         (gen/tuple alpha-base-gen alpha-base-gen))]))

(deftest instrument-prefixes-never-change-the-icon-key-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [prefixes prefix-gen
                   core core-coin-gen]
      (let [bare (asset-icon/market-icon-key {:coin core})
            prefixed-key (asset-icon/market-icon-key
                          {:coin (with-prefixes prefixes core)})
            url (asset-icon/market-icon-url {:coin (with-prefixes prefixes core)})]
        (and (some? bare)
             (= bare prefixed-key)
             (not (re-find #"^(hl|hip3|perp|spot):" prefixed-key))
             (not (str/includes? url (str base-url "hl:")))))))))

(defn- dex-url
  [dex base]
  (str base-url dex ":" base ".svg"))

(deftest bare-dex-instrument-point-keeps-its-dex-in-the-icon-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [dex unprefixed-dex-gen
                   base alnum-base-gen]
      (let [market (frontier/point-market {:instrument-id (str dex ":" base)
                                           :label base})]
        (= (dex-url dex base) (asset-icon/market-icon-url market)))))))

(def ^:private non-spot-point-id-gen
  (gen/fmap (fn [[shape dex base]]
              (case shape
                :perp-usdc (str "perp:" base "-USDC")
                :perp-dex (str "perp:" dex ":" base)
                :bare-dex (str dex ":" base)
                :usdc (str base "-USDC")))
            (gen/tuple (gen/elements [:perp-usdc :perp-dex :bare-dex :usdc])
                       unprefixed-dex-gen
                       alnum-base-gen)))

(deftest non-spot-point-market-symbol-is-its-base-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [instrument-id non-spot-point-id-gen
                   label (gen/one-of [(gen/return nil) alnum-base-gen])]
      (let [market (frontier/point-market (cond-> {:instrument-id instrument-id}
                                            label (assoc :label label)))]
        (and (not= :spot (:market-type market))
             (some? (:base market))
             (= (:base market) (:symbol market))))))))

(deftest rebalance-row-without-draft-keeps-bare-dex-in-the-icon-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [dex unprefixed-dex-gen
                   base alnum-base-gen]
      (let [instrument-id (str dex ":" base)
            model (rebalance/target-exposure-table-model
                   {:instrument-ids [instrument-id]
                    :target-weights [0.4]
                    :current-weights [0.1]})
            row (first (filter #(= instrument-id (:instrument-id %)) (:rows model)))]
        (= (dex-url dex base) (asset-icon/market-icon-url (:market row))))))))

(defn- blended-callout-with-allocation
  [instrument-id label]
  (frontier-callout/callout
   {:bounds {:width 560 :height 340}
    :data-role "portfolio-optimizer-frontier-callout-target"
    :label "Target"
    :variant :blended
    :point {:x 120 :y 70}
    :rows (frontier-callout/point-rows {:expected-return 0.146
                                        :volatility 0.12
                                        :sharpe 0.84})
    :allocations {:rows [{:label label
                          :instrument-id instrument-id
                          :weight 0.54
                          :value "54.0%"}]}}))

(deftest blended-callout-allocation-icon-keeps-bare-dex-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [dex unprefixed-dex-gen
                   base alnum-base-gen]
      (let [callout (blended-callout-with-allocation (str dex ":" base) base)
            symbol-node (hiccup/find-by-data-role
                         callout
                         "portfolio-optimizer-frontier-callout-allocation-symbol-0")]
        (= (dex-url dex base) (get-in symbol-node [1 :href])))))))

(def ^:private overlay-instrument-id-gen
  (gen/fmap (fn [[prefixes dex base]]
              (with-prefixes prefixes (str dex ":" base)))
            (gen/tuple prefix-gen unprefixed-dex-gen alnum-base-gen)))

(defn- nodes-with-tag
  [node tag]
  (hiccup/find-all-nodes node #(= tag (first %))))

(deftest overlay-asset-icon-is-clipped-to-a-valid-local-circle-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [instrument-id overlay-instrument-id-gen
                   mode (gen/elements [:standalone :contribution])
                   x (gen/choose 20 400)
                   y (gen/choose 20 300)]
      (let [node (overlay-markers/marker
                  {:overlay-mode mode
                   :render-callout? false
                   :bounds {:width 560 :height 340}
                   :x-domain [0 1]
                   :y-domain [0 1]
                   :point-position (fn [_ _ _] {:x x :y y})
                   :point {:instrument-id instrument-id
                           :label "Asset"
                           :target-weight 0.3
                           :expected-return 0.1
                           :volatility 0.2}})
            image (first (nodes-with-tag node :image))
            clip-paths (nodes-with-tag node :clipPath)
            clip-ids (set (map #(get-in % [1 :id]) clip-paths))
            image-attrs (second image)
            [_ referenced-id] (re-matches #"url\(#(.+)\)" (str (:clip-path image-attrs)))
            clip-path (first (filter #(= referenced-id (get-in % [1 :id])) clip-paths))
            clip-circle (first (nodes-with-tag clip-path :circle))
            half (/ (:width image-attrs) 2)]
        (and (some? image)
             (some? referenced-id)
             (re-matches #"[A-Za-z0-9_-]+" referenced-id)
             (contains? clip-ids referenced-id)
             (= (+ (:x image-attrs) half) (get-in clip-circle [1 :cx]))
             (= (+ (:y image-attrs) half) (get-in clip-circle [1 :cy]))
             (= half (get-in clip-circle [1 :r]))
             (str/ends-with? (str (:preserveAspectRatio image-attrs)) "slice")))))))

(deftest dex-markets-key-by-dex-and-base-whatever-the-coin-spelling-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [dex dex-gen
                   base alnum-base-gen
                   coin-shape (gen/elements [:none :base :base-usdc :dex-base])
                   market-type (gen/elements [nil :perp])]
      (let [coin (case coin-shape
                   :none nil
                   :base base
                   :base-usdc (str base "-USDC")
                   :dex-base (str dex ":" base))
            market (cond-> {:dex dex :base base :symbol (str base "-USDC")}
                     coin (assoc :coin coin)
                     market-type (assoc :market-type market-type))]
        (and (= (str dex ":" base) (asset-icon/market-icon-key market))
             (= (dex-url dex base) (asset-icon/market-icon-url market))))))))

(deftest explicit-perp-market-type-never-treats-indexed-coin-as-spot-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [coin indexed-coin-gen
                   base alnum-base-gen
                   dex (gen/one-of [(gen/return nil) dex-gen])]
      (let [market (cond-> {:coin coin :base base :market-type :perp}
                     dex (assoc :dex dex))
            icon-key (asset-icon/market-icon-key market)]
        (and (= (if dex (str dex ":" base) base) icon-key)
             (not (str/ends-with? icon-key "_spot"))))))))

(def ^:private draft-instrument-gen
  (gen/fmap (fn [[dex base hip3? id-prefix coin]]
              {:dex dex
               :base base
               :hip3? hip3?
               :instrument-id (str id-prefix base "-USDC")
               :key (str "hl:hip3:" dex ":" base)
               :optimizer-history/instrument-id (str "hl:" dex ":" base)
               :market-type :perp
               :coin (or coin (str base "-USDC"))
               :symbol (str base "-USDC")})
            (gen/tuple dex-gen alnum-base-gen gen/boolean
                       (gen/elements ["perp:" "" "hl:perp:"])
                       (gen/one-of [(gen/return nil) indexed-coin-gen]))))

(defn- carries-draft-identity?
  [draft market]
  (and (= (:dex draft) (:dex market))
       (= (:coin draft) (:coin market))
       (= (:symbol draft) (:symbol market))
       (= (:base draft) (:base market))
       (= :perp (:market-type market))
       (= (:hip3? draft) (:hip3? market))))

(def ^:private draft-and-alias-id-gen
  (gen/bind draft-instrument-gen
            (fn [draft]
              (gen/fmap (fn [alias-id] [draft alias-id])
                        (gen/elements (ids/instrument-id-candidates draft))))))

(defn- expected-dex-url
  [{:keys [dex base]}]
  (dex-url dex base))

(deftest rebalance-rows-carry-matched-draft-metadata-and-canonical-key-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [[draft row-id] draft-and-alias-id-gen]
      (let [model (rebalance/target-exposure-table-model
                   {:instrument-ids [row-id]
                    :target-weights [0.4]
                    :current-weights [0.1]}
                   {:draft {:universe [draft]}})
            row (first (filter #(= row-id (:instrument-id %)) (:rows model)))
            market (:market row)]
        (and (= (:instrument-id draft) (:key market))
             (carries-draft-identity? draft market)
             (= (expected-dex-url draft) (asset-icon/market-icon-url market))))))))

(deftest frontier-point-market-uses-overlay-icon-market-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [draft draft-instrument-gen]
      (let [point {:instrument-id (:instrument-id draft)
                   :label (:symbol draft)
                   :icon-market (select-keys draft [:instrument-id :market-type :coin
                                                    :symbol :base :dex :hip3?])}
            market (frontier/point-market point)]
        (and (carries-draft-identity? draft market)
             (= (expected-dex-url draft) (asset-icon/market-icon-url market))))))))

(deftest results-overlay-points-gain-icon-market-from-any-draft-id-candidate-property-test
  (passes?
   (tc/quick-check
    150
    (prop/for-all [[draft overlay-id] draft-and-alias-id-gen]
      (let [result {:instrument-ids [overlay-id]
                    :frontier-overlays {:standalone [{:instrument-id overlay-id
                                                      :volatility 0.2
                                                      :expected-return 0.1}]}}
            enriched (results/enrich-result-labels result {:universe [draft]})
            point (first (get-in enriched [:frontier-overlays :standalone]))
            market (frontier/point-market point)]
        (and (= (:dex draft) (get-in point [:icon-market :dex]))
             (= :perp (get-in point [:icon-market :market-type]))
             (= (:hip3? draft) (get-in point [:icon-market :hip3?]))
             (carries-draft-identity? draft market)
             (= (expected-dex-url draft) (asset-icon/market-icon-url market))))))))
