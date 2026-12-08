(ns hyperopen.account.history.position-tpsl-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-tpsl :as position-tpsl]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.position-tpsl-modal :as position-tpsl-modal]))

(def ^:private position-gen
  (gen/let [entry-cents (gen/choose 100 10000000)
            size-units (gen/choose 20 1000000)
            short? gen/boolean
            configure? gen/boolean
            configured-permille (gen/choose 100 1000)]
    (let [entry (/ entry-cents 100)
          size (/ size-units 1000)]
      {:entry entry
       :size size
       :short? short?
       :configure? configure?
       :configured-size (/ (js/Math.round (* size configured-permille)) 1000)})))

(defn- position-row
  [{:keys [entry size short?]}]
  {:position {:coin "xyz:NVDA"
              :szi (str (when short? "-") (.toFixed size 3))
              :entryPx (.toFixed entry 2)
              :positionValue (.toFixed (* entry size) 2)
              :leverage {:value 10}
              :marginUsed (.toFixed (/ (* entry size) 10) 2)}
   :dex "xyz"})

(defn- opened-modal
  [{:keys [configure? configured-size] :as position}]
  (cond-> (assoc (position-tpsl/from-position-row (position-row position))
                 :error "stale error")
    configure? (-> (position-tpsl/set-configure-amount true)
                   (position-tpsl/set-modal-field [:size-input] (.toFixed configured-size 3))
                   (assoc :error "stale error"))))

(defn- active-size
  [{:keys [configure? configured-size size]}]
  (if configure? configured-size size))

(defn- pnl-text
  [position fraction-permille]
  (.toFixed (* (/ fraction-permille 1000)
               (:entry position)
               (active-size position))
            8))

(defn- approx=
  [expected actual size]
  (<= (js/Math.abs (- expected actual))
      (+ (* 1e-9 (js/Math.abs expected)) (* size 1e-8) 1e-9)))

(defn- price-on-side?
  [price entry above?]
  (if above?
    (> price entry)
    (< price entry)))

(deftest tp-gain-input-round-trips-through-estimated-gain-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [position position-gen
                               fraction-permille (gen/choose 1 900)]
                  (let [gain-text (pnl-text position fraction-permille)
                        gain (js/parseFloat gain-text)
                        modal (position-tpsl/set-modal-field (opened-modal position) [:tp-gain] gain-text)
                        tp-price (js/parseFloat (:tp-price modal))]
                    (and (nil? (:error modal))
                         (approx= gain (position-tpsl/estimated-gain-usd modal) (active-size position))
                         (price-on-side? tp-price (:entry position) (not (:short? position)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest sl-loss-input-round-trips-through-estimated-loss-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [position position-gen
                               fraction-permille (gen/choose 1 900)]
                  (let [loss-text (pnl-text position fraction-permille)
                        loss (js/parseFloat loss-text)
                        modal (position-tpsl/set-modal-field (opened-modal position) [:sl-loss] loss-text)
                        sl-price (js/parseFloat (:sl-price modal))]
                    (and (nil? (:error modal))
                         (approx= loss (position-tpsl/estimated-loss-usd modal) (active-size position))
                         (price-on-side? sl-price (:entry position) (:short? position))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unparseable-pnl-text-gen
  (gen/elements ["" "   " "invalid" "abc" "--" "$"]))

(deftest unparseable-gain-or-loss-input-clears-target-price-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [position position-gen
                               field (gen/elements [[:tp-gain :tp-price] [:sl-loss :sl-price]])
                               text unparseable-pnl-text-gen]
                  (let [[input-path price-key] field
                        modal (-> (opened-modal position)
                                  (assoc price-key "123.45")
                                  (position-tpsl/set-modal-field [input-path] text))]
                    (and (= "" (get modal price-key))
                         (nil? (:error modal))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- event-keyword?
  [value]
  (and (keyword? value)
       (some? (namespace value))
       (str/starts-with? (namespace value) "event")))

(defn- rendered-actions
  [view]
  (->> (hiccup/find-all-nodes view #(and (vector? %) (map? (second %)) (map? (get-in % [1 :on]))))
       (mapcat #(vals (get-in % [1 :on])))
       (filter vector?)
       (mapcat identity)
       (filter vector?)))

(defn- resolve-placeholders
  [action event-value]
  (mapv (fn [arg]
          (if (and (vector? arg) (event-keyword? (first arg)))
            event-value
            arg))
        action))

(defn- dispatch-input
  [modal view field-path typed]
  (let [action (some (fn [action]
                       (when (and (= :actions/set-position-tpsl-modal-field (first action))
                                  (= field-path (second action)))
                         action))
                     (rendered-actions view))]
    (when action
      (let [[_ path value] (resolve-placeholders action typed)]
        (position-tpsl/set-modal-field modal path value)))))

(def ^:private view-modal-gen
  (gen/let [position position-gen
            limit-price? gen/boolean
            anchor (gen/elements [nil
                                  {:left 390 :right 414 :top 884 :bottom 908
                                   :width 24 :height 24
                                   :viewport-width 430 :viewport-height 932}
                                  {:left 900 :right 940 :top 300 :bottom 330
                                   :width 40 :height 30
                                   :viewport-width 1440 :viewport-height 900}])]
    {:position position
     :modal (assoc (opened-modal position)
                   :limit-price? limit-price?
                   :anchor anchor)}))

(deftest rendered-modal-actions-never-carry-bare-event-keywords-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [modal]} view-modal-gen]
                  (let [actions (rendered-actions (position-tpsl-modal/position-tpsl-modal-view modal))]
                    (and (seq actions)
                         (not-any? #(some event-keyword? %) actions)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest typing-into-rendered-gain-and-loss-inputs-sets-target-prices-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [position modal]} view-modal-gen
                               fraction-permille (gen/choose 1 900)]
                  (let [view (position-tpsl-modal/position-tpsl-modal-view modal)
                        typed (pnl-text position fraction-permille)
                        amount (js/parseFloat typed)
                        size (active-size position)
                        after-gain (dispatch-input modal view [:tp-gain] typed)
                        after-loss (dispatch-input modal view [:sl-loss] typed)]
                    (and (some? after-gain)
                         (some? after-loss)
                         (approx= amount (position-tpsl/estimated-gain-usd after-gain) size)
                         (approx= amount (position-tpsl/estimated-loss-usd after-loss) size)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
