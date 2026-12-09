(ns hyperopen.portfolio.optimizer.domain.live-defect-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.contracts.migrations :as migrations]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as policy]
            [hyperopen.portfolio.optimizer.domain.return-plausibility :as plausibility]))

(def ^:private clean-return-gen
  (gen/fmap #(/ % 1000) (gen/choose -200 200)))

(def ^:private corrupt-close-gen
  (gen/let [before (gen/vector clean-return-gen 1 6)
            after (gen/vector clean-return-gen 1 6)
            factor (gen/elements [0.0001 0.001 0.01 100 1000 40000])]
    {:returns (vec (concat before [(dec factor) (dec (/ 1 factor))] after))
     :corrupt-index (count before)}))

(deftest both-returns-touching-a-corrupt-close-are-condemned-in-either-direction-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [{:keys [returns corrupt-index]} corrupt-close-gen]
                  (let [condemned (plausibility/contaminated-return-indices returns)]
                    (and (contains? condemned corrupt-index)
                         (contains? condemned (inc corrupt-index))
                         (every? #(<= (dec corrupt-index) % (+ 2 corrupt-index)) condemned)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest plausible-return-series-condemn-nothing-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [returns (gen/vector clean-return-gen 0 20)]
                  (empty? (plausibility/contaminated-return-indices returns))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private name-gen
  (gen/fmap #(apply str %) (gen/vector (gen/elements (seq "abcXYZ")) 1 4)))

(def ^:private doubled-id-gen
  (gen/let [kind (gen/elements ["perp" "spot"])
            dex name-gen
            coin name-gen
            repeats (gen/choose 1 4)]
    {:canonical (str kind ":" dex ":" coin (when (= dex coin) "-1"))
     :id (str kind ":" (apply str (repeat repeats (str dex ":"))) coin (when (= dex coin) "-1"))}))

(deftest repeated-dex-prefixes-collapse-to-one-fixed-point-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [{:keys [canonical id]} doubled-id-gen]
                  (let [once (migrations/canonical-doubled-dex-id id)]
                    (and (= canonical once)
                         (= once (migrations/canonical-doubled-dex-id once))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest the-canonical-history-assumption-wins-whatever-the-key-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex name-gen
                               coin (gen/fmap #(str % "-1") name-gen)
                               doubled-first? gen/boolean]
                  (let [canonical (str "perp:" dex ":" coin)
                        doubled (str "perp:" dex ":" dex ":" coin)
                        entries (cond-> [[doubled :doubled] [canonical :canonical]]
                                  (not doubled-first?) reverse)
                        migrated (migrations/migrate-draft
                                  {:history-assumptions (apply array-map (mapcat identity entries))})]
                    (= {canonical :canonical} (:history-assumptions migrated)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private drag-gen
  (gen/let [level (gen/choose 0 policy/max-zoom-level)
            pct (gen/fmap #(/ % 100) (gen/choose 0 100))
            gross-band (gen/fmap #(/ % 100) (gen/choose 0 50))
            fx (gen/fmap #(/ % 200) (gen/choose 0 200))
            fy (gen/fmap #(/ % 200) (gen/choose 0 200))]
    {:level level :pct pct :gross-band gross-band :fx fx :fy fy}))

(deftest a-drag-anywhere-on-the-pad-never-re-fits-the-axis-property-test
  (let [result (tc/quick-check
                500
                (prop/for-all [{:keys [level pct gross-band fx fy]} drag-gen]
                  (let [{:keys [gross-max net-extent]} (nth policy/axis-levels level)
                        targets (policy/point->targets
                                 {:client-x (* fx 400) :client-y (* fy 300)
                                  :bounds {:left 0 :top 0 :width 400 :height 300}
                                  :buttons 1
                                  :gross-axis-max gross-max :net-axis-extent net-extent
                                  :gross-band gross-band :net-band-pct pct})
                        fit (policy/fit-level (assoc targets :gross-band gross-band :net-band-pct pct))]
                    (and (some? fit)
                         (<= fit level)
                         (<= (js/Math.abs (:net-target targets)) (:gross-target targets))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest a-gross-only-pad-still-drags-gross-across-its-whole-axis-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [level pct fy]} drag-gen]
                  (let [{:keys [gross-max]} (nth policy/axis-levels level)
                        targets (policy/point->targets
                                 {:client-x 200 :client-y (* fy 300)
                                  :bounds {:left 0 :top 0 :width 400 :height 300}
                                  :buttons 1
                                  :gross-axis-max gross-max :net-axis-extent 0
                                  :gross-band 0 :net-band-pct pct})]
                    (and (zero? (:net-target targets))
                         (< (js/Math.abs (- (:gross-target targets) (* gross-max (- 1 fy)))) 0.026)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
