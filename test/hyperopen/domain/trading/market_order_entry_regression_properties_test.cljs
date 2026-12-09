(ns hyperopen.domain.trading.market-order-entry-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.domain.market.instrument :as instrument]
            [hyperopen.domain.trading.core :as core]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.state.trading :as trading]
            [hyperopen.trading.order-form-transitions :as transitions]
            [hyperopen.views.trade.order-form-controls :as controls]))

(defn- pow10 [n]
  (js/Math.pow 10 n))

(defn- fraction-digit-count [s]
  (if-let [idx (str/index-of s ".")]
    (- (count s) idx 1)
    0))

(def ^:private float-forgiveness-relative-overshoot 3e-12)

(def ^:private double-spacing-relative-allowance (* 2 js/Number.EPSILON))

(def ^:private reference-price-gen
  (gen/one-of
   [(gen/fmap (fn [[mantissa exponent]]
                (* mantissa (pow10 exponent)))
              (gen/tuple (gen/double* {:min 1 :max 9.999 :NaN? false :infinite? false})
                         (gen/choose -4 5)))
    (gen/fmap (fn [n] (/ n 100)) (gen/choose 1 20000))
    (gen/choose 1 200000)]))

(def ^:private account-value 1000000)

(def ^:private default-ticket-leverage 20)

(def ^:private order-value-input-gen
  (gen/one-of
   [(gen/fmap (fn [cents] [:order-value cents])
              (gen/large-integer* {:min 1 :max 100000000}))
    (gen/fmap (fn [text] [:unusable text])
              (gen/elements ["" "   " "0" "0.00" "abc" "-5"]))]))

(def ^:private order-value-case-gen
  (gen/hash-map :decimals (gen/choose 0 8)
                :price reference-price-gen
                :input order-value-input-gen
                :order-type (gen/elements [:limit :market])
                :side (gen/elements [:buy :sell])))

(defn- order-value-state [{:keys [decimals price order-type side]}]
  {:active-asset "BTC"
   :active-market {:coin "BTC" :market-type :perp :szDecimals decimals :maxLeverage 40}
   :orderbooks {"BTC" {:bids [{:px (str price) :sz "1"}]
                       :asks [{:px (str price) :sz "1"}]}}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue (str account-value)
                                                   :totalMarginUsed "0"}}}
   :order-form (cond-> (assoc (trading/default-order-form)
                              :type order-type
                              :side side
                              :size "3"
                              :size-percent 50)
                 (= :limit order-type) (assoc :price (str price)))
   :order-form-ui (assoc (trading/default-order-form-ui) :size-input-mode :quote)})

(defn- truncated-size? [requested decimals size-text]
  (let [tick (pow10 (- decimals))
        size (core/parse-num size-text)]
    (cond
      (< requested (* tick (- 1 1e-9))) (= "" size-text)
      (< requested (* tick (+ 1 1e-9))) true
      :else (and (string? size-text)
                 (<= (fraction-digit-count size-text) decimals)
                 (pos? size)
                 (<= size (* requested (+ 1 float-forgiveness-relative-overshoot)))
                 (< (- requested size) (+ (* tick (+ 1 1e-9))
                                          (* requested double-spacing-relative-allowance)))))))

(defn- percent-of-capacity [size-text price]
  (let [size (core/parse-num size-text)]
    (if (and (number? size) (pos? size))
      (min 100 (/ (* 100 size price) (* account-value default-ticket-leverage)))
      0)))

(defn- percent-matches? [expected actual]
  (let [actual* (core/parse-num actual)]
    (and (number? actual*)
         (<= (js/Math.abs (- actual* expected)) (* 1e-9 (max 1 expected))))))

(deftest order-value-input-truncates-base-size-and-syncs-percent-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [decimals price input] :as value-case} order-value-case-gen]
                  (let [[kind value] input
                        input-text (if (= :order-value kind) (.toFixed (/ value 100) 2) value)
                        transition (transitions/set-order-size-display (order-value-state value-case)
                                                                      input-text)
                        size-text (get-in transition [:order-form :size])
                        size-percent (get-in transition [:order-form :size-percent])]
                    (and (= input-text (get-in transition [:order-form-ui :size-display]))
                         (if (= :order-value kind)
                           (and (truncated-size? (/ (/ value 100) price) decimals size-text)
                                (percent-matches? (percent-of-capacity size-text price) size-percent))
                           (and (= "" size-text)
                                (percent-matches? 0 size-percent)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private book-price-gen
  (gen/fmap (fn [n] (/ n 100)) (gen/choose 1 2000000)))

(def ^:private shuffled-book-gen
  (gen/bind (gen/tuple (gen/vector book-price-gen 0 6)
                       (gen/vector book-price-gen 0 6))
            (fn [[bid-prices ask-prices]]
              (gen/tuple (gen/return bid-prices)
                         (gen/return ask-prices)
                         (gen/shuffle (mapv (fn [px] {:px (str px) :sz "1"}) bid-prices))
                         (gen/shuffle (mapv (fn [px] {:px (str px) :sz "1"}) ask-prices))))))

(defn- mid-ticket-state [bids asks side size-percent]
  {:active-asset "BTC"
   :active-market {:coin "BTC" :market-type :perp :szDecimals 4 :maxLeverage 40}
   :orderbooks {"BTC" {:bids bids :asks asks}}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue (str account-value)
                                                   :totalMarginUsed "0"}}}
   :order-form (assoc (trading/default-order-form)
                      :type :limit
                      :side side
                      :price ""
                      :size "7"
                      :size-percent size-percent)
   :order-form-ui (assoc (trading/default-order-form-ui) :size-input-source :percent)})

(defn- tick-valid-mid?
  "`text` is the midpoint `expected` cut down to a price the venue accepts: at
   most `decimals` places and five significant figures, never above the
   midpoint and less than one tick or significant step below it. nil only when
   the midpoint is under one tick."
  [text expected decimals]
  (let [tick (js/Math.pow 10 (- decimals))
        px (some-> text core/parse-num)]
    (if (number? px)
      (and (<= px (* expected (+ 1 1e-12)))
           (< (- expected px) (+ (max tick (* expected 1e-4)) (* expected 1e-12))))
      (< expected tick))))

(deftest set-order-price-to-mid-uses-true-book-midpoint-or-leaves-price-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[bid-prices ask-prices bids asks] shuffled-book-gen
                               side (gen/elements [:buy :sell])
                               size-percent (gen/choose 1 100)]
                  (let [state (mid-ticket-state bids asks side size-percent)
                        mid-available? (:mid-available? (trading/order-price-policy state (trading/order-form-draft state)))
                        transition (transitions/set-order-price-to-mid state)
                        price-text (get-in transition [:order-form :price])]
                    (if (and (seq bid-prices) (seq ask-prices))
                      (let [expected (/ (+ (apply max bid-prices) (apply min ask-prices)) 2)
                            price (core/parse-num price-text)]
                        (and (true? mid-available?)
                             (number? price)
                             (tick-valid-mid? price-text expected 2)
                             (truncated-size? (/ (* account-value default-ticket-leverage (/ size-percent 100)) price)
                                              4
                                              (get-in transition [:order-form :size]))))
                      (and (false? mid-available?)
                           (= "" price-text)
                           (= "7" (get-in transition [:order-form :size])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private submit-status-gen
  (gen/one-of
   [(gen/return [:ok "success"])
    (gen/fmap (fn [oid] [:ok {:resting {:oid oid}}]) gen/nat)
    (gen/fmap (fn [oid] [:ok {:filled {:totalSz "1" :avgPx "10" :oid oid}}]) gen/nat)
    (gen/elements [[:error {:error "Insufficient margin"}]
                   [:error {:error {:message "Order price too far from oracle"}}]])]))

(def ^:private submit-response-case-gen
  (gen/hash-map :top-level-ok? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
                :shape (gen/elements [:statuses :statuses :status])
                :tagged (gen/vector submit-status-gen 1 4)))

(defn- submit-response [{:keys [top-level-ok? shape tagged]}]
  {:status (if top-level-ok? "ok" "err")
   :response {:data (if (= :status shape)
                      {:status (second (first tagged))}
                      {:statuses (mapv second tagged)})}})

(defn- status-error-message [[kind entry]]
  (when (= :error kind)
    (let [error-value (:error entry)]
      (if (map? error-value) (:message error-value) error-value))))

(defn- expected-submit-effects [{:keys [top-level-ok? shape tagged]}]
  (let [entries (if (= :status shape) (take 1 tagged) tagged)
        numbered-errors (keep-indexed (fn [idx tagged-entry]
                                        (when-let [message (status-error-message tagged-entry)]
                                          [(inc idx) message]))
                                      entries)
        success-count (- (count entries) (count numbered-errors))]
    (cond
      (not top-level-ok?)
      {:toast-kind :error
       :refreshed? false
       :headline "Order not placed"
       :runtime-error "exchange rejected"
       :detail-mentions ["exchange rejected"]}

      (empty? numbered-errors)
      {:toast-kind :success :refreshed? true :runtime-error nil}

      :else
      {:toast-kind :error
       :refreshed? (pos? success-count)
       :headline (if (pos? success-count) "Order partially placed" "Order not placed")
       :runtime-error (str/join "; " (map (fn [[position message]]
                                            (str "Order " position ": " message))
                                          numbered-errors))
       :detail-mentions (mapv second numbered-errors)})))

(defn- observed-submit-effects [store {:keys [detail-mentions]}]
  (let [{:keys [toasts dispatched refreshed]} (::recorded @store)
        [toast-kind toast-payload] (last toasts)]
    (cond-> {:toast-kind toast-kind
             :refreshed? (boolean (and (seq refreshed)
                                       (some #{[[:actions/refresh-order-history]]} dispatched)))
             :runtime-error (get-in @store [:order-form-runtime :error])}
      (= :error toast-kind) (assoc :headline (:headline toast-payload)
                                   :detail-mentions (filterv #(str/includes? (str (:detail toast-payload)) %)
                                                             detail-mentions)))))

(defn- sync-thenable [value]
  #js {:then (fn [on-success]
               (let [result (on-success value)]
                 (if (and (some? result) (fn? (.-then result)))
                   result
                   (sync-thenable result))))
       :catch (fn [_] (sync-thenable value))})

(defn- submit-case-effects [submit-case]
  (let [store (atom {:wallet {:address "0xabc" :agent {:status :ready}}
                     :order-form {}
                     :order-form-runtime {:submitting? false :error nil}
                     :ui {:toast nil}
                     ::recorded {:toasts [] :dispatched [] :refreshed []}})
        deps {:dispatch! (fn [store* _ actions]
                           (swap! store* update-in [::recorded :dispatched] conj actions))
              :exchange-response-error (fn [_] "exchange rejected")
              :runtime-error-message str
              :show-toast! (fn [store* kind payload]
                             (swap! store* update-in [::recorded :toasts] conj [kind payload]))}
        expected (expected-submit-effects submit-case)]
    (with-redefs [trading-api/submit-order!
                  (fn [& _] (sync-thenable (submit-response submit-case)))
                  order-effects/run-pre-submit-actions!
                  (fn [& _] (sync-thenable {:ok? true}))
                  order-effects/refresh-account-surfaces-after-order-mutation!
                  (fn [store* address & _]
                    (swap! store* update-in [::recorded :refreshed] conj address))]
      (order-effects/api-submit-order deps nil store {:action {:type "order" :orders [] :grouping "na"}}))
    {:expected expected
     :observed (observed-submit-effects store expected)}))

(deftest api-submit-order-toasts-and-refreshes-per-order-outcome-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [submit-case submit-response-case-gen]
                  (let [{:keys [expected observed]} (submit-case-effects submit-case)]
                    (= expected observed))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private ticker-symbol-gen
  (gen/fmap #(apply str %) (gen/vector (gen/elements (seq "ABCEHKSTU0189")) 1 5)))

(def ^:private pair-text-gen
  (gen/one-of
   [(gen/return {:text nil :quote nil})
    (gen/fmap (fn [base] {:text base :quote nil}) ticker-symbol-gen)
    (gen/fmap (fn [[dex base]] {:text (str dex ":" base) :quote nil})
              (gen/tuple ticker-symbol-gen ticker-symbol-gen))
    (gen/fmap (fn [[base separator quote-symbol]]
                {:text (str base separator quote-symbol) :quote quote-symbol})
              (gen/tuple ticker-symbol-gen (gen/elements ["/" "-"]) ticker-symbol-gen))]))

(def ^:private quote-field-gen
  (gen/one-of
   [(gen/elements [{:value nil :quote nil} {:value "" :quote nil} {:value "   " :quote nil}])
    (gen/fmap (fn [quote-symbol] {:value quote-symbol :quote quote-symbol}) ticker-symbol-gen)]))

(deftest quote-symbol-falls-back-to-market-symbol-then-instrument-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [quote-field quote-field-gen
                               market-symbol pair-text-gen
                               instrument-text pair-text-gen
                               market-present? gen/boolean]
                  (let [market (when market-present?
                                 {:quote (:value quote-field) :symbol (:text market-symbol)})
                        expected (or (when market-present?
                                       (or (:quote quote-field) (:quote market-symbol)))
                                     (:quote instrument-text)
                                     "USDC")]
                    (and (= expected (instrument/resolve-quote-symbol (:text instrument-text) market))
                         (= expected (:quote-symbol (instrument/market-identity (:text instrument-text)
                                                                                market)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- mid-button-attrs [price-row]
  (some (fn [node]
          (when (and (vector? node)
                     (map? (second node))
                     (= "Set order price to mid" (:aria-label (second node))))
            (second node)))
        (tree-seq coll? seq price-row)))

(deftest price-row-mid-button-fires-set-to-mid-only-when-mid-is-available-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [mid-available? (gen/elements [true false nil])
                               label (gen/elements [nil "Mid" "Ref"])
                               command-id gen/nat]
                  (let [set-to-mid [[:actions/test-set-order-price-to-mid command-id]]
                        attrs (mid-button-attrs
                               (controls/price-row {:display "101.5"
                                                    :context {:label label
                                                              :mid-available? mid-available?}}
                                                   "USDC"
                                                   {:on-change [[:actions/test-price-change]]
                                                    :on-set-to-mid set-to-mid}))]
                    (if mid-available?
                      (and (= set-to-mid (get-in attrs [:on :click]))
                           (not (:disabled attrs)))
                      (and (some? attrs)
                           (nil? (get-in attrs [:on :click]))
                           (true? (:disabled attrs)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
