(ns hyperopen.account.history.position-overlay-actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.history.position-overlay-actions :as overlay-actions]
            [hyperopen.account.history.position-reduce :as position-reduce]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.runtime.effect-order-contract :as effect-order-contract]))

(def ^:private fetch-markets-effect-id
  :effects/fetch-asset-selector-markets)

(def ^:private phase-gen
  (gen/elements [nil :bootstrap :partial :loading :full]))

(def ^:private coin-gen
  (gen/elements ["BTC" "ETH" "HYPE" "xyz:NVDA" "hyna:GOLD" "flx:TSLA"]))

(def ^:private price-text-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/fmap str (gen/double* {:min 0.0001 :max 100000 :NaN? false :infinite? false}))]))

(def ^:private position-row-gen
  (gen/let [coin coin-gen
            dex (gen/elements [nil "" "xyz" "hyna" "flx"])
            szi (gen/fmap str (gen/double* {:min -1000 :max 1000 :NaN? false :infinite? false}))
            entry-px price-text-gen
            mark-px price-text-gen]
    (cond-> {:position (cond-> {:coin coin :szi szi}
                         entry-px (assoc :entryPx entry-px)
                         mark-px (assoc :markPx mark-px))}
      dex (assoc :dex dex))))

(def ^:private anchor-gen
  (gen/one-of [(gen/return nil)
               (gen/let [left (gen/choose 0 1200)
                         top (gen/choose 0 900)]
                 {:left left :right (+ left 24) :top top :bottom (+ top 24) :width 24 :height 24})]))

(def ^:private state-gen
  (gen/let [phase phase-gen
            locale (gen/elements [nil "en-US" "fr-FR"])]
    (cond-> {:ui {:locale locale}}
      (some? phase) (assoc :asset-selector {:phase phase}))))

(defn- open-reduce-popover
  [state row anchor arity]
  (if (= arity 2)
    (overlay-actions/open-position-reduce-popover state row)
    (overlay-actions/open-position-reduce-popover state row anchor)))

(defn- expected-projection
  [state row anchor arity]
  [:effects/save-many
   [[[:positions-ui :reduce-popover]
     (assoc (if (= arity 2)
              (position-reduce/from-position-row row)
              (position-reduce/from-position-row row anchor))
            :locale (get-in state [:ui :locale])
            :charged-account {:owner nil :vault nil})]
    [[:positions-ui :tpsl-modal] (position-tpsl/default-modal-state)]
    [[:positions-ui :margin-modal] (position-margin/default-modal-state)]]])

(defn- fetch-effect-count
  [effects]
  (count (filter #(= fetch-markets-effect-id (first %)) effects)))

(deftest reduce-popover-requests-full-markets-exactly-when-not-fully-loaded-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               row position-row-gen
                               anchor anchor-gen
                               arity (gen/elements [2 3])]
                  (let [effects (open-reduce-popover state row anchor arity)
                        metadata-missing? (not= :full (get-in state [:asset-selector :phase]))]
                    (and (= (expected-projection state row anchor arity) (first effects))
                         (= (if metadata-missing? 1 0) (fetch-effect-count effects))
                         (= (if metadata-missing? 2 1) (count effects))
                         (every? #(= fetch-markets-effect-id (first %)) (rest effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest named-dex-reduce-popover-without-full-markets-always-fetches-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [phase (gen/elements [nil :bootstrap :partial :loading])
                               dex (gen/elements ["xyz" "hyna" "flx"])
                               asset (gen/elements ["NVDA" "GOLD" "TSLA"])
                               row position-row-gen
                               arity (gen/elements [2 3])]
                  (let [row* (-> row
                                 (assoc-in [:position :coin] (str dex ":" asset))
                                 (assoc :dex dex))
                        state (cond-> {}
                                (some? phase) (assoc :asset-selector {:phase phase}))]
                    (= 1 (fetch-effect-count (open-reduce-popover state row* nil arity))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest reduce-popover-effects-satisfy-registered-effect-order-contract-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [state state-gen
                               row position-row-gen
                               anchor anchor-gen
                               arity (gen/elements [2 3])]
                  (let [effects (open-reduce-popover state row anchor arity)
                        summary (effect-order-contract/effect-order-summary
                                 :actions/open-position-reduce-popover
                                 effects)]
                    (and (:covered? summary)
                         (:phase-order-valid summary)
                         (:projection-before-heavy summary)
                         (empty? (:duplicate-heavy-effect-ids summary))
                         (= (fetch-effect-count effects) (:heavy-effect-count summary))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
