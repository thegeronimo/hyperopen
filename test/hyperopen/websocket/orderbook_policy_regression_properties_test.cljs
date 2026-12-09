(ns hyperopen.websocket.orderbook-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.i18n.locale :as i18n-locale]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.l2-orderbook.model :as model]
            [hyperopen.views.l2-orderbook.panel :as panel]
            [hyperopen.websocket.orderbook-policy :as policy]))

(def ^:private ask-tick-offset 100000)

(def ^:private expected-default-depth 80)

(defn- tick->px [tick decimals]
  (.toFixed (/ tick (js/Math.pow 10 decimals)) decimals))

(def ^:private size-text-gen
  (gen/fmap (fn [[quarters fixed-digits]]
              (if (some? fixed-digits)
                (.toFixed (/ quarters 4) fixed-digits)
                (str (/ quarters 4))))
            (gen/tuple (gen/choose 1 40000)
                       (gen/elements [nil nil 2 4]))))

(defn- levels-gen [tick-offset decimals level-count]
  (gen/bind
   (gen/tuple (gen/vector-distinct (gen/choose 1 (dec ask-tick-offset))
                                   {:num-elements level-count})
              (gen/vector size-text-gen level-count))
   (fn [[ticks sizes]]
     (gen/shuffle
      (mapv (fn [tick size]
              {:px (tick->px (+ tick-offset tick) decimals)
               :sz size})
            ticks
            sizes)))))

(defn- book-with-level-counts-gen [level-counts-gen]
  (gen/bind
   (gen/tuple (gen/choose 0 3) level-counts-gen)
   (fn [[decimals [bid-count ask-count]]]
     (gen/fmap (fn [[bids asks]]
                 {:decimals decimals
                  :bids bids
                  :asks asks})
               (gen/tuple (levels-gen 0 decimals bid-count)
                          (levels-gen ask-tick-offset decimals ask-count))))))

(defn- book-gen [min-levels max-levels]
  (book-with-level-counts-gen (gen/tuple (gen/choose min-levels max-levels)
                                         (gen/choose min-levels max-levels))))

(def ^:private deep-side-level-count-gen
  (gen/frequency [[2 (gen/choose 0 20)]
                  [2 (gen/choose 10 80)]
                  [1 (gen/choose 81 86)]]))

(def ^:private deep-book-gen
  (book-with-level-counts-gen
   (gen/fmap (fn [[deep-count shallow-count deep-bids?]]
               (if deep-bids?
                 [deep-count shallow-count]
                 [shallow-count deep-count]))
             (gen/tuple deep-side-level-count-gen (gen/choose 0 3) gen/boolean))))

(defn- price-of [level]
  (js/parseFloat (:px level)))

(defn- size-of [level]
  (js/parseFloat (:sz level)))

(defn- numeric-level [level]
  {:px (price-of level)
   :sz (size-of level)})

(defn- best-first-bids [bids]
  (vec (sort-by price-of > bids)))

(defn- best-first-asks [asks]
  (vec (sort-by price-of < asks)))

(defn- running-sums [xs]
  (vec (rest (reductions + 0 xs))))

(defn- close? [a b]
  (and (number? a)
       (number? b)
       (<= (js/Math.abs (- a b))
           (* 1e-9 (max 1 (js/Math.abs b))))))

(defn- all-close? [xs ys]
  (and (= (count xs) (count ys))
       (every? true? (map close? xs ys))))

(defn- non-increasing? [xs]
  (every? (fn [[a b]] (>= a b)) (partition 2 1 xs)))

(defn- same-levels? [xs ys]
  (= (frequencies xs) (frequencies ys)))

(defn- group-thousands [integer-digits]
  (str/replace integer-digits #"\B(?=(\d{3})+(?!\d))" ","))

(defn- en-us-fixed [value decimals]
  (let [[integer-digits fraction-digits] (str/split (.toFixed value decimals) #"\.")]
    (str (group-thousands integer-digits)
         (when fraction-digits (str "." fraction-digits)))))

(defn- en-us-up-to [value max-decimals]
  (let [[integer-digits fraction-digits] (str/split (.toFixed value max-decimals) #"\.")
        significant-fraction (str/replace (or fraction-digits "") #"0+$" "")]
    (str (group-thousands integer-digits)
         (when (seq significant-fraction) (str "." significant-fraction)))))

(defn- row-projection [row]
  [(price-of row)
   (:cum-size row)
   (:cum-value row)
   (get-in row [:display :price])
   (get-in row [:display :total])
   (get-in row [:display :size :quote])
   (get-in row [:display :bar-width])
   (get-in row [:display :bar-scale])])

(defn- snapshot-projection [snapshot]
  {:spread (:spread snapshot)
   :max-total-by-unit (:max-total-by-unit snapshot)
   :price-decimals (:price-decimals snapshot)
   :best-bid (some-> (:best-bid snapshot) price-of)
   :best-ask (some-> (:best-ask snapshot) price-of)
   :bids (mapv row-projection (:desktop-bids snapshot))
   :asks (mapv row-projection (:desktop-asks snapshot))})

(defn- cumulative-matches-reference? [rows best-first-levels]
  (and (= (mapv price-of rows) (mapv price-of best-first-levels))
       (= (mapv :cum-size rows)
          (running-sums (map size-of best-first-levels)))
       (all-close? (mapv :cum-value rows)
                   (running-sums (map #(* (price-of %) (size-of %))
                                      best-first-levels)))))

(deftest string-and-numeric-books-render-identically-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} (book-gen 0 10)
                               max-levels (gen/elements [nil 3 8 80])]
                  (let [string-snapshot (policy/build-render-snapshot bids asks max-levels)
                        numeric-snapshot (policy/build-render-snapshot (mapv numeric-level bids)
                                                                       (mapv numeric-level asks)
                                                                       max-levels)]
                    (= (snapshot-projection string-snapshot)
                       (snapshot-projection numeric-snapshot)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest level-helpers-treat-numeric-strings-as-their-numbers-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [bids asks]} (book-gen 1 8)
                               decimals (gen/choose 0 8)
                               size-unit (gen/elements [:base :quote])]
                  (let [numeric-bids (mapv numeric-level bids)
                        numeric-asks (mapv numeric-level asks)
                        bid (first bids)
                        ask (first asks)
                        string-totals (policy/calculate-cumulative-totals bids)
                        numeric-totals (policy/calculate-cumulative-totals numeric-bids)]
                    (and (= (policy/format-level-price (:px bid) decimals)
                            (policy/format-level-price (price-of bid) decimals))
                         (= (policy/format-total (:sz ask) :decimals decimals)
                            (policy/format-total (size-of ask) :decimals decimals))
                         (= (policy/format-percent (:px ask) decimals)
                            (policy/format-percent (price-of ask) decimals))
                         (= (policy/calculate-spread bid ask)
                            (policy/calculate-spread (numeric-level bid) (numeric-level ask)))
                         (some? (policy/calculate-spread bid ask))
                         (= (mapv (juxt :cum-size :cum-value) string-totals)
                            (mapv (juxt :cum-size :cum-value) numeric-totals))
                         (every? number? (map :cum-size string-totals))
                         (= (policy/get-max-cumulative-total string-totals size-unit)
                            (policy/get-max-cumulative-total numeric-totals size-unit))
                         (= (mapv price-of (policy/sort-asks asks))
                            (mapv price-of (policy/sort-asks numeric-asks)))
                         (= (mapv price-of (policy/sort-bids bids))
                            (mapv price-of (policy/sort-bids numeric-bids)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- quick-check-in-en-us-locale [num-tests property]
  (with-redefs [i18n-locale/resolve-preferred-locale (constantly "en-US")]
    (tc/quick-check num-tests property)))

(deftest formatted-numbers-group-thousands-and-keep-the-requested-fraction-digits-property-test
  (let [result (quick-check-in-en-us-locale
                150
                (prop/for-all [tick (gen/choose 0 100000000)
                               value-decimals (gen/choose 0 4)
                               extra-decimals (gen/choose 0 4)]
                  (let [px (tick->px tick value-decimals)
                        value (js/parseFloat px)
                        decimals (+ value-decimals extra-decimals)]
                    (and (= (en-us-fixed value decimals)
                            (policy/format-level-price px decimals)
                            (policy/format-level-price value decimals))
                         (= (en-us-up-to value decimals)
                            (policy/format-total value :decimals decimals))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rendered-rows-show-grouped-prices-and-base-totals-to-eight-decimals-property-test
  (let [result (quick-check-in-en-us-locale
                100
                (prop/for-all [{:keys [bids asks]} (book-gen 1 10)]
                  (let [snapshot (policy/build-render-snapshot bids asks)
                        price-decimals (:price-decimals snapshot)
                        rows (concat (:desktop-bids snapshot) (:desktop-asks snapshot))]
                    (every? (fn [row]
                              (and (= (en-us-fixed (price-of row) price-decimals)
                                      (get-in row [:display :price]))
                                   (= (en-us-up-to (:cum-size row) 8)
                                      (get-in row [:display :total :base]))))
                            rows))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest string-level-sizes-display-verbatim-in-base-units-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} (book-gen 0 8)]
                  (let [snapshot (policy/build-render-snapshot bids asks)
                        rows (concat (:desktop-bids snapshot) (:desktop-asks snapshot))]
                    (every? (fn [row]
                              (= (:sz row) (get-in row [:display :size :base])))
                            rows))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest sorted-sides-are-descending-permutations-of-any-input-order-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [bids asks]} (book-gen 0 15)]
                  (let [sorted-bids (policy/sort-bids bids)
                        sorted-asks (policy/sort-asks asks)]
                    (and (same-levels? sorted-bids bids)
                         (same-levels? sorted-asks asks)
                         (non-increasing? (map price-of sorted-bids))
                         (non-increasing? (map price-of sorted-asks))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest live-book-best-ask-is-the-lowest-ask-for-any-input-order-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [bids asks]} (book-gen 1 15)]
                  (let [book (policy/build-book bids asks)
                        render (:render book)]
                    (and (same-levels? (:asks book) asks)
                         (non-increasing? (map price-of (:asks book)))
                         (non-increasing? (map price-of (:bids book)))
                         (= (apply min (map price-of asks)) (price-of (:best-ask render)))
                         (= (apply max (map price-of bids)) (price-of (:best-bid render)))
                         (= (mapv price-of (best-first-asks asks))
                            (mapv price-of (:display-asks render)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest render-snapshot-best-quotes-are-the-inner-prices-for-any-input-order-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} (book-gen 1 12)
                               max-levels (gen/elements [nil 1 4 80])]
                  (let [snapshot (policy/build-render-snapshot bids asks max-levels)]
                    (and (= (apply min (map price-of asks)) (price-of (:best-ask snapshot)))
                         (= (apply max (map price-of bids)) (price-of (:best-bid snapshot)))
                         (= (apply min (map price-of asks))
                            (price-of (peek (:desktop-asks snapshot))))
                         (= (apply max (map price-of bids))
                            (price-of (first (:desktop-bids snapshot))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spread-is-lowest-ask-minus-highest-bid-relative-to-the-ask-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [bids asks]} (book-gen 1 10)]
                  (let [best-ask-price (apply min (map price-of asks))
                        best-bid-price (apply max (map price-of bids))
                        expected-absolute (- best-ask-price best-bid-price)
                        snapshot-spread (:spread (policy/build-render-snapshot bids asks))
                        book-spread (get-in (policy/build-book bids asks) [:render :spread])
                        direct-spread (policy/calculate-spread (first (best-first-bids bids))
                                                               (first (best-first-asks asks)))]
                    (and (pos? expected-absolute)
                         (every? (fn [spread]
                                   (and (= expected-absolute (:absolute spread))
                                        (close? (/ (* (:percentage spread) best-ask-price) 100)
                                                expected-absolute)
                                        (< 0 (:percentage spread) 100)))
                                 [snapshot-spread book-spread direct-spread])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest cumulative-depth-accumulates-outward-from-the-spread-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} (book-gen 0 15)
                               max-levels (gen/elements [nil 1 5 12 80])]
                  (let [limit (or max-levels expected-default-depth)
                        reference-bids (vec (take limit (best-first-bids bids)))
                        reference-asks (vec (take limit (best-first-asks asks)))
                        snapshot (policy/build-render-snapshot bids asks max-levels)
                        render (:render (policy/build-book bids asks max-levels))]
                    (and (cumulative-matches-reference? (:bids-with-totals snapshot) reference-bids)
                         (cumulative-matches-reference? (:asks-with-totals snapshot) reference-asks)
                         (cumulative-matches-reference? (:desktop-bids snapshot) reference-bids)
                         (cumulative-matches-reference? (vec (rseq (:desktop-asks snapshot)))
                                                        reference-asks)
                         (cumulative-matches-reference? (:bids-with-totals render) reference-bids)
                         (cumulative-matches-reference? (:asks-with-totals render) reference-asks)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest desktop-asks-render-worst-to-best-ending-at-the-best-ask-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} (book-gen 1 15)]
                  (let [desktop-asks (:desktop-asks (policy/build-render-snapshot bids asks))
                        best-row (peek desktop-asks)
                        ask-prices (mapv price-of desktop-asks)]
                    (and (= ask-prices (sort > ask-prices))
                         (= (apply min (map price-of asks)) (price-of best-row))
                         (= (size-of best-row) (:cum-size best-row))
                         (= (:cum-size (first desktop-asks))
                            (reduce + (map size-of asks)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- top-of-book-retained? [snapshot bids asks limit]
  (let [bid-count (min (count bids) limit)
        ask-count (min (count asks) limit)]
    (and (= bid-count (count (:desktop-bids snapshot)))
         (= ask-count (count (:desktop-asks snapshot)))
         (= (mapv price-of (take bid-count (best-first-bids bids)))
            (mapv price-of (:desktop-bids snapshot)))
         (= (mapv price-of (reverse (take ask-count (best-first-asks asks))))
            (mapv price-of (:desktop-asks snapshot))))))

(defn- live-book-top-of-book-retained? [render bids asks limit]
  (and (= (mapv price-of (take limit (best-first-bids bids)))
          (mapv price-of (:display-bids render)))
       (= (mapv price-of (take limit (best-first-asks asks)))
          (mapv price-of (:display-asks render)))))

(defn- live-book-with-depth-request [bids asks depth-request]
  (if (= ::default-arity depth-request)
    (policy/build-book bids asks)
    (policy/build-book bids asks depth-request)))

(defn- render-with-depth-request [bids asks depth-request]
  (if (= ::default-arity depth-request)
    (policy/build-render-snapshot bids asks)
    (policy/build-render-snapshot bids asks depth-request)))

(defn- requested-depth [depth-request]
  (if (and (number? depth-request) (pos? depth-request))
    depth-request
    expected-default-depth))

(deftest live-book-keeps-up-to-eighty-best-levels-per-side-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} deep-book-gen
                               depth-request (gen/elements [::default-arity nil 0 -4 "40"])]
                  (let [render (:render (live-book-with-depth-request bids asks depth-request))]
                    (live-book-top-of-book-retained? render bids asks expected-default-depth))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest render-snapshot-renders-up-to-the-requested-best-levels-per-side-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} deep-book-gen
                               depth-request (gen/one-of [(gen/elements [::default-arity nil 0 -4])
                                                          (gen/choose 1 100)])]
                  (top-of-book-retained? (render-with-depth-request bids asks depth-request)
                                         bids asks (requested-depth depth-request))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest orderbook-view-model-renders-up-to-eighty-levels-of-a-live-book-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} deep-book-gen
                               orderbook-source (gen/elements [:live-book :raw-sides])
                               visible-branch (gen/elements [nil :desktop])]
                  (let [orderbook-data (if (= :live-book orderbook-source)
                                         (policy/build-book bids asks)
                                         {:bids bids :asks asks})]
                    (top-of-book-retained? (model/render-snapshot orderbook-data visible-branch)
                                           bids asks expected-default-depth))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private depth-body-layout-classes #{"flex-1" "min-h-0" "flex" "flex-col"})

(def ^:private asks-pane-layout-classes
  #{"flex-1" "min-h-0" "overflow-hidden" "flex" "flex-col" "justify-end"})

(def ^:private bids-pane-layout-classes
  #{"flex-1" "min-h-0" "overflow-hidden" "flex" "flex-col"})

(defn- render-desktop-panel [orderbook-data size-unit]
  (panel/l2-orderbook-panel "BTC"
                            {:market-type :perp :base "BTC" :quote "USDC" :szDecimals 4}
                            orderbook-data
                            {:size-unit size-unit
                             :size-unit-dropdown-visible? false
                             :price-aggregation-dropdown-visible? false
                             :price-aggregation-by-coin {"BTC" :full}}
                            nil
                            false
                            {:desktop-layout? true}))

(defn- level-row-count [pane]
  (hiccup/count-nodes pane #(= "orderbook-level-row" (get-in % [1 :data-role]))))

(defn- pane-fills-viewport? [node layout-classes]
  (and (some? node)
       (every? (hiccup/node-class-set node) layout-classes)))

(deftest desktop-panel-depth-panes-flex-fill-the-viewport-with-the-capped-book-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [bids asks]} deep-book-gen
                               orderbook-source (gen/elements [:live-book :raw-sides])
                               size-unit (gen/elements [:base :quote])]
                  (let [orderbook-data (if (= :live-book orderbook-source)
                                         (policy/build-book bids asks)
                                         {:bids bids :asks asks})
                        rendered (render-desktop-panel orderbook-data size-unit)
                        asks-pane (hiccup/find-by-data-role rendered "orderbook-asks-pane")
                        bids-pane (hiccup/find-by-data-role rendered "orderbook-bids-pane")]
                    (and (pane-fills-viewport? (hiccup/find-by-data-role rendered "orderbook-depth-body")
                                               depth-body-layout-classes)
                         (pane-fills-viewport? asks-pane asks-pane-layout-classes)
                         (pane-fills-viewport? bids-pane bids-pane-layout-classes)
                         (= (min (count asks) expected-default-depth) (level-row-count asks-pane))
                         (= (min (count bids) expected-default-depth) (level-row-count bids-pane))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
