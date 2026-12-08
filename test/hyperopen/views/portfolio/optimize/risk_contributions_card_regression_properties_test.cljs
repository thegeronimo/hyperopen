(ns hyperopen.views.portfolio.optimize.risk-contributions-card-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.risk-contributions-card :as card]))

(def ^:private epsilon 1e-9)

(defn- share-gen
  [lo hi]
  (gen/double* {:min lo :max hi :NaN? false :infinite? false}))

(def ^:private primary-row-gen
  (gen/let [share (share-gen -0.1 0.5)
            target (gen/one-of [(gen/return nil) (share-gen -0.1 0.5)])
            current (gen/one-of [(gen/return nil) (share-gen -0.5 1.5)])]
    (cond-> {:share share}
      (some? target) (assoc :target-share target)
      (some? current) (assoc :current-share current))))

(def ^:private rows-gen
  (gen/vector primary-row-gen 2 8))

(def ^:private target-share-gen
  (gen/one-of [(gen/return nil) (share-gen 0 0.5)]))

(defn- primary-values
  [rows target-share]
  (concat [0 (or target-share 0)]
          (keep :share rows)
          (keep :target-share rows)))

(defn- multiple-of-five-percent?
  [value]
  (let [q (/ value 0.05)]
    (< (js/Math.abs (- q (js/Math.round q))) 1e-6)))

(deftest lane-scale-contains-every-primary-value-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows rows-gen
                               target-share target-share-gen]
                  (let [{:keys [lo hi x]} (card/lane-scale {:rows rows :target-share target-share})]
                    (every? (fn [v]
                              (and (<= (- lo epsilon) v (+ hi epsilon))
                                   (< 0 (+ (x v) 1) 102)
                                   (or (= v lo) (> (x v) 0))
                                   (or (= v hi) (< (x v) 100))))
                            (primary-values rows target-share)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest lane-scale-is-a-clean-monotone-domain-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows rows-gen
                               target-share target-share-gen
                               a (share-gen -1 2)
                               b (share-gen -1 2)]
                  (let [{:keys [lo hi x]} (card/lane-scale {:rows rows :target-share target-share})
                        [low high] (sort [a b])]
                    (and (< lo hi)
                         (multiple-of-five-percent? lo)
                         (multiple-of-five-percent? hi)
                         (<= (x low) (x high))
                         (<= 0 (x low) 100)
                         (<= 0 (x high) 100)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- outlier-current
  [rows target-share side margin]
  (let [primary (primary-values rows target-share)
        lo-p (reduce min 0 primary)
        hi-p (reduce max 0 primary)
        reach (* 0.35 (max 0.05 (- hi-p lo-p)))]
    (if (= :high side)
      (+ hi-p reach margin)
      (- lo-p reach margin))))

(deftest lane-scale-ignores-wildly-off-scale-current-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows rows-gen
                               target-share target-share-gen
                               side (gen/elements [:high :low])
                               margin (share-gen 0.01 1.0)]
                  (let [outlier (outlier-current rows target-share side margin)
                        base (card/lane-scale {:rows rows :target-share target-share})
                        with-outlier (card/lane-scale
                                      {:rows (conj rows {:current-share outlier})
                                       :target-share target-share})]
                    (and (= (:lo base) (:lo with-outlier))
                         (= (:hi base) (:hi with-outlier))
                         (every? (fn [v] (= ((:x base) v) ((:x with-outlier) v)))
                                 (primary-values rows target-share))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (let [rows [{:share 0.1} {:share 0.2} {:share 0.3 :current-share 1.0}]
          scale (card/lane-scale {:rows rows :target-share 0.2})]
      (is (< (:hi scale) 0.6)))))

(defn- lane-nodes-with-class
  [lane class-name]
  (hiccup/find-all-nodes lane #(contains? (hiccup/node-class-set %) class-name)))

(defn- style-percent
  [node style-key]
  (some-> node hiccup/node-attrs :style style-key js/parseFloat))

(deftest contribution-lane-draws-off-scale-currents-as-edge-chevrons-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows rows-gen
                               target-share target-share-gen
                               side (gen/elements [:high :low])
                               margin (share-gen 0.01 1.0)
                               share (share-gen -0.1 0.5)]
                  (let [outlier (outlier-current (conj rows {:share share}) target-share side margin)
                        row {:label "AA" :share share :current-share outlier}
                        scale (card/lane-scale {:rows (conj rows row) :target-share target-share})
                        lane (card/contribution-lane scale row)
                        chevrons (lane-nodes-with-class lane "optimizer-risk-balance-current-offscale")
                        circles (lane-nodes-with-class lane "optimizer-risk-balance-current")
                        connector (first (lane-nodes-with-class lane "optimizer-risk-balance-connector"))
                        xs ((:x scale) share)
                        direction (cond (> outlier (:hi scale)) "right"
                                        (< outlier (:lo scale)) "left"
                                        :else nil)
                        edge (case direction "right" 100 "left" 0 ((:x scale) outlier))
                        left (style-percent connector :left)
                        width (style-percent connector :width)]
                    (and (if direction
                           (and (= 1 (count chevrons))
                                (= direction (:data-offscale (hiccup/node-attrs (first chevrons))))
                                (str/includes? (str (:title (hiccup/node-attrs (first chevrons))))
                                               (str "AA · current " (.toFixed (* 100 outlier) 1) "%"))
                                (empty? circles))
                           (and (empty? chevrons)
                                (= 1 (count circles))))
                         (some? connector)
                         (< (js/Math.abs (- left (min xs edge))) 1e-6)
                         (< (js/Math.abs (- (+ left width) (max xs edge))) 1e-6)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (let [row {:label "AA" :share 0.25 :current-share 1.0}
          scale (card/lane-scale {:rows [{:share 0.25} {:share 0.25} {:share 0.25} row]
                                  :target-share 0.25})
          lane (card/contribution-lane scale row)]
      (is (< (:hi scale) 1.0))
      (is (= ["right"] (map (comp :data-offscale hiccup/node-attrs)
                            (lane-nodes-with-class lane "optimizer-risk-balance-current-offscale"))))
      (is (empty? (lane-nodes-with-class lane "optimizer-risk-balance-current"))))))

(deftest contribution-lane-draws-in-range-currents-as-circles-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows rows-gen
                               target-share target-share-gen
                               t (share-gen 0.001 0.999)
                               share (share-gen -0.1 0.5)]
                  (let [scale (card/lane-scale {:rows (conj rows {:share share}) :target-share target-share})
                        current (+ (:lo scale) (* t (- (:hi scale) (:lo scale))))
                        lane (card/contribution-lane scale {:label "AA" :share share :current-share current})
                        circles (lane-nodes-with-class lane "optimizer-risk-balance-current")]
                    (and (= 1 (count circles))
                         (empty? (lane-nodes-with-class lane "optimizer-risk-balance-current-offscale"))
                         (< (js/Math.abs (- (style-percent (first circles) :left)
                                            ((:x scale) current)))
                            1e-6)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private mixed-rows-gen
  (gen/let [positives (gen/vector (share-gen 0.2 1.0) 1 5)
            negative (share-gen -0.05 -0.005)
            target (share-gen 0 0.5)]
    {:rows (mapv (fn [share] {:share share}) (conj positives negative))
     :target-share target}))

(deftest lane-scale-balances-zero-origin-for-mixed-signs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [rows target-share]} mixed-rows-gen]
                  (let [{:keys [lo hi x]} (card/lane-scale {:rows rows :target-share target-share})
                        smaller (min (js/Math.abs lo) hi)
                        larger (max (js/Math.abs lo) hi)]
                    (and (>= smaller (- (* 0.45 larger) 0.05))
                         (<= 25 (x 0) 75)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (let [{:keys [x]} (card/lane-scale {:rows [{:share 0.6} {:share 0.4} {:share -0.01}]
                                        :target-share 0.33})]
      (is (<= 30 (x 0) 70)))))

(def ^:private negative-dominant-rows-gen
  (gen/let [negatives (gen/vector (share-gen -1.0 -0.2) 1 5)
            positive (share-gen 0.005 0.05)
            target (gen/elements [nil 0 0.0])]
    {:rows (mapv (fn [share] {:share share}) (conj negatives positive))
     :target-share target}))

(deftest lane-scale-balances-zero-origin-when-negatives-dominate-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [rows target-share]} negative-dominant-rows-gen]
                  (let [{:keys [lo hi x]} (card/lane-scale {:rows rows :target-share target-share})
                        smaller (min (js/Math.abs lo) hi)
                        larger (max (js/Math.abs lo) hi)]
                    (and (>= smaller (- (* 0.45 larger) 0.05))
                         (<= 25 (x 0) 75)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (let [{:keys [x]} (card/lane-scale {:rows [{:share -0.6} {:share -0.4} {:share 0.01}]
                                        :target-share nil})]
      (is (<= 30 (x 0) 75)))))

(deftest lane-scale-keeps-one-sided-books-anchored-at-zero-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [shares (gen/vector (share-gen 0.1 0.5) 2 8)
                               target-share (share-gen 0.1 0.5)]
                  (let [{:keys [lo x]} (card/lane-scale {:rows (mapv (fn [s] {:share s}) shares)
                                                         :target-share target-share})]
                    (and (>= lo -0.1)
                         (< (x 0) 50)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest lane-scale-balance-also-holds-with-in-range-currents-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows rows-gen
                               target-share target-share-gen]
                  (let [primary (primary-values rows target-share)
                        mixed? (and (some #(< % -1e-9) primary) (some #(> % 1e-9) primary))
                        {:keys [lo hi]} (card/lane-scale {:rows rows :target-share target-share})
                        smaller (min (js/Math.abs lo) hi)
                        larger (max (js/Math.abs lo) hi)]
                    (or (not mixed?)
                        (>= smaller (- (* 0.45 larger) 0.05))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
