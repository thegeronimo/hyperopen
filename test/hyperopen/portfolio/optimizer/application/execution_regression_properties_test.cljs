(ns hyperopen.portfolio.optimizer.application.execution-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading :as trading-domain]
            [hyperopen.portfolio.optimizer.application.execution :as execution]))

(def ^:private coin "THIN")

(def ^:private instrument-id (str "perp:" coin))

(defn- plan-for
  [{:keys [side price quantity order-type]}]
  (execution/build-execution-plan
   {:scenario-id "scn_prop"
    :rebalance-preview
    {:rows [{:instrument-id instrument-id
             :instrument-type :perp
             :coin coin
             :status :ready
             :side side
             :price price
             :quantity quantity
             :delta-notional-usd (* (if (= :buy side) 1 -1) quantity price)}]}
    :execution-assumptions {:default-order-type order-type}}))

(defn- attempt-row
  [{:keys [sz-decimals book] :as spec}]
  (first (:rows (execution/build-execution-attempt
                 {:plan (plan-for spec)
                  :market-by-key {instrument-id {:coin coin
                                                 :market-type :perp
                                                 :asset-id 3
                                                 :szDecimals sz-decimals}}
                  :orderbooks (if book {coin book} {})}))))

(defn- wire-order
  [row]
  (get-in row [:request :action :orders 0]))

(def ^:private side-gen (gen/elements [:buy :sell]))

(defn- clearing-quantity
  "At least `quantity`, and enough whole units at `price` to clear the venue's
   minimum order value twice over, so pricing properties are not blocked by it."
  [quantity price]
  (max quantity (js/Math.ceil (/ (* 2 execution/min-order-notional-usd) price))))

(defn- clearing-price
  "At least `price`, and high enough that `size` floored to its lot still
   clears the minimum order value and the TWAP minimum: a size of at least one
   lot floors to no less than half of itself."
  [price size]
  (max price (/ (* 2 (max execution/min-order-notional-usd
                          trading-domain/twap-min-order-notional))
                size)))

(def ^:private log-uniform-size-gen
  (gen/fmap (fn [[mantissa exponent]] (* mantissa (js/Math.pow 10 exponent)))
            (gen/tuple (gen/double* {:min 1 :max 9.999 :infinite? false :NaN? false})
                       (gen/choose -6 6))))

(def ^:private mark-gen
  (gen/double* {:min 0.01 :max 100000 :infinite? false :NaN? false}))

(def ^:private canonical-wire-decimal-re #"^[0-9]+(\.[0-9]+)?$")

(defn- fraction-digits
  [text]
  (let [[_ fraction] (str/split text #"\." 2)]
    (count (or fraction ""))))

(deftest wire-size-floors-to-sz-decimals-or-blocks-below-one-lot-property-test
  (let [result
        (tc/quick-check
         150
         (prop/for-all [sz-decimals (gen/choose 0 8)
                        size log-uniform-size-gen
                        side side-gen
                        order-type (gen/elements [:market :limit :passive :twap])
                        price mark-gen]
           (let [lot (js/Math.pow 10 (- sz-decimals))
                 row (attempt-row {:sz-decimals sz-decimals :side side
                                   :price (clearing-price price size)
                                   :quantity size :order-type order-type})
                 wire-size (or (:s (wire-order row))
                               (get-in row [:request :action :twap :s]))
                 wire-number (when (string? wire-size) (js/parseFloat wire-size))]
             (cond
               (< size (* lot (- 1 1e-9)))
               (and (= :blocked (:status row))
                    (= :quantity-below-lot (:reason row))
                    (nil? (:request row)))

               (>= size (* lot (+ 1 1e-9)))
               (and (= :ready (:status row))
                    (string? wire-size)
                    (boolean (re-matches canonical-wire-decimal-re wire-size))
                    (<= (fraction-digits wire-size) sz-decimals)
                    (pos? wire-number)
                    (<= wire-number (* size (+ 1 1e-9)))
                    (< (- size wire-number) (* lot (+ 1 1e-9))))

               :else true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private filled-entry-gen
  (gen/fmap (fn [[total-sz avg-px oid]]
              {:filled {:totalSz (str total-sz) :avgPx (str avg-px) :oid oid}})
            (gen/tuple (gen/double* {:min 0.001 :max 1000 :infinite? false :NaN? false})
                       (gen/double* {:min 0.01 :max 1000 :infinite? false :NaN? false})
                       gen/nat)))

(def ^:private resting-entry-gen
  (gen/fmap (fn [oid] {:resting {:oid oid}}) gen/nat))

(def ^:private ok-status-entry-gen
  (gen/one-of [filled-entry-gen resting-entry-gen (gen/return "success")]))

(defn- ok-response
  [statuses singular?]
  {:status "ok"
   :response {:type "order"
              :data (if (and singular? (= 1 (count statuses)))
                      {:status (first statuses)}
                      {:statuses (vec statuses)})}})

(deftest settled-row-status-never-reads-resting-only-response-as-filled-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [statuses (gen/vector ok-status-entry-gen 0 4)
                        singular? gen/boolean]
           (let [resp (ok-response statuses singular?)
                 filled? (some #(and (map? %) (contains? % :filled)) statuses)
                 resting? (some #(and (map? %) (contains? % :resting)) statuses)
                 settled (execution/settled-row-status resp)]
             (and (execution/response-ok? resp)
                  (cond
                    filled? (= :submitted settled)
                    resting? (= :resting settled)
                    :else (= :submitted settled))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private ledger-status-gen
  (gen/elements [:submitted :resting :failed :blocked :skipped]))

(defn- status-rows
  [statuses]
  (mapv (fn [status] {:status status}) statuses))

(deftest final-ledger-status-resting-orders-never-read-as-executed-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [statuses (gen/vector ledger-status-gen 0 30)]
           (let [by (frequencies statuses)
                 filled (get by :submitted 0)
                 resting (get by :resting 0)
                 failed (get by :failed 0)
                 status (execution/final-ledger-status (status-rows statuses))]
             (and (if (pos? resting) (not= :executed status) true)
                  (if (and (zero? failed) (pos? resting)) (= :resting status) true)
                  (if (and (zero? failed) (pos? filled) (zero? resting))
                    (= :executed status)
                    true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest final-ledger-status-ignores-blocked-exclusions-property-test
  (let [non-blocked-gen (gen/vector (gen/elements [:submitted :resting :failed :skipped]) 0 12)
        result
        (tc/quick-check
         200
         (prop/for-all [base non-blocked-gen
                        blocked-count (gen/choose 0 18)
                        shuffle-seed gen/nat]
           (let [blocked (repeat blocked-count :blocked)
                 mixed (->> (concat base blocked)
                            (map-indexed vector)
                            (sort-by (fn [[i _]] (mod (* (inc i) (+ 7 shuffle-seed)) 31)))
                            (mapv second))
                 by (frequencies base)
                 accepted (+ (get by :submitted 0) (get by :resting 0))
                 failed (get by :failed 0)
                 with-blocked (execution/final-ledger-status (status-rows mixed))
                 without-blocked (execution/final-ledger-status (status-rows base))]
             (and (= (= :partially-executed with-blocked)
                     (and (pos? failed) (pos? accepted)))
                  (if (or (pos? accepted) (pos? failed))
                    (= with-blocked without-blocked)
                    true)
                  (if (and (zero? failed) (pos? accepted))
                    (not (contains? #{:partially-executed :failed :blocked} with-blocked))
                    true)
                  (if (and (zero? accepted) (zero? failed) (pos? blocked-count))
                    (= :blocked with-blocked)
                    true)
                  (if (and (zero? accepted) (zero? failed) (zero? blocked-count))
                    (= :no-op with-blocked)
                    true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- approx=
  [a b]
  (<= (js/Math.abs (- a b)) (* 1e-9 (max 1 (js/Math.abs a) (js/Math.abs b)))))

(deftest realized-fill-slippage-scales-with-filled-size-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [side side-gen
                        price (gen/double* {:min 0.01 :max 1000 :infinite? false :NaN? false})
                        avg-factor (gen/double* {:min 0.9 :max 1.1 :infinite? false :NaN? false})
                        intended-notional (gen/double* {:min 1 :max 1000000 :infinite? false :NaN? false})
                        filled-fraction (gen/double* {:min 0.001 :max 1 :infinite? false :NaN? false})]
           (let [intended-qty (/ intended-notional price)
                 total-sz (* intended-qty filled-fraction)
                 avg-px (* price avg-factor)
                 row {:side side
                      :price price
                      :delta-notional-usd (* (if (= :buy side) 1 -1) intended-notional)}
                 fill-resp (fn [sz]
                             (ok-response [{:filled {:totalSz (str sz) :avgPx (str avg-px) :oid 1}}]
                                          false))
                 realized (execution/realized-fill row (fill-resp total-sz))
                 doubled (execution/realized-fill row (fill-resp (* 2 total-sz)))
                 bps (:slippage-bps realized)
                 usd (:slippage-usd realized)]
             (and (approx= avg-px (:avg-px realized))
                  (number? bps)
                  (approx= usd (* total-sz price (/ bps 10000)))
                  (approx= (* 2 usd) (:slippage-usd doubled))
                  (<= (js/Math.abs usd)
                      (+ 1e-9 (* intended-notional (/ (js/Math.abs bps) 10000))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private live-statuses #{:submitted :resting})

(defn- ledger-rows
  [statuses]
  (vec (map-indexed (fn [i status]
                      {:row-id (str "perp:A" i)
                       :instrument-id (str "perp:A" i)
                       :status status
                       :delta-notional-usd (* (inc i) 10)})
                    statuses)))

(deftest resume-plan-never-rearms-or-leaks-live-rows-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [statuses (gen/vector ledger-status-gen 0 20)]
           (let [ledger {:rows (ledger-rows statuses)}
                 plan (execution/build-resume-plan {:scenario-id "scn" :summary {}} ledger)
                 rows (:rows plan)
                 {:keys [ready-count blocked-count skipped-count]} (:summary plan)]
             (and (= (count statuses) (count rows))
                  (= (count statuses) (+ ready-count blocked-count skipped-count))
                  (= ready-count (count (filter #{:failed} statuses)))
                  (every? (fn [[status row]]
                            (if (contains? live-statuses status)
                              (and (= :skipped (:status row))
                                   (keyword? (:reason row)))
                              true))
                          (map vector statuses rows))
                  (not-any? #(contains? live-statuses (:status %)) rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest restaged-plan-drops-every-live-ledger-row-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [ledger-statuses (gen/vector ledger-status-gen 1 15)
                        factor (gen/elements [0.25 0.5 0.75])]
           (let [plan-rows (mapv (fn [row]
                                   (assoc row :status :ready :quantity 2
                                          :delta-notional-usd 1000
                                          :intent {:quantity 2}))
                                 (ledger-rows ledger-statuses))
                 ledger-rows* (mapv #(assoc %1 :status %2) plan-rows ledger-statuses)
                 live-ids (set (keep #(when (contains? live-statuses (:status %)) (:row-id %))
                                     ledger-rows*))
                 restaged (execution/build-restaged-plan {:rows plan-rows :summary {}}
                                                         {:rows ledger-rows*}
                                                         factor)
                 kept-ids (set (map :row-id (:rows restaged)))]
             (and (empty? (filter live-ids kept-ids))
                  (= kept-ids (set (remove live-ids (map :row-id plan-rows))))
                  (= (count (filter #{:failed :blocked} ledger-statuses))
                     (get-in restaged [:summary :ready-count]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private digits-gen
  (fn [min-len max-len]
    (gen/fmap #(apply str %)
              (gen/vector (gen/elements (seq "0123456789")) min-len max-len))))

(def ^:private exchange-price-text-gen
  (gen/let [whole (gen/one-of [(gen/return "0")
                               (gen/fmap (fn [[lead rest]] (str lead rest))
                                         (gen/tuple (gen/elements (seq "123456789"))
                                                    (digits-gen 0 5)))])
            fraction (gen/one-of [(gen/return nil) (digits-gen 1 10)])]
    (if fraction (str whole "." fraction) whole)))

(defn- rejection-response
  [message]
  {:status "ok"
   :response {:type "order" :data {:statuses [{:error message}]}}})

(deftest post-only-cross-bbo-recovers-exact-touch-strings-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [bid exchange-price-text-gen
                        ask exchange-price-text-gen
                        asset (gen/choose 0 20000)
                        other-error (gen/elements ["Insufficient margin to place order."
                                                   "Order must have minimum value of $10."
                                                   "Order could not immediately match against any resting orders."])]
           (let [message (str "Post only order would have immediately matched, bbo was "
                              bid "@" ask ". asset=" asset)]
             (and (= {:bid bid :ask ask}
                     (execution/post-only-cross-bbo (rejection-response message)))
                  (nil? (execution/post-only-cross-bbo (rejection-response other-error)))
                  (nil? (execution/post-only-cross-bbo (ok-response [{:resting {:oid 1}}] false)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private wire-order-gen
  (gen/let [a (gen/choose 0 20000)
            b gen/boolean
            p exchange-price-text-gen
            s exchange-price-text-gen
            r gen/boolean
            tif (gen/elements ["Alo" "Gtc" "Ioc"])]
    {:a a :b b :p p :s s :r r :t {:limit {:tif tif}}}))

(deftest reprice-post-only-action-rests-at-own-side-touch-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [orders (gen/vector wire-order-gen 1 3)
                        bid exchange-price-text-gen
                        ask exchange-price-text-gen]
           (let [action {:type "order" :orders orders :grouping "na"}
                 repriced (execution/reprice-post-only-action action {:bid bid :ask ask})
                 order (first orders)
                 repriceable? (and (= 1 (count orders))
                                   (= "Alo" (get-in order [:t :limit :tif])))]
             (if repriceable?
               (= (assoc-in action [:orders 0 :p] (if (:b order) bid ask))
                  repriced)
               (nil? repriced)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private grid-price-gen
  (gen/fmap (fn [[k j]] (/ k (js/Math.pow 10 j)))
            (gen/tuple (gen/choose 1000 90000) (gen/choose 0 5))))

(def ^:private spread-book-gen
  (gen/let [k (gen/choose 1000 90000)
            j (gen/choose 0 5)
            ticks (gen/choose 1 9999)]
    (let [scale (js/Math.pow 10 j)]
      {:bid (/ k scale) :ask (/ (+ k ticks) scale)})))

(defn- level
  [shape price]
  (case shape
    :px {:px (str price)}
    :px-num {:px-num price}
    :price {:price (str price)}
    :p {:p (str price)}))

(defn- book
  [{:keys [bid ask]} shape layout]
  (case layout
    :render {:render (cond-> {}
                       bid (assoc :best-bid (level shape bid))
                       ask (assoc :best-ask (level shape ask)))}
    :ladder {:bids (if bid [(level shape bid)] [])
             :asks (if ask [(level shape ask)] [])}))

(def ^:private level-shape-gen (gen/elements [:px :px-num :price :p]))

(def ^:private layout-gen (gen/elements [:render :ladder]))

(deftest passive-order-rests-at-own-side-touch-and-never-crosses-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [side side-gen
                        touch spread-book-gen
                        mark-factor (gen/double* {:min 0.5 :max 1.5 :infinite? false :NaN? false})
                        shape level-shape-gen
                        layout layout-gen
                        quantity (gen/choose 1 1000)]
           (let [{:keys [bid ask]} touch
                 mark (* mark-factor (/ (+ bid ask) 2))
                 row (attempt-row {:sz-decimals 0 :side side :price mark
                                   :quantity (clearing-quantity quantity mark)
                                   :order-type :passive
                                   :book (book touch shape layout)})
                 order (wire-order row)
                 price (js/parseFloat (:p order))]
             (and (= "Alo" (get-in order [:t :limit :tif]))
                  (if (= :buy side)
                    (and (= price bid) (< price ask))
                    (and (= price ask) (> price bid)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest passive-order-falls-back-to-mark-without-a-usable-book-property-test
  (let [result
        (tc/quick-check
         150
         (prop/for-all [side side-gen
                        mark grid-price-gen
                        touch (gen/one-of [(gen/return nil)
                                           (gen/fmap (fn [{:keys [bid ask]}] {:bid ask :ask bid})
                                                     spread-book-gen)
                                           (gen/fmap (fn [p] {:bid p :ask p}) grid-price-gen)
                                           (gen/fmap (fn [p] {:bid p}) grid-price-gen)
                                           (gen/fmap (fn [p] {:ask p}) grid-price-gen)])
                        shape level-shape-gen
                        layout layout-gen]
           (let [row (attempt-row {:sz-decimals 0 :side side :price mark
                                   :quantity (clearing-quantity 5 mark)
                                   :order-type :passive
                                   :book (when touch (book touch shape layout))})
                 price (js/parseFloat (:p (wire-order row)))]
             (= price mark))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private market-pad
  (/ trading-domain/default-market-slippage-pct 100))

(deftest market-order-price-crosses-opposite-touch-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [side side-gen
                        touch (gen/one-of [spread-book-gen
                                           (gen/fmap (fn [{:keys [bid ask]}] {:bid ask :ask bid})
                                                     spread-book-gen)
                                           (gen/fmap (fn [p] {:bid p}) grid-price-gen)
                                           (gen/fmap (fn [p] {:ask p}) grid-price-gen)
                                           (gen/return nil)])
                        mark-factor (gen/double* {:min 0.5 :max 1.5 :infinite? false :NaN? false})
                        anchor grid-price-gen
                        shape level-shape-gen
                        layout layout-gen
                        quantity (gen/choose 1 1000)]
           (let [{:keys [bid ask]} touch
                 mark (* mark-factor anchor)
                 row (attempt-row {:sz-decimals 0 :side side :price mark
                                   :quantity (clearing-quantity quantity mark)
                                   :order-type :market
                                   :book (when touch (book touch shape layout))})
                 order (wire-order row)
                 price (js/parseFloat (:p order))
                 reference (if (= :buy side) (or ask mark) (or bid mark))]
             (and (= "Ioc" (get-in order [:t :limit :tif]))
                  (js/isFinite price)
                  (pos? price)
                  (if (= :buy side)
                    (and (> price reference)
                         (<= price (* reference (+ 1 market-pad) (+ 1 1e-12))))
                    (and (< price reference)
                         (>= price (* reference (- 1 market-pad) (- 1 1e-3)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
