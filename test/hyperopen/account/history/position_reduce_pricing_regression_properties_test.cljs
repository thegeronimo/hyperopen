(ns hyperopen.account.history.position-reduce-pricing-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-reduce :as position-reduce]
            [hyperopen.account.history.position-reduce-pricing :as position-reduce-pricing]))

(def ^:private default-slippage-fraction 0.05)

(def ^:private coin-names ["CFX" "KAITO" "BTC" "ETH" "SOL" "DOGE"])

(defn- ticks->price
  [ticks scale]
  (/ ticks (js/Math.pow 10 scale)))

(defn- ticks->text
  [ticks scale]
  (.toFixed (ticks->price ticks scale) scale))

(def ^:private market-scenario-gen
  (gen/let [sz-decimals (gen/choose 0 4)
            scale (gen/choose 0 (- 6 sz-decimals))
            bid-ticks (gen/choose 1000 90000)
            spread-ticks (gen/choose 1 (max 1 (min 9000 (quot bid-ticks 10))))
            mark-offset (gen/choose -100 110)
            size-units (gen/choose 1 1000000)
            short? gen/boolean
            asset-id (gen/choose 0 400)
            [coin decoy-coin] (gen/fmap #(vec (take 2 %)) (gen/shuffle coin-names))
            decoy-bid-ticks (gen/choose 1000 90000)
            decoy-spread-ticks (gen/choose 1 500)
            decoy-scale (gen/choose 0 6)]
    (let [ask-ticks (+ bid-ticks spread-ticks)
          mark-ticks (max 1000 (+ bid-ticks (quot (* mark-offset spread-ticks) 100)))
          size (/ size-units (js/Math.pow 10 sz-decimals))]
      {:sz-decimals sz-decimals
       :scale scale
       :bid-ticks bid-ticks
       :ask-ticks ask-ticks
       :mark-ticks mark-ticks
       :size size
       :szi-text (str (when short? "-") (.toFixed size sz-decimals))
       :short? short?
       :asset-id asset-id
       :coin coin
       :decoy-coin decoy-coin
       :decoy-book {:bids [{:px (ticks->text decoy-bid-ticks decoy-scale) :sz "10"}]
                    :asks [{:px (ticks->text (+ decoy-bid-ticks decoy-spread-ticks) decoy-scale) :sz "10"}]}})))

(defn- target-book
  [{:keys [bid-ticks ask-ticks scale]}]
  {:bids [{:px (ticks->text bid-ticks scale) :sz "1000000"}]
   :asks [{:px (ticks->text ask-ticks scale) :sz "1000000"}]})

(defn- position-row
  [{:keys [coin szi-text mark-ticks scale]}]
  {:key coin
   :position {:coin coin
              :szi szi-text
              :markPx (ticks->price mark-ticks scale)}})

(defn- market-state
  [{:keys [coin asset-id sz-decimals mark-ticks scale]} orderbooks]
  {:asset-selector {:market-by-key {(str "perp:" coin)
                                    {:coin coin
                                     :market-type :perp
                                     :asset-id asset-id
                                     :mark (ticks->price mark-ticks scale)
                                     :szDecimals sz-decimals}}}
   :orderbooks orderbooks})

(defn- submit-close
  [scenario orderbooks]
  (let [popover (position-reduce/from-position-row (position-row scenario))
        result (position-reduce/prepare-submit (market-state scenario orderbooks) popover)]
    {:result result
     :order (get-in result [:request :action :orders 0])}))

(defn- submitted-price
  [order]
  (js/parseFloat (:p order)))

(defn- reduce-only-ioc-for-full-size?
  [{:keys [asset-id short? size]} {:keys [result order]}]
  (and (true? (:ok? result))
       (= asset-id (:a order))
       (= short? (:b order))
       (true? (:r order))
       (= "Ioc" (get-in order [:t :limit :tif]))
       (< (js/Math.abs (- (js/parseFloat (:s order)) size))
          (* 1e-9 (max 1 size)))))

(defn- marketable-against-book?
  [{:keys [short? bid-ticks ask-ticks scale]} price]
  (let [bid (ticks->price bid-ticks scale)
        ask (ticks->price ask-ticks scale)
        tolerance 1e-9]
    (if short?
      (and (>= price ask)
           (<= price (* ask (+ 1 default-slippage-fraction) (+ 1 tolerance))))
      (and (<= price bid)
           (>= price (* bid (- 1 default-slippage-fraction 0.002)))))))

(defn- strictly-beyond-mark?
  [{:keys [short? mark-ticks scale]} price]
  (let [mark (ticks->price mark-ticks scale)]
    (if short?
      (and (> price mark)
           (<= price (* mark (+ 1 default-slippage-fraction) (+ 1 1e-9))))
      (and (< price mark)
           (>= price (* mark (- 1 default-slippage-fraction 0.002)))))))

(deftest market-close-is-marketable-against-target-orderbook-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario market-scenario-gen]
                  (let [submission (submit-close scenario
                                                 {(:coin scenario) (target-book scenario)
                                                  (:decoy-coin scenario) (:decoy-book scenario)})]
                    (and (reduce-only-ioc-for-full-size? scenario submission)
                         (marketable-against-book? scenario
                                                   (submitted-price (:order submission)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest market-close-price-with-target-orderbook-ignores-position-mark-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario market-scenario-gen
                               other-mark-offset (gen/choose -100 110)]
                  (let [books {(:coin scenario) (target-book scenario)}
                        other-mark-ticks (max 1000
                                              (+ (:bid-ticks scenario)
                                                 (quot (* other-mark-offset
                                                          (- (:ask-ticks scenario)
                                                             (:bid-ticks scenario)))
                                                       100)))
                        first-price (:p (:order (submit-close scenario books)))
                        second-price (:p (:order (submit-close (assoc scenario :mark-ticks other-mark-ticks)
                                                               books)))]
                    (and (string? first-price)
                         (= first-price second-price)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest market-close-without-target-orderbook-protects-beyond-mark-and-ignores-other-books-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario market-scenario-gen
                               include-decoy? gen/boolean]
                  (let [books (if include-decoy?
                                {(:decoy-coin scenario) (:decoy-book scenario)}
                                {})
                        submission (submit-close scenario books)
                        price (submitted-price (:order submission))
                        no-book-price (:p (:order (submit-close scenario {})))]
                    (and (reduce-only-ioc-for-full-size? scenario submission)
                         (strictly-beyond-mark? scenario price)
                         (= no-book-price (:p (:order submission)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private untouched-form-gen
  (gen/let [form-type (gen/elements [:market :limit])
            side (gen/elements [:buy :sell])
            price (gen/fmap #(/ % 1000) (gen/choose 1 999999))
            outcome-via (gen/elements [:popover :market :none])]
    {:form {:type form-type
            :side side
            :size 1
            :price price
            :reduce-only true}
     :popover (cond-> {:coin "ABC"}
                (= outcome-via :popover) (assoc :market-type :outcome))
     :market (cond-> {:coin "ABC" :szDecimals 2}
               (= outcome-via :market) (assoc :market-type :outcome))
     :outcome? (not= outcome-via :none)}))

(deftest market-close-form-leaves-limit-and-outcome-closes-untouched-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [form popover market outcome?]} untouched-form-gen]
                  (let [state {:orderbooks {"ABC" {:bids [{:px "0.5" :sz "10"}]
                                                    :asks [{:px "0.6" :sz "10"}]}}}
                        priced (position-reduce-pricing/market-close-form state popover market 10 form)
                        priced-price (js/parseFloat (:price priced))]
                    (if (or outcome? (= :limit (:type form)))
                      (= form priced)
                      (if (= :buy (:side form))
                        (>= priced-price 0.6)
                        (<= priced-price 0.5))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
