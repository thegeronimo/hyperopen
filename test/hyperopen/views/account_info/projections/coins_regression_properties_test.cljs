(ns hyperopen.views.account-info.projections.coins-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.projections.coins :as coins]
            [hyperopen.views.account-info.tabs.order-history :as order-history-tab]
            [hyperopen.views.account-info.vm :as vm]))

(def ^:private upper-alnum-chars
  (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"))

(def ^:private token-gen
  (gen/fmap (fn [[head tail]] (apply str head tail))
            (gen/tuple (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
                       (gen/vector (gen/elements upper-alnum-chars) 0 7))))

(def ^:private quote-gen
  (gen/elements ["USDC" "USDH" "USDT0" "USDE"]))

(def ^:private spot-id-gen
  (gen/choose 0 10000))

(def ^:private market-shape-gen
  (gen/elements [:base-and-symbol :symbol-only :blank-base-symbol :dash-symbol
                 :base-only :base-with-disagreeing-symbol]))

(defn- spot-id-market
  [n base quote shape]
  (let [coin (str "@" n)]
    (case shape
      :base-and-symbol {:coin coin :symbol (str base "/" quote) :base base :quote quote :market-type :spot}
      :symbol-only {:coin coin :symbol (str base "/" quote) :market-type :spot}
      :blank-base-symbol {:coin coin :symbol (str base "/" quote) :base "  " :market-type :spot}
      :dash-symbol {:coin coin :symbol (str base "-" quote) :market-type :spot}
      :base-only {:coin coin :base base :market-type :spot}
      :base-with-disagreeing-symbol {:coin coin :base base :symbol (str "X" base "/" quote) :market-type :spot})))

(def ^:private spot-id-market-case-gen
  (gen/let [n spot-id-gen
            base token-gen
            quote quote-gen
            shape market-shape-gen
            noise-n spot-id-gen
            noise-base token-gen]
    (let [coin (str "@" n)
          noise (when (not= noise-n n)
                  {(str "spot:@" noise-n) (spot-id-market noise-n noise-base quote :base-and-symbol)})]
      {:coin coin
       :base base
       :market-by-key (merge noise
                             {(str "spot:" coin) (spot-id-market n base quote shape)})})))

(deftest spot-id-coin-displays-market-base-never-raw-id-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [coin base market-by-key]} spot-id-market-case-gen]
                  (let [{:keys [base-label prefix-label]} (coins/resolve-coin-display coin market-by-key)]
                    (and (= base base-label)
                         (not= coin base-label)
                         (nil? prefix-label)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dex-gen
  (gen/fmap (fn [chars] (apply str chars))
            (gen/vector (gen/elements (vec "abcdefghijklmnopqrstuvwxyz")) 1 6)))

(deftest coin-without-market-falls-back-to-parsed-namespace-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [token token-gen
                               dex dex-gen
                               namespaced? gen/boolean]
                  (let [coin (if namespaced? (str dex ":" token) token)
                        {:keys [base-label prefix-label]} (coins/resolve-coin-display coin {})]
                    (and (= token base-label)
                         (= (when namespaced? dex) prefix-label)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- order-history-row
  [coin oid]
  {:order {:coin coin
           :oid oid
           :side "B"
           :origSz "1.0"
           :remainingSz "0.0"
           :limitPx "1"
           :orderType "Limit"}
   :status "filled"
   :statusTimestamp (+ 1700000000000 oid)})

(deftest order-history-table-shows-market-base-for-spot-id-coins-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [coin base market-by-key]} spot-id-market-case-gen]
                  (order-history-tab/reset-order-history-sort-cache!)
                  (let [content (order-history-tab/order-history-table
                                 [(order-history-row coin 7)]
                                 {:sort {:column "Time" :direction :desc}
                                  :status-filter :all
                                  :loading? false
                                  :market-by-key market-by-key})
                        strings (set (hiccup/collect-strings content))]
                    (and (contains? strings base)
                         (not (contains? strings coin))))))]
    (order-history-tab/reset-order-history-sort-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-info-vm-hands-market-catalog-to-order-history-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [{:keys [market-by-key]} spot-id-market-case-gen]
                  (vm/reset-account-info-vm-cache!)
                  (let [state {:account-info {:selected-tab :order-history
                                              :order-history {:status-filter :all}}
                               :asset-selector {:market-by-key market-by-key}
                               :orders {:open-orders []
                                        :open-orders-snapshot []
                                        :open-orders-snapshot-by-dex {}
                                        :order-history []}
                               :spot {:meta nil :clearinghouse-state nil}
                               :perp-dex-clearinghouse {}}
                        view-model (vm/account-info-vm state)]
                    (= market-by-key
                       (get-in view-model [:order-history-state :market-by-key])))))]
    (vm/reset-account-info-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
