(ns hyperopen.views.portfolio.optimize.frontier-regression-support
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.views.portfolio.optimize.frontier-chart-model :as chart-model]))

(defn node-children
  [node]
  (if (map? (second node))
    (drop 2 node)
    (rest node)))

(defn hiccup-nodes
  [tree]
  (cond
    (and (vector? tree) (keyword? (first tree)))
    (cons tree (mapcat hiccup-nodes (node-children tree)))

    (or (vector? tree) (seq? tree))
    (mapcat hiccup-nodes tree)

    :else nil))

(defn node-attrs
  [node]
  (let [attrs (second node)]
    (when (map? attrs) attrs)))

(defn node-strings
  [node]
  (letfn [(walk [x]
            (cond
              (string? x) [x]
              (and (vector? x) (keyword? (first x))) (mapcat walk (node-children x))
              (or (vector? x) (seq? x)) (mapcat walk x)
              :else nil))]
    (vec (walk node))))

(def banned-camel-case-attrs
  #{:fontSize :fontWeight :letterSpacing :strokeWidth :strokeLinecap
    :strokeLinejoin :strokeDasharray :textAnchor :dominantBaseline
    :alignmentBaseline})

(defn banned-attr-hits
  [tree]
  (vec (for [node (hiccup-nodes tree)
             k (keys (node-attrs node))
             :when (contains? banned-camel-case-attrs k)]
         [(first node) k])))

(def word-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"))
                        1 14)))

(def finite-double-gen
  (gen/double* {:min -1.5 :max 1.5 :NaN? false :infinite? false}))

(def positive-double-gen
  (gen/double* {:min 0.01 :max 1.5 :NaN? false :infinite? false}))

(def weight-gen
  (gen/frequency [[1 (gen/return 0.0)]
                  [5 (gen/double* {:min -1 :max 1 :NaN? false :infinite? false})]]))

(def frontier-point-gen
  (gen/fmap (fn [[v r w1 w2 w3]]
              {:volatility v
               :expected-return r
               :sharpe (/ r v)
               :weights [w1 w2 w3]})
            (gen/tuple positive-double-gen finite-double-gen
                       weight-gen weight-gen weight-gen)))

(def overlay-spec-gen
  (gen/tuple (gen/elements [:perp :spot :vault :vault-typed])
             word-gen
             positive-double-gen
             finite-double-gen
             (gen/one-of [(gen/return nil) weight-gen])))

(defn- overlay-point
  [idx [kind name* vol ret target-weight]]
  (let [id (case kind
             :perp (str "perp:P" idx)
             :spot (str "spot:S" idx)
             (str "vault:0x" (apply str (repeat 8 (str "a" idx)))))]
    (cond-> {:instrument-id id
             :label (str name* idx)
             :volatility vol
             :expected-return ret}
      (= :vault-typed kind) (assoc :market-type :vault)
      (some? target-weight) (assoc :target-weight target-weight))))

(def overlay-points-gen
  (gen/fmap (fn [specs] (vec (map-indexed overlay-point specs)))
            (gen/vector overlay-spec-gen 0 6)))

(def overlay-mode-gen
  (gen/elements [:standalone :contribution :none]))

(def chart-result-gen
  (gen/fmap
   (fn [[frontier standalone contribution]]
     (-> (fixtures/sample-solved-result)
         (dissoc :frontiers)
         (assoc :frontier frontier)
         (assoc :frontier-overlays {:standalone standalone
                                    :contribution contribution})))
   (gen/tuple (gen/vector frontier-point-gen 1 6)
              overlay-points-gen
              overlay-points-gen)))

(def draft
  {:objective {:kind :target-return}})

(defn chart-model-for
  [result overlay-mode]
  (chart-model/chart-model draft result overlay-mode false))

(def name-gen
  (gen/fmap (fn [words] (str "Name " (str/join " " words)))
            (gen/vector word-gen 1 3)))

(def ^:private instrument-kind-gen
  (gen/elements [:perp :spot :vault]))

(defn- instrument-id-for
  [idx kind]
  (case kind
    :perp (str "perp:P" idx)
    :spot (str "spot:S" idx)
    (str "vault:0x" (apply str (repeat 8 (str "b" idx))))))

(def ^:private rich-overlay-spec-gen
  (gen/tuple (gen/elements [:perp :spot :vault :vault-typed :iconless])
             word-gen
             positive-double-gen
             finite-double-gen
             (gen/one-of [(gen/return nil) weight-gen])))

(defn iconless-overlay-id?
  [instrument-id]
  (str/starts-with? (str instrument-id) "spot:@"))

(defn- rich-overlay-point
  [idx [kind name* vol ret target-weight]]
  (if (= :iconless kind)
    (cond-> {:instrument-id (str "spot:@" idx)
             :label (str "@" idx)
             :volatility vol
             :expected-return ret}
      (some? target-weight) (assoc :target-weight target-weight))
    (overlay-point idx [kind name* vol ret target-weight])))

(def rich-overlay-points-gen
  (gen/fmap (fn [specs] (vec (map-indexed rich-overlay-point specs)))
            (gen/vector rich-overlay-spec-gen 0 6)))

(defn- rich-frontier-point-gen
  [n]
  (gen/fmap (fn [[v r weights]]
              {:volatility v
               :expected-return r
               :sharpe (/ r v)
               :weights weights})
            (gen/tuple positive-double-gen
                       finite-double-gen
                       (gen/vector weight-gen n))))

(def rich-chart-result-gen
  (gen/bind
   (gen/vector (gen/tuple instrument-kind-gen name-gen) 1 8)
   (fn [instruments]
     (let [n (count instruments)
           ids (vec (map-indexed (fn [idx [kind _]] (instrument-id-for idx kind))
                                 instruments))
           labels (zipmap ids (map second instruments))]
       (gen/fmap
        (fn [[frontier target-weights standalone contribution]]
          (-> (fixtures/sample-solved-result)
              (dissoc :frontiers)
              (assoc :instrument-ids ids
                     :target-weights target-weights
                     :current-weights (vec (repeat n 0))
                     :labels-by-instrument labels
                     :target-weights-by-instrument (zipmap ids target-weights)
                     :frontier frontier
                     :frontier-overlays {:standalone standalone
                                         :contribution contribution})))
        (gen/tuple (gen/vector (rich-frontier-point-gen n) 1 4)
                   (gen/vector weight-gen n)
                   rich-overlay-points-gen
                   rich-overlay-points-gen))))))
