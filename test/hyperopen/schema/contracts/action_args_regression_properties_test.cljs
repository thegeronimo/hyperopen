(ns hyperopen.schema.contracts.action-args-regression-properties-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.schema.contracts.action-args :as action-args]))

(def ^:private position-key-gen
  (gen/one-of [(gen/not-empty gen/string-alphanumeric)
               (gen/fmap (fn [[a b]] (str a ":" b "|" b))
                         (gen/tuple (gen/not-empty gen/string-alphanumeric)
                                    (gen/not-empty gen/string-alphanumeric)))
               (gen/return nil)]))

(def ^:private anchor-gen
  (gen/one-of [(gen/return nil)
               (gen/return :event.currentTarget/bounds)
               gen/keyword
               (gen/map gen/keyword gen/small-integer)
               gen/small-integer
               gen/string]))

(def ^:private toggle-args-gen
  (gen/one-of [(gen/fmap vector position-key-gen)
               (gen/tuple position-key-gen anchor-gen)]))

(deftest toggle-margin-rec-panel-accepts-any-anchor-slot-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [args toggle-args-gen]
                  (and (s/valid? ::action-args/margin-rec-panel-args args)
                       (= args (contracts/assert-action-args!
                                :actions/toggle-margin-rec-panel
                                args
                                {:phase :test})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest toggle-margin-rec-panel-accepts-raw-bounds-placeholder-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [position-key (gen/not-empty gen/string-alphanumeric)]
                  (let [args [position-key :event.currentTarget/bounds]]
                    (= args (contracts/assert-action-args!
                             :actions/toggle-margin-rec-panel
                             args
                             {:phase :test})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest toggle-margin-rec-panel-rejects-blank-keys-and-extra-args-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [anchor anchor-gen
                               extra gen/small-integer]
                  (and (not (s/valid? ::action-args/margin-rec-panel-args [""]))
                       (not (s/valid? ::action-args/margin-rec-panel-args ["k" anchor extra]))
                       (not (s/valid? ::action-args/margin-rec-panel-args [])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
