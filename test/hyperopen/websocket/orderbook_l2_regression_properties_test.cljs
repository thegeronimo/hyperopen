(ns hyperopen.websocket.orderbook-l2-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.websocket.orderbook-l2 :as l2]))

(def ^:private max-book-price 60)

(def ^:private size-text-gen
  (gen/fmap str (gen/choose 1 5000)))

(defn- level [price size]
  {:px (str price) :sz size})

(defn- best-first [side prices]
  (if (= :bids side)
    (sort > prices)
    (sort < prices)))

(defn- side-book-gen [side]
  (gen/let [prices (gen/set (gen/choose 1 max-book-price) {:max-elements 12})
            sizes (gen/vector size-text-gen (count prices))]
    (mapv level (best-first side prices) sizes)))

(defn- side-delta-gen [book]
  (let [book-prices (mapv #(js/parseInt (:px %) 10) book)
        price-gen (if (seq book-prices)
                    (gen/frequency [[3 (gen/elements book-prices)]
                                    [2 (gen/choose 1 (+ max-book-price 20))]])
                    (gen/choose 1 (+ max-book-price 20)))]
    (gen/let [removed-flags (gen/vector gen/boolean (count book))
              upserts (gen/vector (gen/let [price price-gen
                                            size size-text-gen]
                                    {:p (str price) :s size})
                                  0 6)]
      {:removals (vec (keep-indexed (fn [index removed?] (when removed? index)) removed-flags))
       :upserts upserts})))

(def ^:private book-and-delta-gen
  (gen/let [bids (side-book-gen :bids)
            asks (side-book-gen :asks)
            bid-delta (side-delta-gen bids)
            ask-delta (side-delta-gen asks)]
    {:bids bids
     :asks asks
     :bid-delta bid-delta
     :ask-delta ask-delta}))

(defn- reference-side
  [side book {:keys [removals upserts]}]
  (let [removed (set removals)
        kept (->> book
                  (keep-indexed (fn [index lvl] (when-not (removed index) lvl)))
                  (reduce (fn [acc lvl] (assoc acc (js/parseFloat (:px lvl)) lvl)) {}))
        overlaid (reduce (fn [acc {:keys [p s]}]
                           (assoc acc (js/parseFloat p) {:px p :sz s}))
                         kept
                         upserts)]
    (mapv overlaid (best-first side (keys overlaid)))))

(defn- delta-json
  [bid-delta ask-delta]
  (js/JSON.stringify
   (clj->js {:c "BTC"
             :t 1787316532470
             :l [(:upserts bid-delta) (:upserts ask-delta)]
             :r [(:removals bid-delta) (:removals ask-delta)]})))

(deftest apply-delta-removes-by-pre-delta-index-then-overlays-upserts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [bids asks bid-delta ask-delta]} book-and-delta-gen]
                  (let [parsed (l2/parse-delta (delta-json bid-delta ask-delta))
                        [bids* asks*] (l2/apply-delta [bids asks] parsed)]
                    (and (= [(:removals bid-delta) (:removals ask-delta)] (:removals parsed))
                         (= (reference-side :bids bids bid-delta) bids*)
                         (= (reference-side :asks asks ask-delta) asks*)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- last-upsert-by-price [upserts]
  (reduce (fn [acc {:keys [p s]}] (assoc acc p s)) {} upserts))

(defn- best-first-unique? [side lvls]
  (let [prices (mapv #(js/parseFloat (:px %)) lvls)]
    (= prices (vec (best-first side (distinct prices))))))

(deftest apply-delta-keeps-sides-best-first-unique-and-holds-every-upsert-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [bids asks bid-delta ask-delta]} book-and-delta-gen]
                  (let [parsed (l2/parse-delta (delta-json bid-delta ask-delta))
                        [bids* asks*] (l2/apply-delta [bids asks] parsed)
                        holds-upserts? (fn [side-levels delta]
                                         (every? (fn [[p s]]
                                                   (some #(= {:px p :sz s} %) side-levels))
                                                 (last-upsert-by-price (:upserts delta))))]
                    (and (best-first-unique? :bids bids*)
                         (best-first-unique? :asks asks*)
                         (holds-upserts? bids* bid-delta)
                         (holds-upserts? asks* ask-delta)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private shuffled-snapshot-gen
  (gen/let [bids (side-book-gen :bids)
            asks (side-book-gen :asks)
            wire-bids (gen/shuffle bids)
            wire-asks (gen/shuffle asks)]
    {:bids bids :asks asks :wire-bids wire-bids :wire-asks wire-asks}))

(deftest snapshot-sides-sorts-any-wire-order-best-first-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [bids asks wire-bids wire-asks]} shuffled-snapshot-gen]
                  (= [bids asks]
                     (l2/snapshot-sides {:coin "BTC"
                                         :time 1
                                         :levels [wire-bids wire-asks]}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private quoted-book-gen
  "Raw quotes in units of 10^exponent. Best bids run up to five digits and the
   levels span a tenth of the price, so many books cross a power of ten."
  (gen/let [exponent (gen/choose -8 1)
            best-bid (gen/one-of [(gen/choose 1000 99999)
                                  (gen/choose 9950 10050)
                                  (gen/choose 99500 100500)])
            spread (gen/choose 1 60)
            bid-gaps (gen/vector (gen/choose 1 400) 1 12)
            ask-gaps (gen/vector (gen/choose 1 400) 1 12)
            figures (gen/choose 2 4)]
    {:exponent exponent
     :figures figures
     :mid (+ best-bid (/ spread 2))
     :bids (filterv pos? (reductions - best-bid bid-gaps))
     :asks (vec (reductions + (+ best-bid spread) ask-gaps))}))

(defn- units->px [exponent units]
  (if (neg? exponent)
    (.toFixed (/ units (js/Math.pow 10 (- exponent))) (- exponent))
    (str (* units (js/Math.pow 10 exponent)))))

(defn- step-units
  "The exchange's step: the grouping's last figure at the mid price."
  [figures mid]
  (js/Math.pow 10 (- (dec (count (str (js/Math.floor mid)))) (dec figures))))

(defn- grouped-book [{:keys [exponent figures mid bids asks]}]
  (let [step (step-units figures mid)
        side (fn [round units]
               (->> units
                    (map #(* step (round (/ % step))))
                    (filter pos?)
                    distinct
                    (mapv #(hash-map :px (units->px exponent %) :sz "1"))))]
    (when (>= step 1)
      [(side js/Math.floor bids) (side js/Math.ceil asks)])))

(deftest grouped-books-on-the-exchange-step-are-always-compatible-property-test
  (let [result (tc/quick-check
                400
                (prop/for-all [quotes quoted-book-gen]
                  (let [book (grouped-book quotes)]
                    (or (nil? book)
                        (true? (l2/grouped-levels-compatible? (:figures quotes) book))))))]
    (is (:pass? result) (pr-str (:shrunk result)))))

(deftest grouped-books-with-one-off-step-level-are-never-compatible-property-test
  (let [result (tc/quick-check
                400
                (prop/for-all [quotes quoted-book-gen
                               ask? gen/boolean]
                  (let [{:keys [exponent figures mid bids]} quotes
                        step (step-units figures mid)
                        fine-step (/ step 10)
                        [grouped-bids grouped-asks :as book] (grouped-book quotes)
                        stray-units (+ (* step (inc (js/Math.ceil (/ mid step)))) (/ fine-step 2))
                        stray {:px (units->px exponent stray-units) :sz "1"}]
                    (or (nil? book)
                        (not (js/Number.isInteger stray-units))
                        (empty? bids)
                        (false? (boolean
                                 (l2/grouped-levels-compatible?
                                  figures
                                  (if ask?
                                    [grouped-bids (conj grouped-asks stray)]
                                    [(conj grouped-bids stray) grouped-asks]))))))))]
    (is (:pass? result) (pr-str (:shrunk result)))))
