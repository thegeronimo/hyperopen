(ns hyperopen.asset-selector.actions-regression-properties-wiring-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.app.actions :as app-actions]
            [hyperopen.asset-selector.actions :as actions]
            [hyperopen.runtime.registry-composition :as registry-composition]
            [hyperopen.schema.runtime-registration-catalog :as registration-catalog]
            [hyperopen.system :as app-system]
            [hyperopen.views.asset-selector.rows :as rows]
            [hyperopen.views.trade.order-form-commands :as commands]
            [hyperopen.views.trade.order-form-handlers :as order-form-handlers]
            [hyperopen.views.trade.order-form-intent-adapter :as intent-adapter]
            [nexus.registry :as nxr]))

(defn- perp-market
  [coin]
  {:key (str "perp:" coin)
   :coin coin
   :symbol (str coin "-USDC")
   :base coin
   :market-type :perp})

(defn- spot-market
  [base]
  {:key (str "spot:" base "/USDC")
   :coin (str base "/USDC")
   :symbol (str base "/USDC")
   :base base
   :quote "USDC"
   :market-type :spot})

(defn- unlisted-market
  [n]
  {:key (str "listing:" n)
   :coin (str "LST" n)
   :symbol (str "LST" n "-USDC")
   :base (str "LST" n)
   :market-type :perp})

(def ^:private catalog
  (into {}
        (map (juxt :key identity))
        (concat (map perp-market ["BTC" "ETH" "SOL"])
                (map spot-market ["HYPE" "PURR"]))))

(defn- apply-effects
  [state effects]
  (reduce (fn [acc [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in acc (first args) (second args))
              :effects/save-many (reduce (fn [inner [path value]]
                                           (assoc-in inner path value))
                                         acc
                                         (first args))
              acc))
          state
          effects))

(def ^:private action-id->handler-key
  (delay (into {} (map (juxt first second)) (registration-catalog/action-binding-rows))))

(def ^:private registered-action-handlers
  (delay (registry-composition/runtime-action-handlers (app-actions/runtime-action-deps))))

(defn- registered-handler
  [action-id]
  (let [handler (get @registered-action-handlers (get @action-id->handler-key action-id))]
    (when (fn? handler)
      handler)))

(defn- run-registered-actions
  [state dispatched-actions]
  (reduce (fn [acc [action-id & args]]
            (if-let [handler (registered-handler action-id)]
              (apply-effects acc (apply handler acc args))
              (reduced ::unhandled)))
          state
          dispatched-actions))

(def ^:private colliding-catalog-gen
  (gen/let [bases (gen/vector (gen/elements ["BTC" "ETH" "HYPE" "PURR"]) 1 4)
            outcome-count (gen/choose 0 3)
            unlisted-ids (gen/vector-distinct (gen/choose 1 500) {:min-elements 0 :max-elements 3})]
    (let [outcomes (map (fn [n]
                          {:key (str "outcome:" n)
                           :coin (str "#" n "0")
                           :base "BTC"
                           :market-type :outcome
                           :outcome-sides [{:side-index 0 :coin (str "#" n "0")}
                                           {:side-index 1 :coin (str "#" n "1")}]})
                        (range outcome-count))]
      (into {}
            (map (juxt :key identity))
            (concat (map perp-market bases)
                    (map spot-market bases)
                    outcomes
                    (map unlisted-market unlisted-ids))))))

(def ^:private keyed-selection-gen
  (gen/let [market-by-key colliding-catalog-gen
            pick gen/nat
            phase (gen/elements [nil :bootstrap :full])]
    (let [ks (vec (sort (keys market-by-key)))]
      {:market-by-key market-by-key
       :market-key (nth ks (mod pick (count ks)))
       :phase phase})))

(defn- keyed-selection-state
  [{:keys [market-by-key phase]}]
  {:active-asset nil
   :asset-selector (cond-> {:market-by-key market-by-key}
                     phase (assoc :phase phase))})

(deftest select-asset-by-market-key-activates-the-keyed-market-property-test
  (let [property
        (prop/for-all [{:keys [market-by-key market-key] :as selection} keyed-selection-gen
                       missing-suffix (gen/choose 1 999)]
          (let [state (keyed-selection-state selection)
                next-state (apply-effects state (actions/select-asset-by-market-key state market-key))]
            (and (= market-key (get-in next-state [:active-market :key]))
                 (= (:coin (get market-by-key market-key)) (:active-asset next-state))
                 (= [] (actions/select-asset-by-market-key state (str "absent:" missing-suffix))))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- capture-row-click-dispatches
  [asset]
  (let [dispatches* (atom [])
        desktop-click (get-in (rows/asset-list-item asset false false #{} #{} #{}) [1 :on :click])
        mobile-click (get-in (rows/mobile-asset-list-item asset false false #{}) [1 :on :click])]
    (with-redefs [app-system/store ::store
                  nxr/dispatch (fn [_store _event dispatched]
                                 (swap! dispatches* conj dispatched))]
      (desktop-click #js {})
      (mobile-click #js {}))
    @dispatches*))

(deftest asset-row-click-dispatches-select-by-market-key-property-test
  (let [property
        (prop/for-all [market-key (gen/not-empty gen/string-alphanumeric)
                       coin gen/string-alphanumeric]
          (= (repeat 2 [[:actions/select-asset-by-market-key market-key]])
             (capture-row-click-dispatches {:key market-key
                                            :symbol "X"
                                            :coin coin
                                            :market-type :perp})))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest asset-row-click-through-registered-handlers-activates-the-row-market-property-test
  (let [property
        (prop/for-all [{:keys [market-by-key market-key] :as selection} keyed-selection-gen]
          (let [state (keyed-selection-state selection)
                asset (get market-by-key market-key)]
            (every? (fn [dispatched]
                      (let [next-state (run-registered-actions state dispatched)]
                        (and (map? next-state)
                             (= market-key (get-in next-state [:active-market :key]))
                             (= (:coin asset) (:active-asset next-state)))))
                    (capture-row-click-dispatches asset))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private question-market-gen
  (gen/let [option-count (gen/choose 2 5)
            base-id (gen/choose 1 400)
            side-index (gen/elements [0 1])
            pick gen/nat
            router? gen/boolean]
    (let [ids (mapv #(+ base-id %) (range option-count))
          option (fn [id]
                   {:outcome-id id
                    :label (str "Option " id)
                    :sides [{:side-index 0 :coin (str "#" id "0")}
                            {:side-index 1 :coin (str "#" id "1")}]})
          alias-for (fn [id idx]
                      [(str "#" id idx)
                       {:coin (str "#" id idx)
                        :outcome-id id
                        :side-index idx
                        :sibling-coins [(str "#" id "0") (str "#" id "1")]}])
          first-id (first ids)
          market {:key (str "question:" base-id)
                  :coin (str "#" first-id "0")
                  :market-type :outcome
                  :outcome-kind :question
                  :outcome-sides [{:side-index 0 :coin (str "#" first-id "0")}
                                  {:side-index 1 :coin (str "#" first-id "1")}]
                  :question-options (mapv option ids)
                  :outcome-side-aliases (into {}
                                              (mapcat (fn [id] [(alias-for id 0) (alias-for id 1)]))
                                              ids)}]
      {:market market
       :ids ids
       :chosen-id (nth ids (mod pick option-count))
       :side-index side-index
       :router? router?})))

(defn- question-state
  [{:keys [market side-index router?]}]
  (cond-> {:active-asset (:coin market)
           :active-market market
           :asset-selector {:market-by-key {(:key market) market}}
           :order-form {:type :limit :side :buy :outcome-side side-index}
           :order-form-ui {:outcome-option-dropdown-open? true
                           :outcome-option-query "abc"}}
    router? (assoc :router {:path "/trade"})))

(deftest select-outcome-option-switches-the-active-market-property-test
  (let [property
        (prop/for-all [{:keys [market ids chosen-id side-index router?] :as question} question-market-gen]
          (let [state (question-state question)
                expected-coin (str "#" chosen-id side-index)
                effects (actions/select-outcome-option state chosen-id)
                next-state (apply-effects state effects)
                absent-id (inc (apply max ids))]
            (and (= chosen-id (get-in next-state [:order-form :outcome-option-id]))
                 (false? (get-in next-state [:order-form-ui :outcome-option-dropdown-open?]))
                 (= "" (get-in next-state [:order-form-ui :outcome-option-query]))
                 (= expected-coin (:active-asset next-state))
                 (= expected-coin (:coin (:active-market next-state)))
                 (= (:key market) (:key (:active-market next-state)))
                 (some #{[:effects/subscribe-active-asset expected-coin]} effects)
                 (some #{[:effects/subscribe-orderbook expected-coin]} effects)
                 (or (not router?)
                     (some (fn [[id path]]
                             (and (= :effects/push-state id)
                                  (.includes path (js/encodeURIComponent expected-coin))))
                           effects))
                 (= [] (actions/select-outcome-option state absent-id))
                 (= [] (actions/select-outcome-option
                        (assoc state
                               :active-market (perp-market "BTC")
                               :active-asset "BTC"
                               :asset-selector {:market-by-key catalog})
                        chosen-id)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest outcome-option-command-through-registered-handlers-switches-the-active-market-property-test
  (let [property
        (prop/for-all [{:keys [chosen-id side-index market] :as question} question-market-gen]
          (let [state (question-state question)
                dispatched (intent-adapter/command->actions (commands/set-order-outcome-option chosen-id))
                next-state (run-registered-actions state dispatched)
                expected-coin (str "#" chosen-id side-index)]
            (and (= [[:actions/select-outcome-option chosen-id]] dispatched)
                 (map? next-state)
                 (= chosen-id (get-in next-state [:order-form :outcome-option-id]))
                 (= expected-coin (:active-asset next-state))
                 (= expected-coin (:coin (:active-market next-state)))
                 (= (:key market) (:key (:active-market next-state))))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private price-entry-state-gen
  (gen/let [entry-mode (gen/elements [:market :limit :pro])
            order-type (gen/elements [:market :limit :stop-limit :stop-market])
            price (gen/elements ["" "123.4" "2500"])
            focused? gen/boolean
            mark (gen/choose 1 100000)]
    {:active-asset "BTC"
     :active-market {:key "perp:BTC" :coin "BTC" :mark mark :maxLeverage 40 :szDecimals 4}
     :orderbooks {"BTC" {:bids [{:px (str mark)}]
                         :asks [{:px (str (inc mark))}]}}
     :order-form {:type order-type :side :buy :price price :size ""}
     :order-form-ui {:entry-mode entry-mode
                     :price-input-focused? focused?}}))

(defn- price-entry-accepts-typing?
  [state]
  (case (get-in state [:order-form-ui :entry-mode])
    :market false
    :limit true
    :pro (= :stop-limit (get-in state [:order-form :type]))))

(deftest price-input-focus-and-blur-handlers-toggle-the-focus-flag-property-test
  (let [property
        (prop/for-all [state price-entry-state-gen]
          (let [{:keys [on-focus on-blur]} (:price (order-form-handlers/build-handlers))
                focused (run-registered-actions state on-focus)
                blurred (run-registered-actions focused on-blur)
                blurred-directly (run-registered-actions
                                  (assoc-in state [:order-form-ui :price-input-focused?] true)
                                  on-blur)]
            (and (= [[:actions/focus-order-price-input]] on-focus)
                 (= [[:actions/blur-order-price-input]] on-blur)
                 (map? focused)
                 (map? blurred)
                 (map? blurred-directly)
                 (= (price-entry-accepts-typing? state)
                    (get-in focused [:order-form-ui :price-input-focused?]))
                 (false? (get-in blurred [:order-form-ui :price-input-focused?]))
                 (false? (get-in blurred-directly [:order-form-ui :price-input-focused?])))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
