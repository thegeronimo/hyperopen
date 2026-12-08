(ns hyperopen.websocket.user-runtime.fills-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.order.feedback-runtime :as feedback-runtime]
            [hyperopen.ui.fx :as fx]
            [hyperopen.ui.sfx :as sfx]
            [hyperopen.websocket.user-runtime.fills :as fill-runtime]))

(def ^:private base-symbol-gen
  (gen/fmap str/join (gen/vector gen/char-alphanumeric 2 6)))

(defn- raw-spot-coin [spot-id]
  (str "@" spot-id))

(defn- spot-market [spot-id base]
  {:coin (raw-spot-coin spot-id)
   :market-type :spot
   :symbol (str base "/USDC")
   :base base
   :quote "USDC"})

(def ^:private spot-markets-gen
  (gen/fmap (fn [[spot-ids bases]]
              (let [markets (mapv spot-market spot-ids bases)]
                {:markets markets
                 :market-by-key (into {}
                                      (map (fn [market] [(str "spot:" (:coin market)) market]))
                                      markets)
                 :base-by-coin (into {}
                                     (map (juxt :coin #(str/upper-case (:base %))))
                                     markets)}))
            (gen/bind (gen/choose 1 3)
                      (fn [market-count]
                        (gen/tuple (gen/vector-distinct (gen/choose 0 2000)
                                                        {:num-elements market-count})
                                   (gen/vector base-symbol-gen market-count))))))

(def ^:private size-text-gen
  (gen/fmap (fn [[units digits]] (.toFixed (/ units (js/Math.pow 10 digits)) digits))
            (gen/tuple (gen/choose 1 500000) (gen/elements [0 1 2]))))

(def ^:private price-text-gen
  (gen/fmap #(str (/ % 100)) (gen/choose 1 10000000)))

(defn- fill-row-gen [coins with-price?]
  (gen/fmap (fn [[coin side size price ts]]
              (cond-> {:coin coin
                       :side side
                       :sz size
                       :time ts}
                with-price? (assoc :px price)))
            (gen/tuple (gen/elements coins)
                       (gen/elements ["B" "A"])
                       size-text-gen
                       price-text-gen
                       (gen/choose 1700000000000 1700000020000))))

(def ^:private priced-fills-gen
  (gen/bind spot-markets-gen
            (fn [{:keys [markets] :as spot-markets}]
              (let [coins (into (mapv :coin markets) ["BTC" "ETH"])]
                (gen/fmap #(assoc spot-markets :rows %)
                          (gen/vector (fill-row-gen coins true) 1 6))))))

(def ^:private unpriced-fills-gen
  (gen/bind spot-markets-gen
            (fn [{:keys [markets] :as spot-markets}]
              (gen/fmap #(assoc spot-markets :rows %)
                        (gen/vector (fill-row-gen (mapv :coin markets) false) 1 4)))))

(defn- payload-texts [payload]
  (keep payload [:headline :message :subline]))

(defn- names-raw-coin-id? [text]
  (str/includes? text "@"))

(defn- fill-shows-market-base? [base-by-coin fill]
  (if-let [base (get base-by-coin (:coin fill))]
    (and (= base (:symbol fill))
         (= base (:display-coin fill)))
    true))

(defn- payloads-show-market-bases? [base-by-coin payloads]
  (and (seq payloads)
       (not-any? names-raw-coin-id? (mapcat payload-texts payloads))
       (every? (partial fill-shows-market-base? base-by-coin)
               (mapcat :fills payloads))))

(defn- expected-fallback-payloads [base-by-coin rows]
  [{:message (str "Order filled: " (get base-by-coin (:coin (first rows))) ".")}])

(deftest fill-toasts-name-raw-spot-ids-by-their-market-base-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market-by-key base-by-coin rows]} priced-fills-gen]
                  (let [payloads (fill-runtime/fill-toast-payloads rows market-by-key)]
                    (and (payloads-show-market-bases? base-by-coin payloads)
                         (= (count rows) (count (mapcat :fills payloads)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unparseable-fill-toasts-fall-back-to-the-market-base-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [market-by-key base-by-coin rows]} unpriced-fills-gen]
                  (= (expected-fallback-payloads base-by-coin rows)
                     (fill-runtime/fill-toast-payloads rows market-by-key))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- shown-fill-toast-payloads [market-by-key rows]
  (let [shown (atom [])
        store (atom {:asset-selector {:market-by-key market-by-key}
                     :ui {:toast nil :toasts []}})]
    (with-redefs [feedback-runtime/show-order-feedback-toast! (fn [_store _kind payload _schedule!]
                                                                (swap! shown conj payload)
                                                                payload)
                  fx/confetti! (fn ([] nil) ([_] nil))
                  fx/rekt-overlay! (fn ([] nil) ([_] nil))
                  sfx/fill! (fn [& _] nil)
                  sfx/rekt! (fn [& _] nil)]
      (fill-runtime/show-user-fill-toast! store rows))
    @shown))

(deftest shown-fill-toasts-resolve-raw-spot-ids-through-store-markets-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [market-by-key base-by-coin rows]} priced-fills-gen
                               unpriced (gen/fmap :rows unpriced-fills-gen)
                               priced? gen/boolean]
                  (if priced?
                    (payloads-show-market-bases? base-by-coin
                                                 (shown-fill-toast-payloads market-by-key rows))
                    (let [rows* (mapv #(assoc % :coin (key (first base-by-coin))) unpriced)]
                      (= (expected-fallback-payloads base-by-coin rows*)
                         (shown-fill-toast-payloads market-by-key rows*))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
