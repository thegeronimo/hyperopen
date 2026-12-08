(ns hyperopen.views.portfolio.optimize.frontier-callout-blended-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.portfolio.optimize.frontier-callout-blended :as blended]
            [hyperopen.views.portfolio.optimize.frontier-regression-support :as support]))

(def ^:private max-chars 24)

(def ^:private compact-label #'blended/compact-label)

(def ^:private allocation-row #'blended/allocation-row)

(def ^:private alnum-chars
  (vec "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"))

(defn- text-gen
  [min-len max-len]
  (gen/fmap #(apply str %)
            (gen/vector (gen/frequency [[5 (gen/elements alnum-chars)]
                                        [1 (gen/return \space)]])
                        min-len max-len)))

(def ^:private any-label-gen
  (gen/one-of [gen/string
               gen/string-alphanumeric
               (text-gen 0 80)
               (gen/fmap (fn [[pad s]] (str pad s pad))
                         (gen/tuple (gen/elements ["" " " "   "]) (text-gen 0 60)))]))

(def ^:private lead-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements alnum-chars) 1 60)))

(def ^:private tail-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements alnum-chars) 1 30)))

(def ^:private suffixed-label-gen
  (gen/fmap (fn [[lead tail]] {:lead lead :tail tail
                               :label (str lead " (" tail ")")})
            (gen/tuple lead-gen tail-gen)))

(deftest compact-label-never-exceeds-the-column-budget-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [label any-label-gen]
                  (<= (count (compact-label label)) max-chars)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest compact-label-keeps-labels-that-already-fit-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [label any-label-gen]
                  (let [trimmed (str/trim label)]
                    (or (> (count trimmed) max-chars)
                        (= trimmed (compact-label label))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest compact-label-preserves-a-short-parenthesised-suffix-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [lead tail label]} suffixed-label-gen]
                  (let [suffix (str "(" tail ")")
                        out (compact-label label)]
                    (cond
                      (<= (count label) max-chars)
                      (= label out)

                      (< (count suffix) (- max-chars 4))
                      (and (str/ends-with? out suffix)
                           (str/starts-with? out (str/trim (subs lead 0 (min (count lead) 1))))
                           (<= (count out) max-chars))

                      :else
                      (and (str/ends-with? out "...")
                           (<= (count out) max-chars))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest compact-label-truncates-long-unsuffixed-labels-with-an-ellipsis-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [label (text-gen 30 80)]
                  (let [trimmed (str/trim label)
                        out (compact-label label)]
                    (or (<= (count trimmed) max-chars)
                        (str/ends-with? trimmed ")")
                        (and (str/ends-with? out "...")
                             (str/starts-with? trimmed (subs out 0 (- (count out) 3))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest allocation-row-renders-a-bounded-label-and-keeps-the-full-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [label any-label-gen
                               idx (gen/choose 0 5)]
                  (let [row (allocation-row idx 100 {:label label
                                                     :value "1.0%"
                                                     :instrument-id "perp:AAA"
                                                     :color "#ffffff"})
                        label-node (first (filter
                                           #(= (str "portfolio-optimizer-frontier-callout-allocation-label-" idx)
                                               (:data-role (support/node-attrs %)))
                                           (support/hiccup-nodes row)))
                        shown (apply str (support/node-strings label-node))]
                    (and (some? label-node)
                         (<= (count shown) max-chars)
                         (= label (:data-full-label (support/node-attrs label-node)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
