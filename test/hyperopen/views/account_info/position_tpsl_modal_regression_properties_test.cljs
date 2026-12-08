(ns hyperopen.views.account-info.position-tpsl-modal-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.views.account-info.position-tpsl-modal :as position-tpsl-modal]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]
            [hyperopen.views.account-info.test-support.hiccup :as hiccup]))

(def ^:private price-text-gen
  (gen/one-of [(gen/return "")
               (gen/return "abc")
               (gen/return "0")
               (gen/fmap #(str (/ % 10)) (gen/choose 1 400))]))

(def ^:private size-gen
  (gen/elements ["0.500" "-0.500" "3" "-3"]))

(def ^:private pnl-mode-gen
  (gen/elements [:usd :roe-percent :position-percent]))

(defn- base-modal
  [size tp-price sl-price]
  (-> (position-tpsl/from-position-row
       (fixtures/sample-position-row "xyz:NVDA" 10 size))
      (assoc :tp-price tp-price
             :sl-price sl-price)))

(defn- rendered-strings
  [modal]
  (set (hiccup/collect-strings (position-tpsl-modal/position-tpsl-modal-view modal))))

(deftest expected-profit-and-loss-rows-follow-their-own-positive-amounts-independently-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [size size-gen
                               tp-price price-text-gen
                               sl-price price-text-gen]
                  (let [modal (base-modal size tp-price sl-price)
                        strings (rendered-strings modal)]
                    (and (= (pos? (position-tpsl/estimated-gain-usd modal))
                            (contains? strings "Expected profit:"))
                         (= (pos? (position-tpsl/estimated-loss-usd modal))
                            (contains? strings "Expected loss:"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest expected-loss-row-appears-for-every-losing-stop-price-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [stop-tenths (gen/choose 1 99)]
                  (let [modal (base-modal "0.500" "" (str (/ stop-tenths 10)))]
                    (contains? (rendered-strings modal) "Expected loss:"))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest expected-loss-value-swaps-between-percent-and-usdc-text-by-loss-mode-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [size size-gen
                               sl-price price-text-gen
                               mode pnl-mode-gen]
                  (let [modal (-> (base-modal size "" sl-price)
                                  (position-tpsl/set-modal-field [:sl-loss-mode] mode))
                        strings (rendered-strings modal)
                        value-strings (filter #(str/includes? % " | ") strings)]
                    (if (pos? (position-tpsl/estimated-loss-usd modal))
                      (and (= 1 (count value-strings))
                           (if (= :usd mode)
                             (some? (re-matches #"[0-9.,-]+% Position \| [0-9.,-]+% ROE"
                                                (first value-strings)))
                             (str/includes? (first value-strings) " USDC | ")))
                      (empty? value-strings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest every-editable-text-input-uses-neutral-focus-styling-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [size size-gen
                               tp-price price-text-gen
                               sl-price price-text-gen
                               configure? gen/boolean
                               gain-mode pnl-mode-gen
                               loss-mode pnl-mode-gen]
                  (let [modal (-> (base-modal size tp-price sl-price)
                                  (assoc :configure-amount? configure?)
                                  (position-tpsl/set-modal-field [:tp-gain-mode] gain-mode)
                                  (position-tpsl/set-modal-field [:sl-loss-mode] loss-mode))
                        inputs (hiccup/find-all-nodes
                                (position-tpsl-modal/position-tpsl-modal-view modal)
                                #(and (= :input (first %))
                                      (= "text" (get-in % [1 :type]))
                                      (contains? (get-in % [1 :on]) :input)))]
                    (and (>= (count inputs) 4)
                         (every? (fn [input]
                                   (let [classes (hiccup/node-class-set input)]
                                     (and (contains? classes "focus:ring-offset-0")
                                          (contains? classes "focus:shadow-none")
                                          (contains? classes "focus:border-ho-text-muted")
                                          (not-any? #(str/includes? % "#8a96a6") classes))))
                                 inputs)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private amount-price-text-gen
  (gen/one-of [price-text-gen
               (gen/elements ["10" "10.00000000001" "9.99999999999" "10.000000001"])]))

(defn- amount-input-by-path
  [view path]
  (hiccup/find-first-node
   view
   #(and (= :input (first %))
         (= path (second (first (get-in % [1 :on :input])))))))

(defn- expected-usd-input-text
  [amount]
  (if (< (js/Math.abs amount) 0.00000001)
    "0"
    (shared/format-currency amount)))

(deftest usd-gain-and-loss-inputs-show-bare-zero-for-zero-amounts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [size size-gen
                               tp-price amount-price-text-gen
                               sl-price amount-price-text-gen]
                  (let [modal (base-modal size tp-price sl-price)
                        view (position-tpsl-modal/position-tpsl-modal-view modal)
                        gain-value (get-in (amount-input-by-path view [:tp-gain]) [1 :value])
                        loss-value (get-in (amount-input-by-path view [:sl-loss]) [1 :value])
                        gain (position-tpsl/estimated-gain-usd modal)
                        loss (position-tpsl/estimated-loss-usd modal)]
                    (and (= :usd (position-tpsl/tp-gain-mode modal))
                         (= :usd (position-tpsl/sl-loss-mode modal))
                         (= (expected-usd-input-text gain) gain-value)
                         (= (expected-usd-input-text loss) loss-value)
                         (or (>= gain 0.00000001) (= "0" gain-value))
                         (or (>= loss 0.00000001) (= "0" loss-value))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- select-calls-after-handler
  [handler]
  (let [calls (atom 0)
        target #js {:select (fn [] (swap! calls inc))}
        event #js {:currentTarget target :target target}
        original-set-timeout (.-setTimeout js/globalThis)]
    (set! (.-setTimeout js/globalThis) (fn [f _delay] (f) 0))
    (try
      (handler event)
      (finally
        (set! (.-setTimeout js/globalThis) original-set-timeout)))
    @calls))

(deftest gain-and-loss-inputs-select-their-text-on-focus-and-click-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [size size-gen
                               tp-price price-text-gen
                               sl-price price-text-gen
                               gain-mode pnl-mode-gen
                               loss-mode pnl-mode-gen]
                  (let [modal (-> (base-modal size tp-price sl-price)
                                  (position-tpsl/set-modal-field [:tp-gain-mode] gain-mode)
                                  (position-tpsl/set-modal-field [:sl-loss-mode] loss-mode))
                        view (position-tpsl-modal/position-tpsl-modal-view modal)
                        amount-inputs (keep #(amount-input-by-path view %) [[:tp-gain] [:sl-loss]])]
                    (and (= 2 (count amount-inputs))
                         (every? (fn [input]
                                   (let [{:keys [focus click]} (get-in input [1 :on])]
                                     (and (fn? focus)
                                          (fn? click)
                                          (= 1 (select-calls-after-handler focus))
                                          (= 1 (select-calls-after-handler click)))))
                                 amount-inputs)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
