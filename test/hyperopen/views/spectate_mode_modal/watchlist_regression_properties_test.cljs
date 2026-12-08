(ns hyperopen.views.spectate-mode-modal.watchlist-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.spectate-mode-modal.watchlist :as watchlist]
            [hyperopen.wallet.core :as wallet]))

(def ^:private address-gen
  (gen/one-of
   [(gen/fmap #(str "0x" (apply str %))
              (gen/vector (gen/elements (seq "0123456789abcdef")) 40))
    (gen/fmap #(apply str %)
              (gen/vector (gen/elements (seq "abxyz019_-")) 12 30))]))

(def ^:private label-gen
  (gen/one-of
   [(gen/return nil)
    (gen/return "")
    (gen/fmap #(apply str %)
              (gen/vector (gen/elements (seq "abcXYZ019 .-")) 1 20))]))

(defn- cell-text
  [row role]
  (apply str (hiccup/collect-strings (hiccup/find-by-data-role row role))))

(deftest label-cell-is-label-or-empty-never-derived-from-address-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address address-gen
                               label label-gen
                               active? gen/boolean
                               editing? gen/boolean]
                  (let [row (watchlist/watchlist-row {:address address :label label} active? editing?)]
                    (= (or label "")
                       (cell-text row "spectate-mode-watchlist-label")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest address-cell-is-shortened-address-never-raw-or-blank-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address address-gen
                               label label-gen]
                  (let [row (watchlist/watchlist-row {:address address :label label} false false)
                        text (cell-text row "spectate-mode-watchlist-address")]
                    (and (= (wallet/short-addr address) text)
                         (seq text)
                         (<= (count text) (count address))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
