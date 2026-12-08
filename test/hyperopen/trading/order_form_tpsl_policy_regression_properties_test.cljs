(ns hyperopen.trading.order-form-tpsl-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.state.trading :as trading]
            [hyperopen.trading.order-form-tpsl-policy :as policy]
            [hyperopen.trading.order-form-transitions :as transitions]
            [hyperopen.views.trade.order-form-component-sections :as sections]
            [hyperopen.views.trade.order-form-feedback :as feedback]))

(def ^:private unit-gen
  (gen/elements [:usd :roe-percent :position-percent]))

(def ^:private offset-cents-gen
  (gen/one-of [(gen/choose 1 999)
               (gen/choose 1 1000000)]))

(def ^:private usd-size-gen
  (gen/elements [0.5 1 2 4 5 8 10 20 25 40 50]))

(def ^:private exact-trigger-case-gen
  (gen/let [unit unit-gen
            inverse gen/boolean
            cents offset-cents-gen
            size usd-size-gen
            leverage (gen/choose 1 50)
            base-units (gen/choose 1 100000)
            per-leverage-units (gen/choose 1 2000)]
    {:unit unit
     :inverse inverse
     :cents cents
     :size size
     :leverage leverage
     :baseline (if (= unit :roe-percent)
                 (* leverage per-leverage-units)
                 base-units)}))

(defn- exact-trigger-move
  [{:keys [unit cents size leverage baseline]}]
  (case unit
    :usd (/ cents (* 100 size))
    :roe-percent (/ (* baseline cents) (* leverage 10000))
    :position-percent (/ (* baseline cents) 10000)))

(defn- exact-trigger-positive?
  [{:keys [inverse baseline] :as trigger-case}]
  (pos? (if inverse
          (- baseline (exact-trigger-move trigger-case))
          (+ baseline (exact-trigger-move trigger-case)))))

(defn- offset-params
  [{:keys [unit inverse size leverage baseline]}]
  {:baseline baseline
   :size size
   :leverage leverage
   :inverse inverse
   :unit unit})

(deftest typed-cent-offset-round-trips-through-trigger-without-losing-a-cent-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [trigger-case exact-trigger-case-gen]
                  (let [params (offset-params trigger-case)
                        offset (/ (:cents trigger-case) 100)
                        trigger (policy/trigger-from-offset-input
                                 (assoc params :raw-input (str offset)))]
                    (if (exact-trigger-positive? trigger-case)
                      (and (= offset (policy/offset-value-from-trigger
                                      (assoc params :trigger trigger)))
                           (= (policy/offset-display-from-trigger (assoc params :trigger trigger))
                              (str offset)))
                      (= "" trigger)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private finite-positive-double-gen
  (gen/double* {:min 0.000001 :max 1000000 :infinite? false :NaN? false}))

(def ^:private raw-offset-text-gen
  (gen/fmap str (gen/double* {:min 0.000001 :max 100000 :infinite? false :NaN? false})))

(defn- fractional-digit-count
  [text]
  (let [[_ fraction] (str/split text #"\." 2)]
    (count (or fraction ""))))

(deftest trigger-from-offset-input-never-exceeds-five-fractional-digits-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [unit unit-gen
                               inverse gen/boolean
                               baseline finite-positive-double-gen
                               size finite-positive-double-gen
                               leverage (gen/choose 1 100)
                               raw-input raw-offset-text-gen]
                  (let [trigger (policy/trigger-from-offset-input {:raw-input raw-input
                                                                   :baseline baseline
                                                                   :size size
                                                                   :leverage leverage
                                                                   :inverse inverse
                                                                   :unit unit})]
                    (<= (fractional-digit-count trigger) 5))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private order-type-gen
  (gen/elements [:market :limit :stop-market :stop-limit :take-market :take-limit :scale :twap]))

(def ^:private raw-order-form-ui-gen
  (gen/let [panel-open? gen/boolean
            dropdown-open? gen/boolean
            entry-mode (gen/elements [:market :limit :pro])]
    (assoc (trading/default-order-form-ui)
           :tpsl-panel-open? panel-open?
           :tpsl-unit-dropdown-open? dropdown-open?
           :entry-mode entry-mode)))

(defn- perp-state
  [form-overrides ui]
  {:active-asset "BTC"
   :active-market {:coin "BTC"
                   :quote "USDC"
                   :mark 100
                   :maxLeverage 50
                   :market-type :perp
                   :szDecimals 4}
   :asset-contexts {:BTC {:idx 0}}
   :orderbooks {"BTC" {:bids [{:px "99"}]
                       :asks [{:px "101"}]}}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                   :totalMarginUsed "250"}}}
   :order-form (merge (trading/default-order-form) form-overrides)
   :order-form-ui ui
   :order-form-runtime (trading/default-order-form-runtime)})

(deftest tpsl-unit-dropdown-is-never-open-while-tpsl-panel-is-closed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [order-type order-type-gen
                               ui raw-order-form-ui-gen]
                  (let [effective-ui (trading/order-form-ui-state
                                      (perp-state {:type order-type} ui))]
                    (or (true? (:tpsl-panel-open? effective-ui))
                        (false? (boolean (:tpsl-unit-dropdown-open? effective-ui)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selecting-a-tpsl-unit-closes-the-unit-dropdown-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [order-type (gen/elements [:market :limit :stop-market :stop-limit
                                                         :take-market :take-limit :twap])
                               unit (gen/elements [:usd :roe-percent :position-percent :percent "usd"])]
                  (let [ui (assoc (trading/default-order-form-ui)
                                  :tpsl-panel-open? true
                                  :tpsl-unit-dropdown-open? true)
                        state (perp-state {:type order-type :price "100" :size "1"} ui)
                        transition (transitions/update-order-form state [:tpsl :unit] unit)
                        next-ui (trading/order-form-ui-state (merge state transition))]
                    (false? (boolean (:tpsl-unit-dropdown-open? next-ui))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private digit-text-gen
  (gen/fmap #(apply str %) (gen/vector (gen/elements [\0 \1 \2 \3 \4 \5 \6 \7 \8 \9]) 1 3)))

(def ^:private typed-offset-text-gen
  (gen/let [leading-zero? gen/boolean
            whole digit-text-gen
            dot? gen/boolean
            fraction (gen/fmap #(apply str %)
                               (gen/vector (gen/elements [\0 \1 \2 \5 \9]) 0 2))
            trailing-zeros (gen/elements ["" "0" "00"])]
    (str (when leading-zero? "0")
         whole
         (when dot? (str "." fraction trailing-zeros)))))

(def ^:private tpsl-ticket-gen
  (gen/let [side (gen/elements [:buy :sell])
            leg (gen/elements [:tp :sl])
            unit unit-gen
            price (gen/choose 1 100000)
            size (gen/elements ["0.5" "1" "2" "3" "10"])
            leverage (gen/choose 1 40)
            text typed-offset-text-gen]
    {:side side
     :leg leg
     :unit unit
     :price (str price)
     :size size
     :leverage leverage
     :text text}))

(defn- tpsl-ticket-state
  [{:keys [side unit price size leverage]}]
  (perp-state {:type :limit
               :side side
               :price price
               :size size
               :ui-leverage leverage
               :tpsl {:unit unit}}
              (assoc (trading/default-order-form-ui)
                     :entry-mode :limit
                     :tpsl-panel-open? true)))

(defn- panel-offsets
  [state]
  (let [form (trading/order-form-draft state)]
    (feedback/tpsl-panel-model state
                               form
                               (:side form)
                               (:ui-leverage form)
                               {:show-limit-like-controls? true})))

(deftest typed-tpsl-offset-text-is-shown-verbatim-in-the-panel-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [leg text] :as ticket} tpsl-ticket-gen]
                  (let [state (tpsl-ticket-state ticket)
                        typed (merge state (transitions/update-order-form state [leg :offset-input] text))
                        panel (panel-offsets typed)
                        shown (get panel (if (= leg :tp) :tp-offset :sl-offset))]
                    (and (= text (get-in (trading/order-form-draft typed) [leg :offset-input]))
                         (= text shown)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest changing-tpsl-unit-discards-both-typed-offsets-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ticket tpsl-ticket-gen
                               other-text typed-offset-text-gen
                               next-unit (gen/elements [:usd :roe-percent :position-percent])]
                  (let [state (tpsl-ticket-state ticket)
                        typed (as-> state s
                                (merge s (transitions/update-order-form s [:tp :offset-input] (:text ticket)))
                                (merge s (transitions/update-order-form s [:sl :offset-input] other-text)))
                        switched (merge typed (transitions/update-order-form typed [:tpsl :unit] next-unit))
                        form (trading/order-form-draft switched)]
                    (and (= "" (get-in form [:tp :offset-input]))
                         (= "" (get-in form [:sl :offset-input]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest editing-a-trigger-directly-discards-only-that-legs-typed-offset-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ticket tpsl-ticket-gen
                               other-text typed-offset-text-gen
                               edited-leg (gen/elements [:tp :sl])
                               trigger (gen/fmap str (gen/choose 1 200000))]
                  (let [state (tpsl-ticket-state ticket)
                        typed (as-> state s
                                (merge s (transitions/update-order-form s [:tp :offset-input] (:text ticket)))
                                (merge s (transitions/update-order-form s [:sl :offset-input] other-text)))
                        edited (merge typed (transitions/update-order-form typed [edited-leg :trigger] trigger))
                        form (trading/order-form-draft edited)
                        untouched-leg (if (= edited-leg :tp) :sl :tp)
                        untouched-text (if (= edited-leg :tp) other-text (:text ticket))]
                    (and (= "" (get-in form [edited-leg :offset-input]))
                         (= untouched-text (get-in form [untouched-leg :offset-input]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- hiccup-nodes
  [node]
  (filter vector?
          (tree-seq #(or (vector? %) (seq? %))
                    #(if (vector? %) (rest %) %)
                    node)))

(defn- unit-toggle-buttons
  [node]
  (filter #(and (= :button (first %))
                (str/starts-with? (str (get-in % [1 :aria-label])) "TP/SL gain-loss unit:"))
          (hiccup-nodes node)))

(defn- unit-menus
  [node]
  (filter #(= "listbox" (get-in % [1 :role])) (hiccup-nodes node)))

(deftest gain-and-loss-rows-both-toggle-the-single-tpsl-unit-menu-property-test
  (let [toggle-handler [[:actions/toggle-tpsl-unit-dropdown]]
        result (tc/quick-check
                150
                (prop/for-all [unit (gen/elements [:usd :roe-percent :position-percent :percent nil])
                               dropdown-open? gen/boolean
                               tp-offset typed-offset-text-gen
                               sl-offset typed-offset-text-gen]
                  (let [node (sections/tp-sl-panel {:form {:tp {:trigger "110"} :sl {:trigger "90"}}
                                                    :unit unit
                                                    :unit-dropdown-open? dropdown-open?
                                                    :tp-offset tp-offset
                                                    :sl-offset sl-offset}
                                                   {:on-toggle-unit-dropdown toggle-handler
                                                    :on-close-unit-dropdown [[:actions/close-tpsl-unit-dropdown]]
                                                    :on-unit-dropdown-keydown [[:actions/handle-tpsl-unit-dropdown-keydown]]
                                                    :on-select-tpsl-unit (fn [u] [[:actions/update-order-form [:tpsl :unit] u]])})
                        toggles (unit-toggle-buttons node)]
                    (and (= 2 (count toggles))
                         (every? #(= toggle-handler (get-in % [1 :on :click])) toggles)
                         (= 1 (count (unit-menus node)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
