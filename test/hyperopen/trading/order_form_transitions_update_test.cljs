(ns hyperopen.trading.order-form-transitions-update-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.state.trading :as trading]
            [hyperopen.trading.order-type-registry :as order-type-registry]
            [hyperopen.trading.order-form-transitions :as transitions]))

(defn- base-state
  ([] (base-state {}))
  ([order-form-overrides]
   (let [order-form (merge (trading/default-order-form) order-form-overrides)]
     {:active-asset "BTC"
      :active-market {:coin "BTC"
                      :quote "USDC"
                      :mark 100
                      :maxLeverage 40
                      :market-type :perp
                      :szDecimals 4}
      :asset-contexts {:BTC {:idx 0}}
      :orderbooks {"BTC" {:bids [{:px "99"}]
                          :asks [{:px "101"}]}}
      :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                      :totalMarginUsed "250"}}}
      :order-form order-form
      :order-form-ui (trading/default-order-form-ui)
      :order-form-runtime (trading/default-order-form-runtime)})))

(deftest side-change-preserves-existing-tpsl-triggers-and-offset-inputs-test
  (let [state (base-state {:type :limit
                           :side :buy
                           :price "100"
                           :size "2"
                           :ui-leverage 20
                           :tpsl {:unit :usd}
                           :tp {:enabled? true
                                :trigger "110"
                                :offset-input "20"
                                :is-market true
                                :limit ""}
                           :sl {:enabled? true
                                :trigger "90"
                                :offset-input "20"
                                :is-market true
                                :limit ""}})
        transition (transitions/update-order-form state [:side] :sell)]
    (is (= :sell (get-in transition [:order-form :side])))
    (is (= "20" (get-in transition [:order-form :tp :offset-input])))
    (is (= "20" (get-in transition [:order-form :sl :offset-input])))
    (is (= "110" (get-in transition [:order-form :tp :trigger])))
    (is (= "90" (get-in transition [:order-form :sl :trigger])))
    (is (true? (get-in transition [:order-form :tp :enabled?])))
    (is (true? (get-in transition [:order-form :sl :enabled?])))))

(deftest direct-trigger-edit-clears-only-the-target-leg-offset-cache-test
  (let [state (base-state {:type :limit
                           :side :buy
                           :price "100"
                           :size "2"
                           :ui-leverage 20
                           :tpsl {:unit :usd}
                           :tp {:enabled? true
                                :trigger "110"
                                :offset-input "20"
                                :is-market true
                                :limit ""}
                           :sl {:enabled? true
                                :trigger "90"
                                :offset-input "20"
                                :is-market true
                                :limit ""}})
        tp-transition (transitions/update-order-form state [:tp :trigger] "120")
        sl-transition (transitions/update-order-form state [:sl :trigger] "80")]
    (is (= "" (get-in tp-transition [:order-form :tp :offset-input])))
    (is (= "20" (get-in tp-transition [:order-form :sl :offset-input])))
    (is (= "120" (get-in tp-transition [:order-form :tp :trigger])))
    (is (= "90" (get-in tp-transition [:order-form :sl :trigger])))
    (is (= "" (get-in sl-transition [:order-form :sl :offset-input])))
    (is (= "20" (get-in sl-transition [:order-form :tp :offset-input])))
    (is (= "80" (get-in sl-transition [:order-form :sl :trigger])))
    (is (= "110" (get-in sl-transition [:order-form :tp :trigger])))))

(deftest blank-offset-input-clears-only-the-target-leg-trigger-test
  (let [state (base-state {:type :limit
                           :side :buy
                           :price "100"
                           :size "2"
                           :ui-leverage 20
                           :tpsl {:unit :usd}
                           :tp {:enabled? true
                                :trigger "110"
                                :offset-input "20"
                                :is-market true
                                :limit ""}
                           :sl {:enabled? true
                                :trigger "90"
                                :offset-input "20"
                                :is-market true
                                :limit ""}})
        transition (transitions/update-order-form state [:tp :offset-input] "")]
    (is (= "" (get-in transition [:order-form :tp :offset-input])))
    (is (= "" (get-in transition [:order-form :tp :trigger])))
    (is (false? (get-in transition [:order-form :tp :enabled?])))
    (is (= "20" (get-in transition [:order-form :sl :offset-input])))
    (is (= "90" (get-in transition [:order-form :sl :trigger])))
    (is (true? (get-in transition [:order-form :sl :enabled?])))))

(deftest twap-runtime-preset-expands-in-a-single-transition-test
  (let [state (base-state {:type :twap
                           :twap {:days 0 :hours 0 :minutes 30 :randomize false
                                  :custom-runtime? false :trigger-px "" :stop-px ""}})
        applied (transitions/update-order-form state [:twap :preset] :1d)
        twap (get-in applied [:order-form :twap])]
    (is (= 1 (:days twap)))
    (is (= 0 (:hours twap)))
    (is (= 0 (:minutes twap)))
    (is (false? (:custom-runtime? twap)))
    (is (nil? (:preset twap)))))

(deftest twap-custom-runtime-preset-keeps-the-current-runtime-test
  (let [state (base-state {:type :twap
                           :twap {:days 0 :hours 4 :minutes 0 :randomize false
                                  :custom-runtime? false :trigger-px "" :stop-px ""}})
        applied (transitions/update-order-form state [:twap :preset] :custom)
        twap (get-in applied [:order-form :twap])]
    (is (true? (:custom-runtime? twap)))
    (is (= 4 (:hours twap)))
    (is (= 0 (:days twap)))))

(deftest twap-runtime-preset-does-not-disturb-the-price-guards-test
  (let [state (base-state {:type :twap
                           :twap {:days 0 :hours 0 :minutes 30 :randomize true
                                  :custom-runtime? false
                                  :trigger-px "65000" :stop-px "72000"}})
        twap (get-in (transitions/update-order-form state [:twap :preset] :4h)
                     [:order-form :twap])]
    (is (= 4 (:hours twap)))
    (is (= "65000" (:trigger-px twap)))
    (is (= "72000" (:stop-px twap)))
    (is (true? (:randomize twap)))))

(defn- run-transitions [state steps]
  (reduce (fn [st step] (merge st (step st))) state steps))

(defn- twap-submit-policy [state]
  (trading/submit-policy state (:order-form state) {:mode :submit :agent-ready? true}))

(deftest twap-ticket-cannot-carry-tpsl-legs-test
  (is (false? (order-type-registry/supports-tpsl? :twap)))
  (is (false? (:supports-tpsl? (order-type-registry/order-type-entry :twap))))
  (testing "legs set on a limit ticket are disabled when switching to TWAP"
    (let [limit-state (run-transitions
                       (base-state {:type :limit :side :buy :size "2" :price "100"})
                       [#(transitions/select-entry-mode % :limit)
                        transitions/toggle-order-tpsl-panel
                        #(transitions/update-order-form % [:sl :trigger] "60")
                        #(transitions/update-order-form % [:tp :trigger] "120")])
          twap-state (run-transitions
                      limit-state
                      [#(transitions/select-pro-order-type % :twap)
                       #(transitions/update-order-form % [:twap :hours] 1)
                       #(transitions/update-order-form % [:twap :minutes] 0)])
          policy (twap-submit-policy twap-state)]
      (is (true? (get-in limit-state [:order-form :sl :enabled?])))
      (is (true? (get-in limit-state [:order-form-ui :tpsl-panel-open?])))
      (is (= :twap (get-in twap-state [:order-form :type])))
      (is (false? (get-in twap-state [:order-form :tp :enabled?])))
      (is (false? (get-in twap-state [:order-form :sl :enabled?])))
      (is (false? (get-in twap-state [:order-form-ui :tpsl-panel-open?])))
      (is (false? (get-in policy [:form :tp :enabled?])))
      (is (false? (get-in policy [:form :sl :enabled?])))
      (is (= [] (:errors policy)))
      (is (= "twapOrder" (get-in policy [:request :action :type])))))
  (testing "on a TWAP ticket the panel cannot open and typed triggers do not enable legs"
    (let [twap-state (run-transitions
                      (base-state {:type :limit :side :buy :size "2" :price "100"})
                      [#(transitions/select-pro-order-type % :twap)
                       #(transitions/update-order-form % [:twap :hours] 1)
                       #(transitions/update-order-form % [:twap :minutes] 0)])
          toggled (transitions/toggle-order-tpsl-panel twap-state)
          typed-state (run-transitions
                       twap-state
                       [#(transitions/update-order-form % [:sl :trigger] "60")
                        #(transitions/update-order-form % [:tp :trigger] "120")])
          policy (twap-submit-policy typed-state)]
      (is (nil? toggled))
      (is (false? (get-in typed-state [:order-form :tp :enabled?])))
      (is (false? (get-in typed-state [:order-form :sl :enabled?])))
      (is (false? (get-in policy [:form :sl :enabled?])))
      (is (= [] (:errors policy)))
      (is (= "twapOrder" (get-in policy [:request :action :type]))))))

(deftest typed-price-text-blocks-submit-unless-it-is-a-complete-decimal-test
  (let [typed (fn [locale price]
                (let [state (assoc (base-state) :ui {:locale locale})
                      steps [#(transitions/select-entry-mode % :limit)
                             #(transitions/update-order-form % [:side] :sell)
                             #(transitions/set-order-size-input-mode % :base)
                             #(transitions/set-order-size-display % "1")
                             #(transitions/update-order-form % [:price] price)]]
                  (run-transitions state steps)))]
    (testing "en-US 1,50 stays as typed and cannot be submitted at the prefix"
      (let [state (typed "en-US" "1,50")
            policy (trading/submit-policy state (:order-form state)
                                          {:mode :submit :agent-ready? true})]
        (is (= "1,50" (get-in state [:order-form :price])))
        (is (true? (:disabled? policy)))
        (is (= :validation-errors (:reason policy)))
        (is (= [:order/price-required] (mapv :code (:errors policy))))))
    (testing "de-DE 1,5 is normalized to 1.5 and still submits at 1.5"
      (let [state (typed "de-DE" "1,5")
            policy (trading/submit-policy state (:order-form state)
                                          {:mode :submit :agent-ready? true})]
        (is (= "1.5" (get-in state [:order-form :price])))
        (is (= [] (:errors policy)))
        (is (nil? (:reason policy)))
        (is (= "1.5" (get-in policy [:request :action :orders 0 :p])))))))
