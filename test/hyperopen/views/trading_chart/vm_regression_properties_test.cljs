(ns hyperopen.views.trading-chart.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.trading-chart.vm :as vm]))

(defn- legend-display-symbol
  [active-asset market]
  (#'vm/legend-display-symbol active-asset market))

(def ^:private text-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/fmap #(apply str %)
                         (gen/vector (gen/elements (seq "abcXYZ019/:")) 1 6))]))

(def ^:private coin-gen
  (gen/one-of [(gen/fmap #(str "@" %) gen/nat)
               (gen/fmap #(apply str %)
                         (gen/vector (gen/elements (seq "ABCxyz")) 1 4))]))

(def ^:private market-gen
  (gen/let [coin coin-gen
            display-name text-gen
            dex text-gen
            symbol text-gen
            market-type (gen/elements [:spot :perp :hip3 nil])]
    {:coin coin :display-name display-name :dex dex
     :symbol symbol :market-type market-type}))

(defn- present
  [value]
  (when-not (str/blank? value) value))

(defn- expected-symbol
  [{:keys [display-name dex symbol market-type]}]
  (cond
    (present display-name) (if (present dex) (str dex ":" display-name) display-name)
    (= :spot market-type) (present symbol)
    :else nil))

(deftest legend-symbol-matches-reference-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [market market-gen]
                  (= (expected-symbol market)
                     (legend-display-symbol (:coin market) market))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-legend-without-display-name-shows-pair-not-wire-coin-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [n gen/nat
                               base (gen/not-empty gen/string-alphanumeric)
                               quote-asset (gen/not-empty gen/string-alphanumeric)
                               display-name (gen/elements [nil ""])]
                  (let [coin (str "@" n)
                        pair (str base "/" quote-asset)
                        out (legend-display-symbol
                             coin
                             {:coin coin :market-type :spot :symbol pair
                              :display-name display-name})]
                    (and (= pair out)
                         (not (str/starts-with? out "@"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest legend-symbol-is-nil-for-other-active-asset-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [market market-gen
                               other coin-gen]
                  (or (= other (:coin market))
                      (nil? (legend-display-symbol other market)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
