(ns hyperopen.views.portfolio.optimize.setup-universe-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-universe :as setup-universe]
            [hyperopen.views.portfolio.optimize.target-exposure-table :as target-exposure-table]))

(def ^:private ticker-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 2 6)))

(def ^:private label-gen
  (gen/one-of [ticker-gen
               (gen/fmap #(str % "/USDC") ticker-gen)]))

(def ^:private market-type-gen
  (gen/elements [:perp :spot :vault nil]))

(def ^:private selected-row-fn
  #'setup-universe/selected-row)

(def ^:private universe-side-button
  #'setup-universe/side-button)

(def ^:private exposure-side-button
  #'target-exposure-table/side-button)

(defn- instrument-id-for
  [market-type coin]
  (str (if market-type (name market-type) "asset") ":" coin))

(defn- find-by-role
  [node role]
  (hiccup/find-first-node node #(= role (get-in % [1 :data-role]))))

(defn- remove-button
  [row-node instrument-id]
  (find-by-role row-node (str "portfolio-optimizer-universe-remove-" instrument-id)))

(defn- row-for
  [instrument-id market-type primary-label]
  (selected-row-fn {:instrument-id instrument-id
                    :market-type market-type
                    :primary-label primary-label
                    :secondary-label nil
                    :position-side :long
                    :short-selectable? true}
                   true
                   false))

(deftest remove-button-aria-label-names-visible-label-and-market-type-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin ticker-gen
                               label label-gen
                               market-type market-type-gen]
                  (let [instrument-id (instrument-id-for market-type coin)
                        row (row-for instrument-id market-type label)
                        aria (get-in (remove-button row instrument-id) [1 :aria-label])
                        expected (str "Remove " label
                                      (when market-type (str " " (name market-type))))]
                    (and (= expected aria)
                         (str/includes? (hiccup/node-text row) label)
                         (not (str/includes? aria instrument-id))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest remove-button-aria-label-falls-back-to-instrument-id-without-label-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [coin ticker-gen
                               market-type market-type-gen]
                  (let [instrument-id (instrument-id-for market-type coin)
                        row (row-for instrument-id market-type nil)
                        aria (get-in (remove-button row instrument-id) [1 :aria-label])
                        expected (str "Remove " instrument-id
                                      (when market-type (str " " (name market-type))))]
                    (= expected aria))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private selected-side-gen
  (gen/elements [:long :short nil]))

(def ^:private side-gen
  (gen/elements [:long :short]))

(defn- class-set
  [button]
  (set (get-in button [1 :class])))

(defn- side-colour-law
  [button selected-side side]
  (let [classes (class-set button)
        selected? (= selected-side side)
        success? (contains? classes "bg-success/70")
        error? (contains? classes "bg-error/70")]
    (and (= (and selected? (= :long side)) success?)
         (= (and selected? (= :short side)) error?)
         (not (and success? error?)))))

(deftest universe-side-button-colour-matches-selected-side-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin ticker-gen
                               selected-side selected-side-gen
                               side side-gen
                               short-selectable? gen/boolean]
                  (let [instrument-id (str "perp:" coin)
                        button (universe-side-button instrument-id selected-side short-selectable? side)]
                    (side-colour-law button selected-side side))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest exposure-table-side-button-colour-matches-selected-side-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin ticker-gen
                               selected-side selected-side-gen
                               side side-gen
                               short-selectable? gen/boolean]
                  (let [instrument-id (str "perp:" coin)
                        button (exposure-side-button "portfolio-optimizer-target-exposure"
                                                     instrument-id
                                                     instrument-id
                                                     selected-side
                                                     short-selectable?
                                                     side)]
                    (side-colour-law button selected-side side))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
