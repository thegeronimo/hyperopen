(ns hyperopen.vol-range.application.plan-margin-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.domain.trading.precision :as precision]
            [hyperopen.vol-range.application.plan-margin :as plan-margin]
            [hyperopen.vol-range.application.planner :as planner]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.application.ticket-model :as ticket-model]
            [hyperopen.vol-range.domain.fees :as vr-fees]
            [hyperopen.vol-range.fixtures :as fx]))

(defn- d [s] (precision/parse-decimal s))
(defn- ds [x] (precision/decimal->string x))

(def percent-options @#'ticket-model/percent-options)

(def maker-15bp
  (vr-fees/fee-capability {:quote {:effective {:maker 0.015}} :loaded-at-ms 1000
                           :settlement (vr-fees/perp-settlement) :settlement-verified? true
                           :source :user-fees}))

(defn- long-sell-plan [{:keys [position withdrawable core count]} quantity]
  (planner/prepare-plan
   (fx/plan-input {:market (fx/market-snapshot {:market-type :perp :coin "xyz:NVDA"})
                   :account (fx/account-snapshot
                             (snapshots/perp-balances {:position position :withdrawable withdrawable
                                                       :leverage 10 :mid "80" :sz-decimals 2}))
                   :fees maker-15bp
                   :draft (-> fx/draft-13-2
                              (assoc :inventory (cond-> {:tilt-enabled? false}
                                                  core (assoc :protected-core core :target core)))
                              (assoc-in [:buy :enabled?] false)
                              (assoc-in [:sell :count] count)
                              (assoc-in [:sell :start-sigma] "1.25")
                              (assoc-in [:sell :end-sigma] (if (= 1 count) "1.25" "2.25"))
                              (assoc-in [:sell :skew] "1")
                              (assoc-in [:sell :quantity] quantity))})))

(defn- sell-margin-refusals [plan]
  (filterv #(and (= :plan/insufficient-margin (:code %)) (= :sell (get-in % [:data :side])))
           (:errors plan)))

(defn- refused-shortcuts [facts]
  (let [excess (get-in (long-sell-plan facts "1") [:totals :sellable-excess])]
    (into []
          (comp (filter :enabled?)
                (keep (fn [{:keys [quantity]}]
                        (when (seq (sell-margin-refusals (long-sell-plan facts quantity)))
                          [facts quantity]))))
          (percent-options excess 2))))

(deftest sell-room-charges-the-fee-on-the-long-it-closes-test
  (testing "the quote fee on the closing long comes out of the capacity before the short is sized"
    (is (= "14.99850022"
           (ds (precision/quantize
                (plan-margin/sell-room {:q (d "10") :s-existing (d "0")
                                        :margin {:notional-capacity "430.0645"}
                                        :sell-prices [(d "86")] :fee-f (d "0.00015")})
                8 :floor)))))
  (testing "a long whose own fee exceeds the capacity leaves only the long"
    (is (= "10" (ds (plan-margin/sell-room {:q (d "10") :s-existing (d "0")
                                            :margin {:notional-capacity "0.1"}
                                            :sell-prices [(d "86")] :fee-f (d "0.00015")})))))
  (testing "flat, the room is unchanged: capacity over the fee-loaded top rung"
    (is (= "5" (ds (plan-margin/sell-room {:q (d "0") :s-existing (d "0")
                                           :margin {:notional-capacity "430.0645"}
                                           :sell-prices [(d "86")] :fee-f (d "0.00015")}))))))

(deftest perp-long-sell-shortcuts-pass-the-margin-check-test
  (testing "one rung at 86, long 10, core -100: the 100% shortcut is admitted"
    (let [facts {:position "10" :withdrawable "43.00645" :core "-100" :count 1}
          excess (get-in (long-sell-plan facts "1") [:totals :sellable-excess])]
      (is (< 10 (js/Number excess) 15))
      (is (empty? (sell-margin-refusals (long-sell-plan facts excess))))))
  (testing "long 1000 behind margin 100 x 10: the 100% shortcut is admitted"
    (let [facts {:position "1000" :withdrawable "100" :core "-100" :count 1}
          excess (get-in (long-sell-plan facts "1") [:totals :sellable-excess])]
      (is (< 1000 (js/Number excess)))
      (is (empty? (sell-margin-refusals (long-sell-plan facts excess))))))
  (testing "every enabled percent shortcut over longs, margins, cores and rung counts"
    (is (= []
           (into []
                 (mapcat refused-shortcuts)
                 (for [position ["0.5" "10" "1000"]
                       withdrawable ["0.01" "43.00645" "100" "480.12345"]
                       core ["-100" "-30" "-1000"]
                       count [1 2 4]]
                   {:position position :withdrawable withdrawable :core core :count count}))))))
