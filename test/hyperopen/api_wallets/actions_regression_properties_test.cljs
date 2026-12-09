(ns hyperopen.api-wallets.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api-wallets.actions :as actions]))

(def ^:private api-casing-gen
  (gen/fmap (fn [flags]
              (apply str (map (fn [flag ch] (if flag (str/upper-case ch) ch))
                              flags
                              ["a" "p" "i"])))
            (gen/vector gen/boolean 3)))

(def ^:private trailing-slashes-gen
  (gen/fmap #(apply str (repeat % "/")) (gen/choose 0 3)))

(def ^:private query-suffix-gen
  (gen/one-of [(gen/return "")
               (gen/fmap (fn [[sep k v]] (str sep k "=" v))
                         (gen/tuple (gen/elements ["?" "#"])
                                    gen/string-alphanumeric
                                    gen/string-alphanumeric))]))

(def ^:private api-path-gen
  (gen/fmap (fn [[casing slashes query]] (str "/" casing slashes query))
            (gen/tuple api-casing-gen trailing-slashes-gen query-suffix-gen)))

(def ^:private non-api-segment-gen
  (gen/such-that
   (fn [s] (not= "api" (str/lower-case s)))
   (gen/one-of [gen/string-alphanumeric
                (gen/elements ["trade" "apix" "api/foo" "apis" "xapi" "ap"])])
   100))

(def ^:private non-api-path-gen
  (gen/fmap (fn [[segment slashes query]] (str "/" segment slashes query))
            (gen/tuple non-api-segment-gen trailing-slashes-gen query-suffix-gen)))

(deftest api-route-any-casing-canonicalizes-to-lowercase-api-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [path api-path-gen]
                  (and (= {:kind :page :path "/api"}
                          (actions/parse-api-wallet-route path))
                       (true? (actions/api-wallet-route? path)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest api-route-canonical-path-is-a-fixed-point-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [path api-path-gen]
                  (let [parsed (actions/parse-api-wallet-route path)]
                    (and (= parsed (actions/parse-api-wallet-route (:path parsed)))
                         (= "/api" (:path parsed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest canonical-route-is-lowercase-api-property-test
  (is (= "/api" actions/canonical-route))
  (let [result (tc/quick-check
                100
                (prop/for-all [path api-path-gen]
                  (= actions/canonical-route
                     (:path (actions/parse-api-wallet-route path)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest non-api-paths-are-other-and-keep-their-normalized-path-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [path non-api-path-gen]
                  (let [parsed (actions/parse-api-wallet-route path)]
                    (and (= :other (:kind parsed))
                         (= (actions/normalize-route-path path) (:path parsed))
                         (false? (actions/api-wallet-route? path))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest non-string-input-never-parses-as-api-route-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [value (gen/one-of [gen/small-integer gen/keyword gen/boolean (gen/return nil)])]
                  (false? (actions/api-wallet-route? value))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
