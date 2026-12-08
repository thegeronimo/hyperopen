(ns hyperopen.views.account-info.projections.outcome-contexts-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.projections.outcome-contexts :as outcome-contexts]
            [hyperopen.views.account-info.projections.outcomes :as outcomes]
            [hyperopen.views.account-info.vm :as vm]))

(def ^:private source-priority
  [:active-contexts :asset-contexts :spot-asset-ctxs])

(def ^:private alias-placements
  [:entry-key :coin :name :funding-coin :funding-name :info-name :info-coin])

(def ^:private placement-paths
  {:coin [:coin]
   :name [:name]
   :funding-coin [:funding :coin]
   :funding-name [:funding :name]
   :info-name [:info :name]
   :info-coin [:info :coin]})

(def ^:private mark-paths
  [[:mark] [:markPx] [:funding :mark] [:funding :markPx]])

(def ^:private encoding-gen
  (gen/large-integer* {:min 0 :max 99999}))

(def ^:private alias-gen
  (gen/let [encoding encoding-gen
            prefix (gen/elements ["#" "+"])]
    {:encoding encoding
     :alias (str prefix encoding)}))

(def ^:private source-set-gen
  (gen/fmap set (gen/vector (gen/elements source-priority) 1 3)))

(def ^:private positive-mark-gen
  (gen/fmap (fn [cents] (/ (inc cents) 10000))
            (gen/large-integer* {:min 0 :max 9998})))

(def ^:private mark-value-gen
  (gen/bind positive-mark-gen
            (fn [mark]
              (gen/elements [mark (str mark)]))))

(defn- context-carrying-alias
  [alias placement tag]
  (cond-> {:tag tag}
    (and (not= :entry-key placement)
         (contains? placement-paths placement))
    (assoc-in (get placement-paths placement) alias)))

(defn- entry-key-for
  [alias placement source]
  (cond
    (= :entry-key placement) alias
    (= :asset-contexts source) "@7"
    :else "BTC"))

(defn- source-value
  [source alias placement ctx]
  (if (= :spot-asset-ctxs source)
    [{:coin "PURR/USDC" :tag :noise}
     (if (= :entry-key placement) (assoc ctx :coin alias) ctx)]
    {"ETH" {:coin "ETH" :tag :noise}
     (entry-key-for alias placement source) ctx}))

(defn- options-for
  [sources alias placement ctx-for-source]
  (reduce (fn [options source]
            (assoc options source (source-value source alias placement (ctx-for-source source))))
          {}
          sources))

(def ^:private lookup-case-gen
  (gen/let [{:keys [alias encoding]} alias-gen
            placement (gen/elements alias-placements)
            sources source-set-gen]
    {:alias alias
     :absent-alias (str "#" (+ 100000 encoding))
     :sources sources
     :options (options-for sources alias placement #(context-carrying-alias alias placement %))}))

(defn- expected-winning-source
  [sources]
  (some #(when (contains? sources %) %) source-priority))

(deftest context-lookup-finds-alias-in-every-source-and-position-with-priority-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [alias absent-alias sources options]} lookup-case-gen]
                  (outcome-contexts/reset-cache!)
                  (let [lookup (outcome-contexts/context-lookup options #{alias absent-alias})]
                    (and (= #{alias} (set (keys lookup)))
                         (= (expected-winning-source sources)
                            (:tag (get lookup alias)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- held-market
  [encoding]
  {:key (str "outcome:" (quot encoding 10))
   :coin (str "#" encoding)
   :title "Held outcome market"
   :market-type :outcome
   :outcome-sides [{:coin (str "#" encoding)
                    :side-index (mod encoding 10)
                    :side-name "Held"}]})

(defn- held-balance
  [encoding size-text]
  {:coin (str "+" encoding)
   :token (+ 100000000 encoding)
   :hold "0"
   :total size-text
   :entryNtl "0"})

(def ^:private size-gen
  (gen/fmap (fn [n] (/ (inc n) 4))
            (gen/large-integer* {:min 0 :max 4000})))

(def ^:private mark-case-gen
  (gen/let [{:keys [alias encoding]} alias-gen
            placement (gen/elements alias-placements)
            source (gen/elements source-priority)
            mark-path (gen/elements mark-paths)
            mark-value mark-value-gen
            size size-gen]
    (let [ctx (assoc-in (context-carrying-alias alias placement source) mark-path mark-value)]
      {:encoding encoding
       :source source
       :ctx-source-value (source-value source alias placement ctx)
       :mark (js/parseFloat (str mark-value))
       :size size})))

(defn- close?
  [a b]
  (< (js/Math.abs (- a b)) 1e-9))

(deftest outcome-row-mark-comes-from-context-found-in-any-source-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [encoding source ctx-source-value mark size]} mark-case-gen]
                  (outcome-contexts/reset-cache!)
                  (let [rows (outcomes/build-outcome-rows
                              {:clearinghouse-state {:balances [(held-balance encoding (str size))]}}
                              {}
                              {:active-market (held-market encoding)
                               source ctx-source-value})
                        [row] rows]
                    (and (= 1 (count rows))
                         (close? mark (:mark-price row))
                         (close? (* size mark) (:position-value row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private vm-source-gen
  (gen/elements [:asset-contexts :spot-asset-ctxs]))

(def ^:private vm-case-gen
  (gen/let [{:keys [alias encoding]} alias-gen
            placement (gen/elements alias-placements)
            source vm-source-gen
            mark-path (gen/elements mark-paths)
            mark-value mark-value-gen
            size size-gen]
    (let [ctx (assoc-in (context-carrying-alias alias placement source) mark-path mark-value)]
      {:encoding encoding
       :source source
       :ctx-source-value (source-value source alias placement ctx)
       :mark (js/parseFloat (str mark-value))
       :size size})))

(defn- vm-state
  [{:keys [encoding source ctx-source-value size]}]
  (cond-> {:account-info {:selected-tab :outcomes}
           :active-market (held-market encoding)
           :asset-selector {:market-by-key {}}
           :webdata2 {}
           :orders {:open-orders []
                    :open-orders-snapshot []
                    :open-orders-snapshot-by-dex {}
                    :order-history []}
           :account {:mode :classic}
           :spot {:meta nil
                  :clearinghouse-state {:balances [(held-balance encoding (str size))]}}
           :perp-dex-clearinghouse {}}
    (= :asset-contexts source) (assoc :asset-contexts ctx-source-value)
    (= :spot-asset-ctxs source) (assoc-in [:webdata2 :spotAssetCtxs] ctx-source-value)))

(deftest account-info-vm-reads-outcome-marks-from-perp-and-spot-contexts-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [mark size] :as case} vm-case-gen]
                  (outcome-contexts/reset-cache!)
                  (vm/reset-account-info-vm-cache!)
                  (let [view-model (vm/account-info-vm (vm-state case))
                        [row] (:outcomes view-model)]
                    (and (= 1 (count (:outcomes view-model)))
                         (close? mark (:mark-price row))
                         (close? (* size mark) (:position-value row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
