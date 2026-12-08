(ns hyperopen.views.pnl-share.card-data-regression-properties-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.pnl-share.actions :as actions]
            [hyperopen.schema.contracts.action-args :as action-args]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.pnl-share.card-data :as card-data]
            [hyperopen.views.pnl-share.card-view :as card-view]
            [hyperopen.views.pnl-share.modal :as modal]))

(def ^:private template-gen
  (gen/elements [nil :bogus :neon-arrow :number-hero :solar-courier :solar-eclipse]))

(def ^:private pnl-num-gen
  (gen/one-of [(gen/double* {:NaN? false :infinite? false})
               (gen/elements [0 0.0 21.73 -21.73 1e12 -1e12 1e-9])
               (gen/fmap #(* % 1000.0)
                         (gen/double* {:NaN? false :infinite? false :min -1e6 :max 1e6}))]))

(def ^:private card-toggle-keys
  [:show-prices? :show-size? :show-funding? :show-pnl? :show-handle?])

(def ^:private field-for-toggle
  {:show-prices? :entry-price-text
   :show-size? :size-text
   :show-funding? :funding-text
   :show-pnl? :pnl-text
   :show-handle? :handle-text})

(def ^:private toggle-value-gen
  (gen/elements [true false nil]))

(def ^:private options-gen
  (gen/one-of
   [(gen/return nil)
    (gen/return {})
    (gen/fmap (fn [entries] (into {} entries))
              (gen/vector (gen/tuple (gen/elements card-toggle-keys)
                                     toggle-value-gen)
                          0 5))]))

(defn- build-card
  [pnl-num template options]
  (card-data/position-card-data
   {:pnl-num pnl-num :pnl-percent 12.5 :coin-label "NVDA"}
   {:template template :options options}))

(defn- pnl-enabled?
  [options]
  (and (contains? options :show-pnl?)
       (boolean (:show-pnl? options))))

(deftest dollar-pnl-text-is-present-only-when-opted-in-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [pnl-num pnl-num-gen
                               template template-gen
                               options options-gen]
                  (let [text (:pnl-text (build-card pnl-num template options))]
                    (if (pnl-enabled? options)
                      (and (string? text) (str/includes? text "$") (not (str/blank? text)))
                      (nil? text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest dollar-pnl-is-off-in-every-templates-defaults-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [template template-gen
                               pnl-num pnl-num-gen]
                  (and (false? (:show-pnl? (actions/default-options template)))
                       (false? (:show-pnl? (actions/effective-options template {})))
                       (nil? (:pnl-text (build-card pnl-num template {}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private chosen-options-gen
  (gen/fmap (fn [entries] (into {} entries))
            (gen/vector (gen/tuple (gen/elements card-toggle-keys) gen/boolean) 0 5)))

(defn- full-row-vm
  [pnl]
  (positions-vm/position-row-vm
   {:type "oneWay"
    :position {:coin "NVDA"
               :szi "5"
               :entryPx "143.036"
               :markPx "147.38"
               :positionValue "736.9"
               :unrealizedPnl pnl
               :returnOnEquity "0.304"
               :liquidationPx "120.4"
               :marginUsed "71.5"
               :leverage {:type "cross" :value 10}
               :cumFunding {:allTime "0.82" :sinceOpen "0.82"}}}))

(defn- card-after-dispatch
  [template chosen pnl option-key value]
  (let [state {:pnl-share {:template template :options chosen}}
        effects (actions/set-pnl-share-option state option-key value)
        saved (some (fn [[effect path stored]]
                      (when (and (= :effects/save effect) (= [:pnl-share :options] path))
                        stored))
                    effects)]
    (when (some? saved)
      (card-data/position-card-data
       (full-row-vm pnl)
       {:owner-address "0x1234567890abcdef1234567890abcdef12345678"
        :template template
        :options saved}))))

(defn- modal-toggle-click
  [template chosen option-key]
  (->> (#'modal/field-toggles template chosen)
       (tree-seq (some-fn vector? seq?) seq)
       (filter #(and (vector? %) (map? (second %))
                     (= "pnl-share-field-toggle" (:data-role (second %)))
                     (= (name option-key) (:data-field (second %)))))
       first
       second
       :on
       :click
       first))

(deftest every-card-toggle-dispatched-from-the-modal-flips-its-field-on-the-card-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [option-key (gen/elements card-toggle-keys)
                               value gen/boolean
                               template (gen/elements [:neon-arrow :number-hero
                                                       :solar-courier :solar-eclipse])
                               chosen chosen-options-gen
                               pnl (gen/elements ["21.73" "-21.73" "0" "1234567.5" "-0.01"])]
                  (let [field (field-for-toggle option-key)
                        before (card-after-dispatch template chosen pnl option-key
                                                    (get (actions/effective-options template chosen)
                                                         option-key))
                        [action & click-args] (modal-toggle-click template chosen option-key)
                        clicked (when (= :actions/set-pnl-share-option action)
                                  (card-after-dispatch template chosen pnl
                                                       (first click-args) (second click-args)))
                        dispatched (card-after-dispatch template chosen pnl option-key value)]
                    (and (s/valid? ::action-args/pnl-share-option-args [option-key value])
                         (= :actions/set-pnl-share-option action)
                         (s/valid? ::action-args/pnl-share-option-args (vec click-args))
                         (= [option-key (nil? (get before field))] (vec click-args))
                         (some? clicked)
                         (= (nil? (get before field)) (some? (get clicked field)))
                         (some? dispatched)
                         (= value (some? (get dispatched field)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest neon-arrow-prints-dollar-pnl-exactly-when-the-card-has-it-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [pnl-num pnl-num-gen
                               shown? gen/boolean]
                  (let [data (build-card pnl-num :neon-arrow {:show-pnl? shown?})
                        strings (->> (card-view/card-svg data)
                                     (tree-seq (some-fn vector? seq?) seq)
                                     (filter string?)
                                     set)]
                    (if shown?
                      (contains? strings (:pnl-text data))
                      (not-any? #(str/includes? % "$") strings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
