(ns hyperopen.vol-range.application.replace-state-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.runtime.effect-adapters.vol-range-repair-replace :as repair-replace]
            [hyperopen.vol-range.application.draft-scope :as draft-scope]
            [hyperopen.vol-range.application.replace-state :as replace-state]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.fixtures :as fx]
            [hyperopen.vol-range.state-fixtures :as sf]))

(def ^:private gen-order
  (gen/let [old? gen/boolean
            side (gen/elements [:buy :sell])
            price (gen/choose 1 500)
            remaining (gen/choose 1 50)]
    {:old? old? :side side :price price :remaining remaining}))

(def ^:private gen-orders (gen/vector gen-order 0 8))

(def ^:private gen-balance
  (gen/let [hold (gen/choose 0 3000)
            available (gen/choose 0 3000)
            short-by (gen/frequency [[1 (gen/return 0)] [2 (gen/choose 0 (min hold available))]])]
    {:total (- (+ hold available) short-by) :hold hold :available available}))

(defn- text-balance [{:keys [total hold available]}]
  {:total (str total) :hold (str hold) :available (str available)})

(defn- venue-order [i {:keys [old? side price remaining]}]
  {:oid (str (if old? 100 900) i) :side side :price (str price) :remaining (str remaining) :old? old?})

(defn- strip [o] (dissoc o :old?))

(defn- state-for [phase venue-orders extra]
  (let [s (sf/base-state)
        key (draft-scope/current-scope-key s)
        legs (into {} (keep-indexed (fn [i o] (when (:old? o) [(str "0xc" i) {:cloid (str "0xc" i) :oid (:oid o) :side (:side o)}])))
                   venue-orders)]
    (-> s
        (assoc-in [:vol-range :execution :grids] {"old" {:grid-id "old" :scope-key key :legs legs}})
        (assoc-in [:vol-range :replace] (merge {:grid-id "old" :scope-key key :phase phase} extra)))))

(defn- account-of [venue-orders quote base]
  (fx/account-snapshot {:quote (text-balance quote) :base (text-balance base)
                        :open-orders (mapv strip venue-orders)}))

(defn- released [orders side value-fn]
  (reduce + (map value-fn (filter #(and (:old? %) (= side (:side %))) orders))))

(defn- expected-balance [{:keys [total hold available]} amount]
  (let [r (min amount hold)]
    {:total (str total) :hold (str (- hold r)) :available (str (min total (+ available r)))}))

(deftest preview-releases-exactly-the-old-ladders-holds-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [orders gen-orders quote gen-balance base gen-balance]
                  (let [venue (vec (map-indexed venue-order orders))
                        used (replace-state/account-for-plan (state-for :preview venue {}) (account-of venue quote base) )
                        quote-released (released venue :buy #(* (js/parseInt (:price %)) (js/parseInt (:remaining %))))
                        base-released (released venue :sell #(js/parseInt (:remaining %)))]
                    (and (= (mapv strip (remove :old? venue)) (:open-orders used))
                         (= (expected-balance quote quote-released) (:quote used))
                         (= (expected-balance base base-released) (:base used))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest preview-never-counts-the-old-ladders-funds-twice-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [orders gen-orders quote gen-balance base gen-balance]
                  (let [venue (vec (map-indexed venue-order orders))
                        used (replace-state/account-for-plan (state-for :preview venue {}) (account-of venue quote base))
                        n js/parseInt
                        ok? (fn [before after]
                              (and (<= (n (:available after)) (n (:total after)))
                                   (>= (n (:hold after)) 0)
                                   (>= (n (:available after)) (n (:available before)))
                                   (<= (n (:hold after)) (n (:hold before)))))]
                    (and (ok? (text-balance quote) (:quote used))
                         (ok? (text-balance base) (:base used))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private refreshed-marker
  (fx/account-snapshot {:base {:total "147" :hold "0" :available "147"} :observed-at-ms 9000}))

(deftest confirmed-read-is-used-only-while-store-balances-are-unchanged-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [orders gen-orders quote gen-balance base gen-balance
                               phase (gen/elements [:canceled :ready])
                               nudge-quote? gen/boolean]
                  (let [venue (vec (map-indexed venue-order orders))
                        live (account-of venue quote base)
                        seen (replace-state/store-balances live)
                        refreshed {:requested-at-ms 8000 :account refreshed-marker}
                        use-account (fn [extra] (replace-state/account-for-plan (state-for phase venue {:refreshed (merge refreshed extra)}) live))
                        moved-key (if nudge-quote? :quote :base)
                        moved (update-in seen [moved-key :total] #(str (inc (js/parseInt %))))
                        stale-used (use-account {:store-balances moved})]
                    (and (= refreshed-marker (use-account {:store-balances seen}))
                         (= refreshed-marker (use-account {}))
                         (not= refreshed-marker stale-used)
                         (= (:quote live) (:quote stale-used))
                         (= (:base live) (:base stale-used))
                         (= (mapv strip (remove :old? venue)) (:open-orders stale-used))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest store-balances-change-only-with-spot-balances-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [o1 gen-orders o2 gen-orders q1 gen-balance q2 gen-balance b1 gen-balance b2 gen-balance
                               t1 gen/nat t2 gen/nat]
                  (let [a (assoc (account-of (vec (map-indexed venue-order o1)) q1 b1) :observed-at-ms t1)
                        b (assoc (account-of (vec (map-indexed venue-order o2)) q2 b2) :observed-at-ms t2)]
                    (and (= (and (= (text-balance q1) (text-balance q2)) (= (text-balance b1) (text-balance b2)))
                            (= (replace-state/store-balances a) (replace-state/store-balances b)))
                         (= (replace-state/store-balances a)
                            (replace-state/store-balances (assoc a :open-orders [] :observed-at-ms (inc t1))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-perp-facts
  (gen/let [position (gen/choose -50 50)
            withdrawable (gen/choose 0 5000)
            leverage (gen/choose 1 20)
            leverage-type (gen/elements [:cross :isolated])]
    {:position (str position) :withdrawable (str withdrawable) :leverage (str leverage)
     :leverage-type leverage-type :sz-decimals 2}))

(defn- perp-account [facts mid observed-at]
  (merge (fx/account-snapshot {:observed-at-ms observed-at})
         (snapshots/perp-balances (assoc facts :mid (str mid)))))

(deftest perp-store-balances-ignore-mid-priced-capacity-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [f1 gen-perp-facts f2 gen-perp-facts
                               mid1 (gen/choose 1 1000) mid2 (gen/choose 1 1000)
                               same-facts? gen/boolean]
                  (let [f2 (if same-facts? f1 f2)]
                    (= (= f1 f2)
                       (= (replace-state/store-balances (perp-account f1 mid1 1))
                          (replace-state/store-balances (perp-account f2 mid2 2)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-store-balances
  (gen/let [usdc-total (gen/choose 0 5000)
            usdc-hold (gen/choose 0 usdc-total)
            syn-total (gen/choose 0 500)
            syn-hold (gen/choose 0 syn-total)]
    [{:coin "USDC" :token 0 :total (str usdc-total) :hold (str usdc-hold)}
     {:coin "SYN" :token 150 :total (str syn-total) :hold (str syn-hold)}]))

(def ^:private confirm-ms 9000)

(defn- confirming-store [balances]
  (let [s (assoc-in (sf/base-state) [:spot :clearinghouse-state :balances] balances)
        key (draft-scope/current-scope-key s)
        in-progress {:grid-id "old" :scope-key key :phase :canceling :started-at-ms 5}]
    [(atom (-> s
               (assoc-in [:vol-range :execution :grids] {"old" {:grid-id "old" :scope-key key :legs {}}})
               (assoc-in [:vol-range :replace] in-progress)))
     in-progress]))

(def ^:private resolved-now (js-obj "then" (fn [f] (f nil))))

(defn- settle-ready-confirmation! [store in-progress refreshed]
  (with-redefs [repair-replace/refresh-for-replacement! (fn [_ _] resolved-now)]
    (#'repair-replace/settle-confirm! store {:now-ms! (constantly confirm-ms)} {} in-progress
                                      {:status :ready :grid {:grid-id "old"} :basis {:ready? true}
                                       :refreshed refreshed})))

(defn- bump-total [balances coin]
  (mapv #(if (= coin (:coin %)) (update % :total (fn [t] (str (inc (js/parseInt t))))) %) balances))

(defn- planned [state]
  (replace-state/account-for-plan state (snapshots/account-snapshot state confirm-ms)))

(deftest confirmation-read-gives-way-once-the-store-balances-move-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [balances gen-store-balances
                               moved (gen/elements [nil "USDC" "SYN"])
                               ticket-elsewhere? gen/boolean]
                  (let [[store in-progress] (confirming-store balances)
                        ladder-market (:active-market @store)
                        _ (when ticket-elsewhere? (swap! store assoc :active-market (sf/market "@108" 108 "OTH")))
                        _ (settle-ready-confirmation! store in-progress {:requested-at-ms 8000 :account refreshed-marker})
                        confirmed (assoc @store :active-market ladder-market)
                        later (cond-> confirmed
                                moved (update-in [:spot :clearinghouse-state :balances] bump-total moved))]
                    (and (contains? #{:canceled :ready} (replace-state/phase confirmed))
                         (= refreshed-marker (planned confirmed))
                         (= (if (and moved (not ticket-elsewhere?))
                              (snapshots/account-snapshot later confirm-ms)
                              refreshed-marker)
                            (planned later))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest phases-without-a-planning-snapshot-leave-the-account-unchanged-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [orders gen-orders quote gen-balance base gen-balance
                               phase (gen/elements [:canceling :blocked])]
                  (let [venue (vec (map-indexed venue-order orders))
                        live (account-of venue quote base)]
                    (= live (replace-state/account-for-plan (state-for phase venue {:refreshed {:account refreshed-marker}}) live)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
