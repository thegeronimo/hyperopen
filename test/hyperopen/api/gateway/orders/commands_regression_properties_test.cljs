(ns hyperopen.api.gateway.orders.commands-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.api.gateway.orders.commands :as commands]
            [hyperopen.schema.order-request-contracts :as contracts]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]))

(defn- decimal-text
  [mantissa scale]
  (let [digits (str mantissa)]
    (if (zero? scale)
      digits
      (let [padded (str (apply str (repeat (max 0 (- (inc scale) (count digits))) "0")) digits)
            split-at* (- (count padded) scale)]
        (str (subs padded 0 split-at*) "." (subs padded split-at*))))))

(def ^:private price-text-gen
  (gen/fmap (fn [[mantissa scale]] (decimal-text mantissa scale))
            (gen/tuple (gen/choose 1 99999999)
                       (gen/choose 0 8))))

(def ^:private size-text-gen
  "Sizes of at least one whole unit, so at least one lot at the 0-2 size
   decimals these properties use: a smaller size floors to zero and sends no
   order, which the wire-size tests cover."
  (gen/bind (gen/choose 0 3)
            (fn [scale]
              (gen/fmap #(decimal-text % scale)
                        (gen/choose (js/Math.pow 10 scale) 100000)))))

(defn- parse-text
  [text]
  (js/parseFloat text))

(defn- max-price-decimals
  [market-type sz-decimals]
  (max 0 (- (if (= :spot market-type) 8 6) sz-decimals)))

(defn- tick-representable?
  [value max-decimals]
  (>= (* value (js/Math.pow 10 max-decimals)) (- 1 1e-9)))

(defn- fraction-digit-count
  [text]
  (let [[_ fraction] (str/split text #"\." 2)]
    (count (or fraction ""))))

(defn- significant-digit-count
  [text]
  (-> text
      (str/replace "." "")
      (str/replace #"^0+" "")
      (str/replace #"0+$" "")
      count))

(defn- truncation-step
  [value max-decimals]
  (max (js/Math.pow 10 (- max-decimals))
       (js/Math.pow 10 (- (js/Math.floor (/ (js/Math.log value) js/Math.LN10)) 4))))

(defn- integer-value?
  [value]
  (== value (js/Math.trunc value)))

(defn- canonical-truncation-of?
  [wire-text input-value max-decimals]
  (and (string? wire-text)
       (some? (re-matches #"\d+(\.\d+)?" wire-text))
       (let [wire-value (parse-text wire-text)]
         (and (<= (fraction-digit-count wire-text) max-decimals)
              (pos? wire-value)
              (or (integer-value? input-value)
                  (and (<= wire-value input-value)
                       (<= (significant-digit-count wire-text) 5)
                       (< (- input-value wire-value)
                          (* (truncation-step input-value max-decimals) (+ 1 1e-9)))))))))

(defn- wire-prices-are-strings?
  [order]
  (and (string? (:p order))
       (if-let [trigger (:trigger (:t order))]
         (string? (:triggerPx trigger))
         true)))

(defn- market-context
  [market-type sz-decimals]
  (case market-type
    :spot {:active-asset "PURR/USDC"
           :asset-idx 10000
           :market {:market-type :spot :szDecimals sz-decimals :asset-id 10000}}
    :outcome {:active-asset "#10"
              :asset-idx 100000010
              :market {:market-type :outcome :coin "#10" :szDecimals sz-decimals}}
    {:active-asset "MON"
     :asset-idx 215
     :market {:market-type :perp :szDecimals sz-decimals}}))

(def ^:private tpsl-leg-gen
  (gen/hash-map :enabled? gen/boolean
                :trigger price-text-gen
                :limit (gen/one-of [(gen/return "") price-text-gen])
                :is-market gen/boolean))

(defn- leg-order-price-value
  [leg]
  (parse-text (if (str/blank? (:limit leg)) (:trigger leg) (:limit leg))))

(defn- leg-representable?
  [leg max-decimals]
  (and (tick-representable? (parse-text (:trigger leg)) max-decimals)
       (tick-representable? (leg-order-price-value leg) max-decimals)))

(defn- tpsl-order-matches-leg?
  [order leg tpsl-label max-decimals]
  (and (= tpsl-label (get-in order [:t :trigger :tpsl]))
       (true? (:r order))
       (canonical-truncation-of? (get-in order [:t :trigger :triggerPx])
                                 (parse-text (:trigger leg))
                                 max-decimals)
       (canonical-truncation-of? (:p order)
                                 (leg-order-price-value leg)
                                 max-decimals)))

(deftest position-tpsl-orders-carry-canonical-string-prices-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [sz-decimals (gen/choose 0 5)
                        market-type (gen/elements [:perp :spot])
                        side (gen/elements [:buy :sell])
                        size size-text-gen
                        tp tpsl-leg-gen
                        sl tpsl-leg-gen]
           (let [max-decimals (max-price-decimals market-type sz-decimals)
                 form {:size size :tp tp :sl sl}
                 orders (commands/build-tpsl-orders 7 side form (market-context market-type sz-decimals))
                 enabled-legs (cond-> []
                                (:enabled? tp) (conj [tp "tp"])
                                (:enabled? sl) (conj [sl "sl"]))
                 all-representable? (every? (fn [[leg _]] (leg-representable? leg max-decimals))
                                            enabled-legs)]
             (if all-representable?
               (and (= (count enabled-legs) (count orders))
                    (every? true?
                            (map (fn [order [leg label]]
                                   (tpsl-order-matches-leg? order leg label max-decimals))
                                 orders
                                 enabled-legs)))
               (every? wire-prices-are-strings? orders)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private standard-order-types
  [:limit :market :stop-market :stop-limit :take-market :take-limit])

(defn- expected-price-source
  [order-type price trigger]
  (if (contains? #{:stop-market :take-market} order-type)
    (or price trigger)
    price))

(deftest standard-order-wire-prices-are-canonical-truncations-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [sz-decimals (gen/choose 0 5)
                        market-type (gen/elements [:perp :spot])
                        order-type (gen/elements standard-order-types)
                        side (gen/elements [:buy :sell])
                        size size-text-gen
                        price-text price-text-gen
                        trigger-text price-text-gen]
           (let [max-decimals (max-price-decimals market-type sz-decimals)
                 price (parse-text price-text)
                 trigger (parse-text trigger-text)
                 request (commands/build-order-action (market-context market-type sz-decimals)
                                                      {:type order-type
                                                       :side side
                                                       :size size
                                                       :price price-text
                                                       :trigger-px trigger-text})
                 order (get-in request [:orders 0])
                 trigger-order? (contains? #{:stop-market :stop-limit :take-market :take-limit} order-type)
                 representable? (and (tick-representable? price max-decimals)
                                     (or (not trigger-order?)
                                         (tick-representable? trigger max-decimals)))]
             (if representable?
               (and (canonical-truncation-of? (:p order)
                                              (expected-price-source order-type price trigger)
                                              max-decimals)
                    (or (not trigger-order?)
                        (canonical-truncation-of? (get-in order [:t :trigger :triggerPx])
                                                  trigger
                                                  max-decimals)))
               (every? wire-prices-are-strings? (:orders request))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- position-tpsl-modal
  [signed-size tp-price sl-price]
  (-> (position-tpsl/from-position-row
       (fixtures/sample-position-row "MON" 10 signed-size))
      (assoc :tp-price tp-price
             :sl-price sl-price
             :mark-price 0
             :entry-price 0)))

(deftest position-tpsl-submit-uses-position-grouping-and-market-precision-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [sz-decimals (gen/choose 0 5)
                        size size-text-gen
                        long? gen/boolean
                        tp-price (gen/one-of [(gen/return "") price-text-gen])
                        sl-price (gen/one-of [(gen/return "") price-text-gen])]
           (let [max-decimals (max-price-decimals :perp sz-decimals)
                 state {:asset-selector {:market-by-key {"perp:MON"
                                                         {:coin "MON"
                                                          :market-type :perp
                                                          :szDecimals sz-decimals
                                                          :asset-id 215}}}}
                 modal (position-tpsl-modal (str (when-not long? "-") size) tp-price sl-price)
                 submitted (position-tpsl/prepare-submit state modal)
                 enabled-prices (remove str/blank? [tp-price sl-price])
                 orders (get-in submitted [:request :action :orders])
                 expect-ok? (and (seq enabled-prices)
                                 (every? #(tick-representable? (parse-text %) max-decimals)
                                         enabled-prices))]
             (if expect-ok?
               (and (true? (:ok? submitted))
                    (= "positionTpsl" (get-in submitted [:request :action :grouping]))
                    (= (count enabled-prices) (count orders))
                    (every? true?
                            (map (fn [order price-text]
                                   (and (canonical-truncation-of? (:p order) (parse-text price-text) max-decimals)
                                        (canonical-truncation-of? (get-in order [:t :trigger :triggerPx])
                                                                  (parse-text price-text)
                                                                  max-decimals)))
                                 orders
                                 enabled-prices)))
               (if (seq enabled-prices)
                 (or (false? (:ok? submitted))
                     (and (= "positionTpsl" (get-in submitted [:request :action :grouping]))
                          (every? wire-prices-are-strings? orders)))
                 (false? (:ok? submitted)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private whole-price-text-gen
  (gen/fmap (fn [[mantissa scale]] (decimal-text mantissa scale))
            (gen/tuple (gen/choose 100 9999999)
                       (gen/choose 0 2))))

(def ^:private reduce-only-flag-gen
  (gen/elements [true false nil]))

(defn- expected-wire-reduce-only
  [market-type reduce-only]
  (if (= :perp market-type)
    (boolean reduce-only)
    false))

(deftest standard-orders-always-carry-boolean-reduce-only-in-wire-order-property-test
  (let [result
        (tc/quick-check
         200
         (prop/for-all [market-type (gen/elements [:perp :spot :outcome])
                        sz-decimals (gen/choose 0 2)
                        order-type (gen/elements standard-order-types)
                        side (gen/elements [:buy :sell])
                        size size-text-gen
                        price whole-price-text-gen
                        trigger whole-price-text-gen
                        reduce-only reduce-only-flag-gen]
           (let [request (commands/build-order-request (market-context market-type sz-decimals)
                                                       {:type order-type
                                                        :side side
                                                        :size size
                                                        :price price
                                                        :trigger-px trigger
                                                        :reduce-only reduce-only})
                 orders (:orders request)]
             (and (seq orders)
                  (contracts/standard-order-request-valid? request)
                  (every? (fn [order]
                            (and (= [:a :b :p :s :r :t] (vec (keys order)))
                                 (boolean? (:r order))
                                 (= (expected-wire-reduce-only market-type reduce-only)
                                    (:r order))))
                          orders)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest scale-legs-always-carry-boolean-reduce-only-property-test
  (let [result
        (tc/quick-check
         150
         (prop/for-all [market-type (gen/elements [:perp :spot :outcome])
                        sz-decimals (gen/choose 0 2)
                        side (gen/elements [:buy :sell])
                        leg-count (gen/choose 2 5)
                        reduce-only reduce-only-flag-gen
                        post-only gen/boolean]
           (let [request (commands/build-order-request (market-context market-type sz-decimals)
                                                       {:type :scale
                                                        :side side
                                                        :size "100"
                                                        :reduce-only reduce-only
                                                        :post-only post-only
                                                        :scale {:start "100"
                                                                :end "90"
                                                                :count leg-count
                                                                :skew "1.00"}})
                 direct-legs (commands/build-scale-orders 5
                                                          side
                                                          {:size 100 :count leg-count :skew 1 :sz-decimals sz-decimals}
                                                          "100"
                                                          "90"
                                                          reduce-only
                                                          post-only)]
             (and (= leg-count (count (:orders request)))
                  (contracts/scale-request-valid? request)
                  (every? (fn [order]
                            (and (= [:a :b :p :s :r :t] (vec (keys order)))
                                 (= (expected-wire-reduce-only market-type reduce-only)
                                    (:r order))))
                          (:orders request))
                  (seq direct-legs)
                  (every? #(= (boolean reduce-only) (:r %)) direct-legs)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- corrupt-reduce-only
  [order corruption]
  (case corruption
    :missing (dissoc order :r)
    :nil (assoc order :r nil)
    :text (assoc order :r "false")))

(deftest order-contract-rejects-missing-or-non-boolean-reduce-only-property-test
  (let [result
        (tc/quick-check
         150
         (prop/for-all [market-type (gen/elements [:perp :spot :outcome])
                        order-type (gen/elements standard-order-types)
                        side (gen/elements [:buy :sell])
                        price whole-price-text-gen
                        reduce-only reduce-only-flag-gen
                        corruption (gen/elements [:missing :nil :text])]
           (let [request (commands/build-order-request (market-context market-type 0)
                                                       {:type order-type
                                                        :side side
                                                        :size "3"
                                                        :price price
                                                        :trigger-px price
                                                        :reduce-only reduce-only})
                 corrupted-orders (mapv #(corrupt-reduce-only % corruption) (:orders request))
                 corrupted (-> request
                               (assoc :orders corrupted-orders)
                               (assoc-in [:action :orders] corrupted-orders))]
             (and (contracts/standard-order-request-valid? request)
                  (not (contracts/standard-order-request-valid? corrupted))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
