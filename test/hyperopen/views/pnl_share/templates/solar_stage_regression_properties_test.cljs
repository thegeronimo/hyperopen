(ns hyperopen.views.pnl-share.templates.solar-stage-regression-properties-test
  (:require [cljs.test :refer [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.pnl-share.card-data :as card-data]
            [hyperopen.views.pnl-share.card-view :as card-view]
            [hyperopen.views.pnl-share.templates.solar-stage :as stage]
            [hyperopen.views.pnl-share.type :as type]))

(def ^:private now-ms
  1787356320000)

(def ^:private toggle-labels
  {:show-funding? "FUNDING"
   :show-size? "POSITION SIZE"
   :show-handle? "WALLET"
   :show-pnl? "DOLLAR P&L"})

(def ^:private solar-template-gen
  (gen/elements [:solar-courier :solar-eclipse]))

(def ^:private outcome-gen
  (gen/elements [:win :loss :flat]))

(def ^:private toggles-gen
  (gen/fmap (fn [flags] (zipmap (keys toggle-labels) flags))
            (gen/vector gen/boolean 4)))

(def ^:private referral-gen
  (gen/elements [nil "sleepy"]))

(defn- row-for
  [outcome pnl-magnitude]
  {:type "oneWay"
   :position {:coin "NVDA"
              :szi "5"
              :entryPx "143.036"
              :markPx "147.38"
              :positionValue "736.9"
              :unrealizedPnl (case outcome
                               :win pnl-magnitude
                               :loss (str "-" pnl-magnitude)
                               "0")
              :returnOnEquity (case outcome :win "0.304" :loss "-0.304" "0")
              :liquidationPx "120.4"
              :marginUsed "71.5"
              :leverage {:type "cross" :value 10}
              :cumFunding {:allTime "0.82" :sinceOpen "0.82"}}})

(defn- card-for
  [{:keys [template outcome options referral-code pnl-magnitude fills]}]
  (card-data/position-card-data
   (positions-vm/position-row-vm (row-for outcome (or pnl-magnitude "21.73")))
   {:owner-address "0x1234567890abcdef1234567890abcdef12345678"
    :referral-code referral-code
    :site-origin "https://hyperopen.xyz"
    :now-ms now-ms
    :fills (or fills [])
    :template template
    :options options}))

(defn- tree-for
  [scenario]
  (card-view/card-svg (card-for scenario)))

(defn- nodes
  [tree]
  (filter vector? (tree-seq (some-fn vector? seq?) seq tree)))

(defn- strings
  [tree]
  (->> (tree-seq (some-fn vector? seq?) seq tree)
       (filter string?)
       set))

(defn- attrs-of
  [node]
  (when (map? (second node)) (second node)))

(defn- scales-in
  [transform]
  (map (fn [[_ factor]] (js/parseFloat factor))
       (re-seq #"scale\(([-0-9.eE]+)" (or transform ""))))

(defn- artwork-scale
  [tree]
  (letfn [(walk [node scale]
            (cond
              (and (vector? node) (= :image (first node))) [scale]
              (vector? node) (let [own (reduce * 1 (scales-in (:transform (attrs-of node))))]
                               (mapcat #(walk % (* scale own)) (rest node)))
              (seq? node) (mapcat #(walk % scale) node)
              :else []))]
    (first (walk tree 1))))

(defn- base-group
  [tree]
  (->> (nodes tree)
       (filter #(= "pnl-share-solar-base" (:data-role (attrs-of %))))
       first))

(defn- layers-above-footer
  [tree]
  (let [root-children (remove map? (rest tree))
        base (base-group tree)]
    {:backdrops (filterv #(and (vector? %) (= :rect (first %))) root-children)
     :base-attrs (attrs-of base)
     :layers (vec (butlast (remove map? (rest base))))}))

(def ^:private font-by-face
  (into {}
        (map (fn [[font-key {:keys [family weight style]}]]
               [[(get @#'type/family-fallbacks family) weight style] font-key]))
        type/fonts))

(defn- text-runs
  [tree]
  (letfn [(walk [node in-details?]
            (cond
              (vector? node)
              (let [attrs (attrs-of node)
                    details? (or in-details? (= "pnl-share-details" (:data-role attrs)))]
                (if (= :text (first node))
                  [{:details? details? :attrs attrs :content (last node)}]
                  (mapcat #(walk % details?) (rest node))))
              (seq? node) (mapcat #(walk % in-details?) node)
              :else []))]
    (walk tree false)))

(defn- run-box
  [{:keys [attrs content]}]
  (let [{:keys [x y font-size font-family font-weight font-style text-anchor
                letter-spacing textLength]} attrs
        font (get font-by-face [font-family font-weight font-style])
        width (or textLength (type/text-width font content font-size (or letter-spacing 0)))
        left (case text-anchor
               "end" (- x width)
               "middle" (- x (/ width 2))
               x)]
    {:left left :right (+ left width) :top (- y font-size) :bottom y}))

(defn- detail-columns
  [runs]
  (let [boxes (map run-box runs)
        lefts (vec (sort (distinct (map :left boxes))))
        widest (apply max (map #(- (:right %) (:left %)) boxes))
        pitch (if (< 1 (count lefts)) (- (second lefts) (first lefts)) widest)]
    {:left (first lefts)
     :right (+ (peek lefts) pitch)
     :top (apply min (map :top boxes))
     :bottom (apply max (map :bottom boxes))
     :count (count lefts)}))

(defn- overlaps?
  [a b]
  (and (< (:left a) (:right b)) (< (:left b) (:right a))
       (< (:top a) (:bottom b)) (< (:top b) (:bottom a))))

(defn- scenario-gen
  [options-gen]
  (gen/let [template solar-template-gen
            outcome outcome-gen
            options options-gen
            referral-code referral-gen]
    {:template template :outcome outcome :options options :referral-code referral-code}))

(def ^:private long-referral-gen
  (gen/one-of [referral-gen
               (gen/elements ["X" "hyperliquidwhale2026"])
               (gen/fmap str/join (gen/vector gen/char-alphanumeric 1 20))]))

(def ^:private opening-fills-gen
  (gen/one-of [(gen/return [])
               (gen/fmap (fn [opened] [{:coin "NVDA" :time opened :startPosition "0"
                                        :dir "Open Long"}])
                         (gen/one-of [(gen/choose 0 (- now-ms 60000))
                                      (gen/elements [0 (- now-ms 420000)
                                                     (- now-ms 259200000)])]))]))

(def ^:private pnl-magnitude-gen
  (gen/elements ["21.73" "0.01" "4521.5" "123456789.12"]))

(def ^:private crowded-scenario-gen
  (gen/let [scenario (scenario-gen (gen/one-of [(gen/return (zipmap (keys toggle-labels)
                                                                      (repeat true)))
                                                toggles-gen]))
            referral-code long-referral-gen
            fills opening-fills-gen
            pnl-magnitude pnl-magnitude-gen]
    (assoc scenario :referral-code referral-code :fills fills :pnl-magnitude pnl-magnitude)))

(deftest solar-artwork-fills-the-card-width-and-nothing-above-the-footer-moves-when-fields-are-ticked-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario (scenario-gen toggles-gen)]
                  (let [tree (tree-for scenario)
                        plain (tree-for (assoc scenario :options {}))
                        card-width (:width (attrs-of tree))]
                    (and (== card-width (* stage/design-width (artwork-scale tree)))
                         (== card-width (* stage/design-width (artwork-scale plain)))
                         (= (layers-above-footer plain) (layers-above-footer tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest no-other-solar-text-enters-the-ticked-field-columns-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario crowded-scenario-gen]
                  (let [data (card-for scenario)
                        runs (text-runs (card-view/card-svg data))
                        detail-runs (filter :details? runs)
                        entries (stage/detail-entries data)]
                    (if (empty? entries)
                      (empty? detail-runs)
                      (let [columns (detail-columns detail-runs)]
                        (and (= (count entries) (:count columns))
                             (not-any? #(overlaps? columns (run-box %))
                                       (remove :details? runs))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- text-node-for
  [tree content]
  (->> (nodes tree)
       (filter #(and (= :text (first %)) (= content (last %))))
       first))

(defn- site-link-node
  [tree data]
  (->> (nodes tree)
       (filter #(and (= :text (first %))
                     (string? (last %))
                     (str/starts-with? (last %) (:site-label data))))
       first))

(defn- footer-row-ys
  [data]
  (let [tree (card-view/card-svg data)
        footer (last (remove map? (rest (base-group tree))))
        rules (filter #(= :line (first %)) (nodes footer))]
    (into [(:y (attrs-of (site-link-node tree data)))
           (:y (attrs-of (text-node-for tree (stage/held-label data))))]
          (mapcat (juxt (comp :y1 attrs-of) (comp :y2 attrs-of)))
          rules)))

(def ^:private held-scenario-gen
  (gen/let [scenario (scenario-gen toggles-gen)
            referral-code long-referral-gen
            opened (gen/one-of [(gen/choose 0 (- now-ms 60000))
                                (gen/elements [(- now-ms 420000) (- now-ms 259200000)])])]
    (assoc scenario
           :referral-code referral-code
           :fills [{:coin "NVDA" :time opened :startPosition "0" :dir "Open Long"}])))

(deftest solar-footer-row-moves-as-one-unit-and-only-eclipse-drops-it-for-ticked-fields-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario held-scenario-gen]
                  (let [data (card-for scenario)
                        plain-data (card-for (assoc scenario :options {}))
                        ticked? (boolean (seq (stage/detail-entries data)))
                        shifts (map - (footer-row-ys data) (footer-row-ys plain-data))
                        shift (first shifts)]
                    (and (some? (stage/held-label data))
                         (= (count (footer-row-ys data)) (count (footer-row-ys plain-data)))
                         (every? number? (footer-row-ys data))
                         (apply = shifts)
                         (if (= :solar-eclipse (:template scenario))
                           (= ticked? (pos? shift))
                           (zero? shift))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private short-referral-code-gen
  (gen/fmap str/join
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")) 1 8)))

(deftest solar-footer-link-for-codes-up-to-eight-characters-is-fitted-never-squeezed-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario (scenario-gen toggles-gen)
                               referral-code short-referral-code-gen]
                  (let [data (card-for (assoc scenario :referral-code referral-code))
                        link (attrs-of (site-link-node (card-view/card-svg data) data))]
                    (and (some? link)
                         (nil? (:textLength link))
                         (nil? (:lengthAdjust link))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest solar-cards-never-open-a-detail-strip-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario (scenario-gen toggles-gen)]
                  (let [tree (tree-for scenario)
                        roles (set (keep (comp :data-role attrs-of) (nodes tree)))
                        texts (strings tree)]
                    (and (not (contains? roles "pnl-share-detail-strip"))
                         (not (contains? texts "AS OF"))
                         (not (contains? texts "REFERRAL"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ticked-field-labels-and-values-appear-iff-their-toggle-is-on-property-test
  (let [value-key {:show-funding? :funding-text
                   :show-size? :size-text
                   :show-handle? :handle-text
                   :show-pnl? :pnl-text}
        result (tc/quick-check
                120
                (prop/for-all [scenario (scenario-gen toggles-gen)]
                  (let [data (card-for scenario)
                        texts (strings (card-view/card-svg data))]
                    (every?
                     (fn [[toggle label]]
                       (let [value (get data (value-key toggle))
                             expected? (and (get (:options scenario) toggle) (some? value))]
                         (if expected?
                           (and (contains? texts label) (contains? texts value))
                           (not (contains? texts label)))))
                     toggle-labels))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest detail-entries-follow-the-ticked-fields-in-designer-order-property-test
  (let [order ["FUNDING" "POSITION SIZE" "WALLET" "DOLLAR P&L"]
        result (tc/quick-check
                150
                (prop/for-all [scenario (scenario-gen toggles-gen)]
                  (let [data (card-for scenario)
                        labels (mapv first (stage/detail-entries data))
                        ticked (filterv #(get (:options scenario) (key %)) toggle-labels)
                        wanted (set (map val ticked))]
                    (and (every? wanted labels)
                         (= labels (filterv (set labels) order))
                         (every? string? (map second (stage/detail-entries data)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest solar-footer-prints-the-referral-link-only-when-there-is-a-code-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario (scenario-gen toggles-gen)]
                  (let [texts (strings (tree-for scenario))
                        code? (some? (:referral-code scenario))]
                    (and (= code? (contains? texts "hyperopen.xyz/join/sleepy"))
                         (= (not code?) (contains? texts "hyperopen.xyz"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
