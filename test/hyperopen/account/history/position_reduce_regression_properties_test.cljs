(ns hyperopen.account.history.position-reduce-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-overlay-actions :as overlay-actions]
            [hyperopen.account.history.position-reduce :as position-reduce]
            [hyperopen.domain.trading :as trading-domain]
            [hyperopen.registry.runtime :as runtime-registry]
            [hyperopen.runtime.collaborators.account-history :as account-history-collaborators]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.schema.runtime-registration-catalog :as registration-catalog]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.position-reduce-popover :as reduce-popover-view]))

(def ^:private positive-price-gen
  (gen/fmap #(/ % 1000) (gen/choose 1 100000000)))

(def ^:private sub-micro-offset-gen
  (gen/fmap #(* % 1e-9) (gen/one-of [(gen/choose 1 499) (gen/choose 501 999)])))

(def ^:private over-precise-price-gen
  (gen/fmap (fn [[price offset]] (+ price offset))
            (gen/tuple positive-price-gen sub-micro-offset-gen)))

(defn- with-trailing-zeros
  [price zeros]
  (let [text (str price)]
    (str text (when-not (str/includes? text ".") ".") zeros)))

(def ^:private non-canonical-positive-text-gen
  (gen/one-of [(gen/fmap (fn [[price zeros]] (with-trailing-zeros price zeros))
                         (gen/tuple positive-price-gen (gen/elements ["0" "00" "000"])))
               (gen/fmap #(str " " % " ") positive-price-gen)
               (gen/fmap (fn [[price junk]] (str price junk))
                         (gen/tuple positive-price-gen (gen/elements ["abc" "px" " usd"])))
               (gen/fmap #(str "0" %) positive-price-gen)
               (gen/fmap str over-precise-price-gen)]))

(def ^:private price-candidate-gen
  (gen/frequency [[1 (gen/return nil)]
                  [1 (gen/return "")]
                  [1 (gen/return "0")]
                  [1 (gen/return "0.000")]
                  [1 (gen/fmap #(str "-" %) positive-price-gen)]
                  [1 (gen/return "abc")]
                  [3 (gen/fmap str positive-price-gen)]
                  [3 positive-price-gen]
                  [5 non-canonical-positive-text-gen]
                  [2 over-precise-price-gen]]))

(def ^:private candidate-paths
  [[:position :midPx]
   [:position :midPrice]
   [:midPx]
   [:midPrice]
   [:position :markPx]
   [:position :markPrice]
   [:markPx]
   [:markPrice]
   [:position :oraclePx]
   [:position :oraclePrice]
   [:oraclePx]
   [:oraclePrice]
   [:position :entryPx]
   [:entryPx]])

(defn- positive-candidate
  [value]
  (let [n (cond
            (number? value) value
            (string? value) (js/parseFloat value)
            :else js/NaN)]
    (when (and (not (js/isNaN n)) (pos? n))
      n)))

(def ^:private position-row-gen
  (gen/let [coin (gen/elements ["BTC" "ETH" "xyz:NVDA"])
            szi (gen/elements ["1.5" "-2" "10" "-0.25"])
            populated (gen/vector-distinct (gen/choose 0 (dec (count candidate-paths)))
                                           {:min-elements 0 :max-elements 4})
            values (gen/vector price-candidate-gen 4)]
    (reduce (fn [row [index value]]
              (assoc-in row (nth candidate-paths index) value))
            {:position {:coin coin :szi szi}}
            (map vector populated values))))

(defn- expected-mid
  [row]
  (some #(positive-candidate (get-in row %)) candidate-paths))

(def ^:private mid-price-decimals 6)

(defn- canonical-price-text?
  [text]
  (boolean (and (string? text)
                (re-matches #"^(0|[1-9]\d*)(\.\d*[1-9])?$" text))))

(defn- decimal-count
  [text]
  (count (second (str/split text #"\."))))

(defn- close-to?
  [a b]
  (< (js/Math.abs (- a b)) 1e-6))

(defn- nearest-grid-text?
  [expected text]
  (and (canonical-price-text? text)
       (<= (decimal-count text) mid-price-decimals)
       (< (js/Math.abs (- expected (js/parseFloat text))) 5.0001e-7)))

(deftest reduce-popover-mid-price-is-first-positive-quote-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [row position-row-gen]
                  (let [mid (:mid-price (position-reduce/from-position-row row))
                        expected (expected-mid row)]
                    (if (nil? expected)
                      (nil? mid)
                      (nearest-grid-text? expected mid)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest reduce-popover-mid-price-is-canonical-six-decimal-text-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin (gen/elements ["BTC" "ETH" "xyz:NVDA"])
                               path (gen/elements candidate-paths)
                               candidate (gen/one-of [non-canonical-positive-text-gen
                                                      over-precise-price-gen])]
                  (let [row (assoc-in {:position {:coin coin :szi "1"}} path candidate)
                        mid (:mid-price (position-reduce/from-position-row row))]
                    (nearest-grid-text? (positive-candidate candidate) mid))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- mid-price-of
  [row]
  (some-> (:mid-price (position-reduce/from-position-row row)) js/parseFloat))

(defn- row-with-candidates
  [base-row assignments]
  (reduce (fn [row [index value]]
            (assoc-in row (nth candidate-paths index) value))
          base-row
          assignments))

(deftest reduce-popover-mid-price-follows-every-candidate-in-precedence-order-property-test
  (let [indices (range (count candidate-paths))
        result (tc/quick-check
                100
                (prop/for-all [coin (gen/elements ["BTC" "ETH" "xyz:NVDA"])
                               [earlier later] (gen/vector-distinct positive-price-gen {:num-elements 2})]
                  (let [base-row {:position {:coin coin :szi "1"}}]
                    (and (every? #(close-to? earlier (mid-price-of (row-with-candidates base-row [[% earlier]])))
                                 indices)
                         (every? (fn [[i j]]
                                   (close-to? earlier
                                              (mid-price-of (row-with-candidates base-row [[i earlier] [j later]]))))
                                 (for [i indices j indices :when (< i j)] [i j]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private mid-text-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/return "   ")
               (gen/fmap str positive-price-gen)
               (gen/fmap #(str " " % " ") positive-price-gen)]))

(def ^:private popover-gen
  (gen/let [row position-row-gen
            mid mid-text-gen
            limit-price (gen/elements ["" "12.5" "abc" "0"])
            error (gen/elements [nil "Price is required for limit orders."])
            close-type (gen/elements [:market :limit])]
    (assoc (position-reduce/from-position-row row)
           :mid-price mid
           :limit-price limit-price
           :error error
           :close-type close-type)))

(deftest set-limit-price-to-mid-copies-available-mid-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [popover popover-gen]
                  (let [next-popover (position-reduce/set-limit-price-to-mid popover)
                        mid (some-> (:mid-price popover) str/trim)]
                    (and (nil? (:error next-popover))
                         (= (dissoc popover :limit-price :error)
                            (dissoc next-popover :limit-price :error))
                         (= (if (seq mid) mid (:limit-price popover))
                            (:limit-price next-popover))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mid-action-after-open-fills-limit-price-with-opened-mid-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [row position-row-gen
                               locale (gen/elements [nil "en-US" "fr-FR"])
                               prior-limit (gen/elements ["" "7" "abc"])]
                  (let [state {:ui {:locale locale} :asset-selector {:phase :full}}
                        [[_ [[_ opened]]]] (overlay-actions/open-position-reduce-popover state row)
                        state* (assoc-in state [:positions-ui :reduce-popover]
                                         (assoc opened :limit-price prior-limit :close-type :limit))
                        effects (overlay-actions/set-position-reduce-limit-price-to-mid state*)
                        [[effect-id path saved]] effects]
                    (and (= 1 (count effects))
                         (= :effects/save effect-id)
                         (= [:positions-ui :reduce-popover] path)
                         (= (or (:mid-price opened) prior-limit) (:limit-price saved))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- path-to-node
  [node pred]
  (cond
    (vector? node)
    (if (pred node)
      [node]
      (some (fn [child]
              (when-let [path (path-to-node child pred)]
                (into [node] path)))
            (hiccup/node-children node)))

    (seq? node)
    (some #(path-to-node % pred) node)

    :else nil))

(defn- mid-button-path
  [popover]
  (path-to-node (reduce-popover-view/position-reduce-popover-view popover)
                #(= "Set limit price to mid" (get-in % [1 :aria-label]))))

(defn- blocks-pointer-events?
  [node]
  (or (contains? (hiccup/node-class-set node) "pointer-events-none")
      (= "none" (some-> (get-in node [1 :style]) (get :pointer-events) name))))

(deftest mid-button-dispatches-mid-action-exactly-when-mid-available-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [popover popover-gen]
                  (let [popover* (assoc popover :close-type :limit)
                        path (mid-button-path popover*)
                        button (peek path)
                        attrs (hiccup/node-attrs button)
                        available? (boolean (seq (:mid-price popover*)))]
                    (and (some? button)
                         (= :button (first button))
                         (not-any? blocks-pointer-events? path)
                         (= (not available?) (boolean (:disabled attrs)))
                         (= (when available? [[:actions/set-position-reduce-limit-price-to-mid]])
                            (get-in attrs [:on :click]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- registered-action-handler
  [action-id]
  (let [handler-key (some (fn [[id handler-key]] (when (= action-id id) handler-key))
                          (registration-catalog/action-binding-rows))]
    (get (account-history-collaborators/action-deps) handler-key)))

(deftest mid-click-action-is-registered-and-fills-limit-price-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [popover (gen/such-that #(seq (some-> (:mid-price %) str/trim)) popover-gen 50)]
                  (let [popover* (assoc popover :close-type :limit)
                        [[action-id & args]] (get-in (hiccup/node-attrs (peek (mid-button-path popover*)))
                                                     [:on :click])
                        handler (registered-action-handler action-id)
                        state {:positions-ui {:reduce-popover popover*}}]
                    (and (contains? (runtime-registry/registered-action-ids) action-id)
                         (fn? handler)
                         (some? (contracts/assert-action-args! action-id (vec args) {}))
                         (= [[:effects/save [:positions-ui :reduce-popover]
                              (assoc popover* :locale nil
                                     :limit-price (str/trim (:mid-price popover*))
                                     :error nil)]]
                            (handler state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private submit-scenario-gen
  (gen/let [coin (gen/elements ["BTC" "ETH" "SOL"])
            size-hundredths (gen/choose 1 100000)
            short? gen/boolean
            asset-id (gen/choose 0 200)
            mark (gen/fmap #(/ % 100) (gen/frequency [[1 (gen/choose 1 3)]
                                                      [2 (gen/choose 1 10000000)]]))
            close-type (gen/elements [:market :limit])
            percent (gen/frequency [[1 (gen/return 0)] [6 (gen/choose 1 120)]])
            limit-price (gen/frequency [[1 (gen/return "")]
                                        [1 (gen/return "0")]
                                        [1 (gen/return "-3")]
                                        [1 (gen/return "abc")]
                                        [1 (gen/elements ["0.01" "0.02" "0.03"])]
                                        [4 (gen/fmap #(str (/ % 100)) (gen/choose 1 10000000))]])
            market-loaded? (gen/frequency [[1 (gen/return false)] [5 (gen/return true)]])
            confirm? gen/boolean
            mid-price (gen/frequency [[3 (gen/return nil)]
                                      [1 (gen/fmap #(str (/ % 100)) (gen/choose 1 10000000))]])
            open? (gen/frequency [[1 (gen/return false)] [8 (gen/return true)]])
            prior-error (gen/elements [nil "Size must be greater than 0." "Price is required for limit orders."])]
    {:coin coin
     :szi (* (if short? -1 1) (/ size-hundredths 100))
     :asset-id asset-id
     :mark mark
     :close-type close-type
     :percent percent
     :limit-price limit-price
     :market-loaded? market-loaded?
     :confirm? confirm?
     :mid-price mid-price
     :open? open?
     :prior-error prior-error}))

(defn- submit-popover
  [{:keys [coin szi close-type percent limit-price mid-price open? prior-error]}]
  (assoc (position-reduce/from-position-row {:position {:coin coin :szi (str szi)}})
         :open? open?
         :mid-price mid-price
         :close-type close-type
         :size-percent-input (str percent)
         :limit-price limit-price
         :error prior-error))

(defn- submit-state
  [{:keys [coin asset-id mark market-loaded? confirm?] :as scenario}]
  (cond-> {:trading-settings {:confirm-close-position? confirm?}
           :positions-ui {:reduce-popover (submit-popover scenario)}}
    market-loaded? (assoc :asset-selector
                          {:market-by-key {(str "perp:" coin) {:coin coin
                                                               :market-type :perp
                                                               :asset-id asset-id
                                                               :mark mark}}})))

(def ^:private default-slippage-fraction
  (/ trading-domain/default-market-slippage-pct 100))

(def ^:private perp-price-tick 0.01)

(defn- expected-market-close-price
  [{:keys [szi mid-price limit-price mark]}]
  (let [reference (or (positive-candidate mid-price) (positive-candidate limit-price) mark)
        buy? (neg? szi)]
    (* reference (if buy?
                   (+ 1 default-slippage-fraction)
                   (- 1 default-slippage-fraction)))))

(defn- expected-wire-price
  [{:keys [close-type limit-price] :as scenario}]
  (if (= :limit close-type)
    (positive-candidate limit-price)
    (expected-market-close-price scenario)))

(defn- expected-rejection
  [{:keys [open? close-type percent limit-price market-loaded?] :as scenario}]
  (cond
    (not open?) "Place Order"
    (zero? percent) "Size must be greater than 0."
    (and (= :limit close-type) (nil? (positive-candidate limit-price))) "Price is required for limit orders."
    (not market-loaded?) "Select an asset and ensure market data is loaded."
    (and (= :market close-type)
         (< (expected-market-close-price scenario) perp-price-tick))
    "Market price unavailable. Try again after market data is loaded."
    :else nil))

(defn- wire-price-matches?
  [expected actual-text]
  (let [actual (js/parseFloat actual-text)]
    (and (<= actual (+ expected 1e-9))
         (>= actual (- (* expected (- 1 1e-4)) perp-price-tick)))))

(def ^:private submit-effect-ids
  #{:effects/api-submit-order :effects/confirm-api-submit-order})

(defn- submitted-order
  [[effect-id payload]]
  (if (= :effects/confirm-api-submit-order effect-id)
    (get-in payload [:request :action :orders 0])
    (get-in payload [:action :orders 0])))

(defn- saved-popover-after-success
  [effects confirm?]
  (if confirm?
    (let [[[path popover]] (get-in (first effects) [1 :path-values])]
      (when (= [:positions-ui :reduce-popover] path) popover))
    (let [[effect-id path popover] (first effects)]
      (when (and (= :effects/save effect-id)
                 (= [:positions-ui :reduce-popover] path))
        popover))))

(defn- rejection-holds?
  [effects rejection]
  (and (= 1 (count effects))
       (= [:effects/save [:positions-ui :reduce-popover]] (vec (take 2 (first effects))))
       (= rejection (get-in (first effects) [2 :error]))))

(defn- accepted-order-holds?
  [scenario effects]
  (let [submits (filter #(contains? submit-effect-ids (first %)) effects)
        order (submitted-order (first submits))
        expected-size (* (js/Math.abs (:szi scenario))
                         (/ (min 100 (:percent scenario)) 100))]
    (and (= 1 (count submits))
         (= (if (:confirm? scenario)
              [:effects/confirm-api-submit-order]
              [:effects/save :effects/api-submit-order])
            (mapv first effects))
         (= (assoc (submit-popover scenario) :locale nil :error nil)
            (saved-popover-after-success effects (:confirm? scenario)))
         (true? (:r order))
         (= (neg? (:szi scenario)) (:b order))
         (= (:asset-id scenario) (:a order))
         (= {:limit {:tif (if (= :limit (:close-type scenario)) "Gtc" "Ioc")}} (:t order))
         (wire-price-matches? (expected-wire-price scenario) (:p order))
         (close-to? expected-size (js/parseFloat (:s order))))))

(deftest reduce-close-submit-emits-one-reduce-only-opposite-side-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario submit-scenario-gen]
                  (let [effects (overlay-actions/submit-position-reduce-close (submit-state scenario))
                        rejection (expected-rejection scenario)]
                    (if rejection
                      (rejection-holds? effects rejection)
                      (accepted-order-holds? scenario effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
