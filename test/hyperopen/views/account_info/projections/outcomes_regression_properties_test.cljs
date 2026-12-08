(ns hyperopen.views.account-info.projections.outcomes-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.market-live-projection :as market-live-projection]
            [hyperopen.views.account-info.projections.outcome-contexts :as outcome-contexts]
            [hyperopen.views.account-info.projections.outcomes :as outcomes]
            [hyperopen.views.account-info.vm :as vm]))

(def ^:private market-title "Held outcome market")

(def ^:private outcome-id-gen
  (gen/large-integer* {:min 0 :max 9999}))

(def ^:private side-index-gen
  (gen/frequency [[4 (gen/elements [0 1])]
                  [1 (gen/choose 2 9)]]))

(def ^:private positive-mark-gen
  (gen/fmap (fn [n] (/ (inc n) 1000))
            (gen/large-integer* {:min 0 :max 998})))

(def ^:private size-gen
  (gen/fmap (fn [n] (/ (inc n) 4))
            (gen/large-integer* {:min 0 :max 4000})))

(def ^:private context-gen
  (gen/one-of [(gen/return nil)
               (gen/let [key-prefix (gen/elements ["#" "+"])
                         field (gen/elements [:mark :markPx])
                         mark positive-mark-gen
                         as-text? gen/boolean]
                 {:key-prefix key-prefix
                  :field field
                  :mark mark
                  :value (if as-text? (str mark) mark)})]))

(defn- side-coin
  [encoding]
  (str "#" encoding))

(def ^:private scenario-gen
  (gen/let [outcome-id outcome-id-gen
            side-index side-index-gen
            placement (gen/elements [:none :catalog :active-market :selector-active-market])
            primary? gen/boolean
            listed? gen/boolean
            side-name (gen/elements [nil "DET" "Thunder"])
            side-mark (gen/one-of [(gen/return nil) positive-mark-gen])
            market-mark (gen/one-of [(gen/return nil) positive-mark-gen])
            context context-gen
            size size-gen]
    {:outcome-id outcome-id
     :side-index side-index
     :encoding (+ (* 10 outcome-id) side-index)
     :other-encoding (+ (* 10 outcome-id) (mod (inc side-index) 10))
     :placement placement
     :primary? primary?
     :listed? listed?
     :side-name side-name
     :side-mark side-mark
     :market-mark market-mark
     :context context
     :size size}))

(defn- held-side
  [{:keys [encoding side-index side-name side-mark]}]
  (cond-> {:coin (side-coin encoding)
           :side-index side-index}
    (some? side-name) (assoc :side-name side-name)
    (some? side-mark) (assoc :mark side-mark)))

(defn- scenario-market
  [{:keys [outcome-id encoding other-encoding primary? listed? market-mark] :as scenario}]
  (cond-> {:key (str "outcome:" outcome-id)
           :coin (side-coin (if primary? encoding other-encoding))
           :title market-title
           :symbol market-title
           :market-type :outcome
           :outcome-id outcome-id
           :outcome-sides (if listed?
                            [(held-side scenario)]
                            [{:coin (side-coin other-encoding)
                              :side-index (mod other-encoding 10)
                              :side-name "Other"}])}
    (some? market-mark) (assoc :mark market-mark)))

(defn- scenario-inputs
  [{:keys [encoding placement context size] :as scenario}]
  (let [market (scenario-market scenario)]
    {:spot-data {:clearinghouse-state {:balances [{:coin (str "+" encoding)
                                                   :token (+ 100000000 encoding)
                                                   :hold "0"
                                                   :total (str size)
                                                   :entryNtl "0"}]}}
     :market-by-key (if (= :catalog placement)
                      {(:key market) market}
                      {})
     :options (cond-> {}
                (= :active-market placement) (assoc :active-market market)
                (= :selector-active-market placement) (assoc :selector-active-market market)
                (some? context) (assoc :active-contexts
                                       {(str (:key-prefix context) encoding)
                                        {(:field context) (:value context)}}))}))

(defn- build-scenario-row
  [scenario]
  (outcome-contexts/reset-cache!)
  (let [{:keys [spot-data market-by-key options]} (scenario-inputs scenario)
        rows (outcomes/build-outcome-rows spot-data market-by-key options)]
    (when (= 1 (count rows))
      (first rows))))

(defn- side-entry-expected?
  [{:keys [placement primary? listed?]}]
  (and (not= :none placement)
       (or primary? listed?)))

(defn- expected-fallback-name
  [side-index]
  (case side-index
    0 "Yes"
    1 "No"
    (str "Side " side-index)))

(defn- expected-side-name
  [{:keys [side-name side-index listed?] :as scenario}]
  (if (and (side-entry-expected? scenario) listed? (some? side-name))
    side-name
    (expected-fallback-name side-index)))

(defn- expected-mark
  [{:keys [context primary? listed? side-mark market-mark] :as scenario}]
  (let [entry? (side-entry-expected? scenario)
        context-hit? (and (some? context)
                          (or (= "#" (:key-prefix context)) entry?))]
    (cond
      context-hit? (:mark context)
      (not entry?) 0
      (not listed?) (or market-mark 0)
      (some? side-mark) side-mark
      primary? (or market-mark 0)
      :else 0)))

(defn- close?
  [a b]
  (< (js/Math.abs (- a b)) 1e-9))

(deftest held-side-takes-market-title-key-and-encoded-side-index-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [row (build-scenario-row scenario)
                        entry? (side-entry-expected? scenario)]
                    (and (some? row)
                         (= (if entry? market-title (side-coin (:encoding scenario)))
                            (:title row))
                         (= (when entry? (str "outcome:" (:outcome-id scenario)))
                            (:market-key row))
                         (= (:side-index scenario) (:side-index row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest held-side-without-catalog-name-is-named-yes-or-no-by-side-index-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [row (build-scenario-row scenario)]
                    (and (some? row)
                         (= (expected-side-name scenario) (:side-name row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest held-side-mark-follows-context-then-side-then-market-mark-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [row (build-scenario-row scenario)
                        mark (expected-mark scenario)]
                    (and (some? row)
                         (close? mark (:mark-price row))
                         (close? (* (:size scenario) mark) (:position-value row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private zero-total-gen
  (gen/elements ["0" "0.0" "0.000" "-0" 0 "0e0"]))

(def ^:private total-gen
  (gen/one-of [zero-total-gen
               (gen/fmap str size-gen)]))

(def ^:private balances-gen
  (gen/let [encodings (gen/fmap (comp vec distinct)
                                (gen/vector (gen/large-integer* {:min 0 :max 99999}) 1 6))
            totals (gen/vector total-gen (count encodings))
            usdc-total (gen/fmap str size-gen)]
    (conj (mapv (fn [encoding total]
                  {:coin (str "+" encoding)
                   :token (+ 100000000 encoding)
                   :hold "0"
                   :total total
                   :entryNtl "0"})
                encodings
                totals)
          {:coin "USDC" :token 0 :hold "0" :total usdc-total})))

(defn- non-zero-total?
  [total]
  (not (zero? (js/parseFloat (str total)))))

(defn- expected-held-coins
  [balances]
  (->> balances
       (filter #(.startsWith (:coin %) "+"))
       (filter #(non-zero-total? (:total %)))
       (map #(str "#" (subs (:coin %) 1)))
       set))

(deftest zero-total-outcome-balances-never-produce-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [balances balances-gen]
                  (outcome-contexts/reset-cache!)
                  (let [rows (outcomes/build-outcome-rows {:clearinghouse-state {:balances balances}} {} {})]
                    (and (not-any? #(zero? (:size %)) rows)
                         (= (count rows) (count (expected-held-coins balances)))
                         (= (expected-held-coins balances) (set (map :side-coin rows)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private vm-scenario-gen
  (gen/let [scenario scenario-gen
            placement (gen/elements [:active-market :selector-active-market])
            mark positive-mark-gen
            zero-total zero-total-gen]
    (assoc scenario
           :placement placement
           :listed? true
           :side-name nil
           :side-mark nil
           :market-mark nil
           :context {:key-prefix "#" :field :mark :mark mark :value mark}
           :zero-total zero-total)))

(defn- vm-state
  [{:keys [other-encoding zero-total] :as scenario}]
  (let [{:keys [spot-data options]} (scenario-inputs scenario)
        zero-balance {:coin (str "+" other-encoding)
                      :token (+ 100000000 other-encoding)
                      :hold "0"
                      :total zero-total
                      :entryNtl "0"}]
    {:account-info {:selected-tab :outcomes}
     :active-market (:active-market options)
     :active-assets {:contexts (:active-contexts options)}
     :asset-selector (cond-> {:market-by-key {}}
                       (:selector-active-market options)
                       (assoc :active-market (:selector-active-market options)))
     :webdata2 {}
     :orders {:open-orders []
              :open-orders-snapshot []
              :open-orders-snapshot-by-dex {}
              :order-history []}
     :account {:mode :classic}
     :spot {:meta nil
            :clearinghouse-state (update-in (:clearinghouse-state spot-data) [:balances] conj zero-balance)}
     :perp-dex-clearinghouse {}}))

(deftest account-info-vm-enriches-held-outcome-rows-from-active-markets-and-contexts-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario vm-scenario-gen]
                  (outcome-contexts/reset-cache!)
                  (vm/reset-account-info-vm-cache!)
                  (let [view-model (vm/account-info-vm (vm-state scenario))
                        rows (:outcomes view-model)
                        [row] rows
                        mark (get-in scenario [:context :mark])]
                    (and (= 1 (count rows))
                         (= 1 (get-in view-model [:tab-counts :outcomes]))
                         (= market-title (:title row))
                         (= (expected-fallback-name (:side-index scenario)) (:side-name row))
                         (close? mark (:mark-price row))
                         (close? (* (:size scenario) mark) (:position-value row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tick-gen
  (gen/let [outcome-id outcome-id-gen
            tick-side (gen/elements [0 1])
            yes-mark positive-mark-gen
            no-mark positive-mark-gen
            tick-mark positive-mark-gen
            prev-day (gen/one-of [(gen/return nil) positive-mark-gen])]
    {:outcome-id outcome-id
     :tick-side tick-side
     :yes-mark yes-mark
     :no-mark no-mark
     :tick-mark tick-mark
     :prev-day prev-day}))

(defn- two-sided-market
  [{:keys [outcome-id yes-mark no-mark]}]
  (let [yes-coin (side-coin (* 10 outcome-id))
        no-coin (side-coin (inc (* 10 outcome-id)))]
    {:key (str "outcome:" outcome-id)
     :coin yes-coin
     :symbol market-title
     :market-type :outcome
     :mark yes-mark
     :markRaw (str yes-mark)
     :outcome-sides [{:coin yes-coin :side-index 0 :mark yes-mark :markRaw (str yes-mark)}
                     {:coin no-coin :side-index 1 :mark no-mark :markRaw (str no-mark)}]}))

(def ^:private market-price-fields
  [:mark :markRaw :prevDayRaw :change24h :change24hPct])

(defn- side-price
  [side]
  (select-keys side [:coin :side-index :mark :markRaw]))

(deftest active-asset-ctx-tick-patches-only-the-ticked-outcome-side-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [tick-side tick-mark prev-day] :as tick} tick-gen]
                  (let [market (two-sided-market tick)
                        state {:asset-selector {:markets [market]
                                                :market-by-key {(:key market) market}
                                                :market-index-by-key {(:key market) 0}}}
                        tick-coin (get-in market [:outcome-sides tick-side :coin])
                        next-state (market-live-projection/apply-active-asset-ctx-update
                                    state
                                    tick-coin
                                    (cond-> {:markPx (str tick-mark)}
                                      (some? prev-day) (assoc :prevDayPx (str prev-day))))
                        patched (get-in next-state [:asset-selector :market-by-key (:key market)])
                        listed (get-in next-state [:asset-selector :markets 0])
                        primary-tick? (= tick-coin (:coin market))
                        other-side (- 1 tick-side)
                        expected-ticked (assoc (side-price (get-in market [:outcome-sides tick-side]))
                                               :mark tick-mark
                                               :markRaw (str tick-mark))]
                    (and (= expected-ticked (side-price (get-in patched [:outcome-sides tick-side])))
                         (= expected-ticked (side-price (get-in listed [:outcome-sides tick-side])))
                         (= (get-in market [:outcome-sides other-side])
                            (get-in patched [:outcome-sides other-side]))
                         (if primary-tick?
                           (and (= tick-mark (:mark patched))
                                (= (str tick-mark) (:markRaw patched)))
                           (= (select-keys market market-price-fields)
                              (select-keys patched market-price-fields)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
