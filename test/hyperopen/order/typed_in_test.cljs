(ns hyperopen.order.typed-in-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.actions :as history-actions]
            [hyperopen.order.actions :as order-actions]
            [hyperopen.order.typed-in :as typed-in]
            [hyperopen.state.trading.test-support :as support]
            [hyperopen.test-support.press :as press]
            [hyperopen.test-support.trader :as trader]
            [hyperopen.trading.order-form-context-sync :as context-sync]))

(def ^:private perp-account
  {:marginSummary {:accountValue "1000" :totalMarginUsed "0"}
   :withdrawable "1000"
   :assetPositions []})

(def ^:private perp-ticket
  (assoc trader/ready-to-trade
         :wallet {:address "0x1111111111111111111111111111111111111111"
                  :agent {:status :ready}}
         :webdata2 {:clearinghouseState perp-account}))

(def ^:private low-leverage-ticket
  "The leverage in the form is above what this market allows."
  (update perp-ticket :active-market assoc :maxLeverage 5))

(def ^:private isolated-only-ticket
  (update perp-ticket :active-market assoc :maxLeverage 3 :onlyIsolated true))

(def ^:private spot-ticket
  (-> (support/spot-buy-state {:ask "100" :usdc "1000"})
      (assoc-in [:active-market :asset-id] 10107)
      (assoc :wallet (:wallet perp-ticket)
             :trading-settings (:trading-settings perp-ticket))))

(defn- after
  [state action & args]
  (let [store (atom state)]
    (apply press/press! store {} action args)
    @store))

(def ^:private price-gen
  (gen/fmap str (gen/choose 50 200)))

(def ^:private user-step-gen
  (gen/one-of
   [(gen/fmap #(vector order-actions/select-order-entry-mode %) (gen/elements [:market :limit]))
    (gen/fmap #(vector order-actions/select-pro-order-type %)
              (gen/elements [:stop-market :stop-limit :take-market :take-limit :scale :twap]))
    (gen/fmap #(vector order-actions/set-order-size-percent %) (gen/choose 0 100))
    (gen/fmap #(vector order-actions/set-order-ui-leverage %) (gen/choose 1 20))
    (gen/fmap #(vector order-actions/set-order-margin-mode %) (gen/elements [:cross :isolated]))
    (gen/fmap #(vector order-actions/set-order-size-input-mode %) (gen/elements [:base :quote]))
    (gen/fmap #(vector order-actions/set-order-size-display (str %)) (gen/choose 0 500))
    (gen/return [order-actions/set-order-price-to-mid])
    (gen/return [order-actions/toggle-order-tpsl-panel])
    (gen/fmap (fn [[path value]] [order-actions/update-order-form path value])
              (gen/one-of
               [(gen/tuple (gen/elements [[:price] [:trigger-px] [:tp :trigger] [:tp :limit]
                                          [:sl :trigger] [:sl :limit] [:scale :start] [:scale :end]
                                          [:twap :trigger-px] [:twap :stop-px]])
                           (gen/one-of [price-gen (gen/return "")]))
                (gen/tuple (gen/elements [[:tp :offset-input] [:sl :offset-input]
                                          [:scale :count] [:scale :skew]
                                          [:twap :hours] [:twap :minutes]])
                           (gen/fmap str (gen/choose 1 30)))
                (gen/tuple (gen/return [:side]) (gen/elements [:buy :sell]))
                (gen/tuple (gen/return [:tif]) (gen/elements [:gtc :ioc :alo]))
                (gen/tuple (gen/elements [[:reduce-only] [:post-only] [:twap :randomize]])
                           gen/boolean)]))]))

(defn- price-moves
  [state price]
  (let [coin (:active-asset state)]
    (-> state
        (assoc-in [:orderbooks coin] {:bids [{:px (str (- price 0.5)) :sz "9"}]
                                      :asks [{:px (str (+ price 0.5)) :sz "9"}]})
        (assoc-in [:active-market :mark] price)
        context-sync/reconcile-active-order-form)))

(defn- account-changes
  [state value]
  (-> state
      (assoc-in [:webdata2 :clearinghouseState]
                (assoc perp-account
                       :marginSummary {:accountValue (str value) :totalMarginUsed "10"}
                       :withdrawable (str value)
                       :assetPositions [{:position {:coin "BTC" :szi "0.5" :entryPx "100"
                                                    :positionValue "50"
                                                    :leverage {:type "cross" :value 3}}}]))
      (assoc-in [:spot :clearinghouse-state :balances]
                [{:coin "USDC" :total (str value) :hold "1"} {:coin "PURR" :total "3" :hold "0"}])
      context-sync/reconcile-active-order-form))

(def ^:private world-step-gen
  (gen/one-of
   [(gen/fmap #(vector price-moves %) (gen/choose 40 250))
    (gen/fmap #(vector account-changes %) (gen/choose 1 5000))
    (gen/return [context-sync/reconcile-active-order-form])]))

(defn- fill-in
  [state steps]
  (reduce #(apply after %1 %2) state steps))

(defn- world-goes-on
  [state steps]
  (reduce (fn [state* [change & args]] (apply change state* args)) state steps))

(deftest each-ticket-of-these-tests-can-send-an-order-test
  (doseq [ticket [perp-ticket low-leverage-ticket isolated-only-ticket spot-ticket]]
    (is (some #(= :effects/api-submit-order (first %))
              (-> ticket
                  (after order-actions/set-order-size-percent 20)
                  order-actions/submit-order))
        (pr-str (:active-market ticket)))))

(deftest a-size-that-is-not-shown-yet-counts-test
  (let [with-size #(typed-in/order (update perp-ticket :order-form assoc :size % :size-display ""))]
    (is (not= (with-size "1") (with-size "2")))))

(deftest what-changes-by-itself-is-not-typed-in-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [ticket (gen/elements [perp-ticket low-leverage-ticket
                                                     isolated-only-ticket spot-ticket])
                               user-steps (gen/vector user-step-gen 0 8)
                               world-steps (gen/vector world-step-gen 1 5)]
                  (let [sent (-> (fill-in ticket user-steps)
                                 (after order-actions/submit-order))]
                    (= (typed-in/order sent)
                       (typed-in/order (world-goes-on sent world-steps))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest the-price-is-typed-in-only-where-the-user-sets-one-test
  (doseq [[kind typed-in?] {:limit true :stop-limit true :take-limit true
                            :market false :stop-market false :take-market false
                            :scale false :twap false}]
    (let [state (if (contains? #{:market :limit} kind)
                  (after perp-ticket order-actions/select-order-entry-mode kind)
                  (after perp-ticket order-actions/select-pro-order-type kind))
          at #(typed-in/order (assoc-in state [:order-form :price] %))]
      (is (= typed-in? (not= (at "100") (at "101"))) (name kind)))))

(deftest the-close-dialog-counts-only-while-it-is-open-test
  (let [open (after perp-ticket history-actions/open-position-reduce-popover
                    (trader/position-row "BTC"))
        quarter (after open history-actions/set-position-reduce-size-percent 25)]
    (testing "what the user can change in it"
      (is (= (typed-in/order open)
             (typed-in/order (assoc-in open [:positions-ui :reduce-popover :error] "No."))))
      (is (not= (typed-in/order open) (typed-in/order quarter))))
    (is (= (typed-in/order perp-ticket)
           (typed-in/order (after quarter history-actions/close-position-reduce-popover))))))
