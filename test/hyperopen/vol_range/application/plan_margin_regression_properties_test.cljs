(ns hyperopen.vol-range.application.plan-margin-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.precision :as precision]
            [hyperopen.vol-range.application.plan-margin :as plan-margin]
            [hyperopen.vol-range.application.planner :as planner]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.domain.fees :as vr-fees]
            [hyperopen.vol-range.fixtures :as fixtures]))

(def ^:private generic-message "Not enough available margin")

(def ^:private dex-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/fmap str/join (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz0123456789")) 1 8))]))

(def ^:private int-string-gen (gen/fmap str (gen/choose 1 100000)))

(def ^:private available-gen
  (gen/frequency [[2 (gen/return "0")] [3 int-string-gen]]))

(def ^:private leverage-gen (gen/fmap str (gen/choose 1 50)))

(def ^:private funds-error-gen
  (gen/let [code (gen/elements [:plan/insufficient-usdc :plan/insufficient-base])
            required int-string-gen
            unit (gen/elements [nil :quote :base])]
    {:code code :data (cond-> {:required required :available "0"} unit (assoc :unit unit))}))

(def ^:private other-error-gen
  (gen/let [code (gen/elements [:plan/min-notional :plan/price-out-of-range :plan/max-inventory-breach])
            n (gen/choose 0 9)]
    {:code code :message (str "other " n) :data {:n n}}))

(def ^:private errors-gen
  (gen/vector (gen/one-of [funds-error-gen other-error-gen]) 0 6))

(defn- funds? [e] (contains? #{:plan/insufficient-usdc :plan/insufficient-base} (:code e)))

(defn- margin-errors-of [errors] (filter #(= :plan/insufficient-margin (:code %)) errors))

(defn- side-of [e] (if (= :plan/insufficient-usdc (:code e)) :buy :sell))

(defn- account-name [dex] (if (seq dex) (str "your " dex " perps account") "your perps account"))

(deftest funds-shortfalls-become-one-margin-error-per-side-with-others-untouched-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               leverage leverage-gen
                               available available-gen
                               errors errors-gen]
                  (let [out (plan-margin/margin-errors {:leverage leverage :available available}
                                                       {:dex dex :quote-symbol "USDC"} errors)
                        margin (margin-errors-of out)
                        in-sides (set (map side-of (filter funds? errors)))]
                    (and (= (count margin) (count in-sides))
                         (= in-sides (set (map #(get-in % [:data :side]) margin)))
                         (= (remove funds? errors) (remove #(= :plan/insufficient-margin (:code %)) out))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest margin-errors-name-the-dex-account-that-lacks-margin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               leverage leverage-gen
                               available available-gen
                               errors (gen/not-empty errors-gen)]
                  (let [out (plan-margin/margin-errors {:leverage leverage :available available}
                                                       {:dex dex :quote-symbol "USDC"} errors)]
                    (every? (fn [e]
                              (let [m (:message e)]
                                (and (string? m)
                                     (not= generic-message m)
                                     (str/includes? m (account-name dex))
                                     (str/includes? m "USDC")
                                     (if (= "0" available)
                                       (and (str/includes? m "No margin in") (str/includes? m "Transfer"))
                                       (and (str/includes? m "Not enough margin")
                                            (str/includes? m "available in"))))))
                            (margin-errors-of out)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest a-blank-dex-name-reads-as-the-plain-perps-account-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [dex (gen/elements [nil "" " " "   " "\t"])
                               leverage leverage-gen
                               available available-gen
                               error funds-error-gen]
                  (let [[e] (plan-margin/margin-errors {:leverage leverage :available available}
                                                       {:dex dex :quote-symbol "USDC"} [error])]
                    (and (str/includes? (:message e) " your perps account.")
                         (not (re-find #"your\s+\s" (:message e)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest margin-errors-state-the-margin-needed-only-for-quote-notional-shortfalls-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               leverage leverage-gen
                               available int-string-gen
                               {:keys [code data] :as e} funds-error-gen]
                  (let [[out] (plan-margin/margin-errors {:leverage leverage :available available}
                                                         {:dex dex :quote-symbol "USDC"} [e])
                        quote-notional? (or (= :plan/insufficient-usdc code) (= :quote (:unit data)))]
                    (= quote-notional? (str/includes? (:message out) (str "needed at " leverage "x"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest margin-errors-without-margin-carry-no-named-account-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [dex dex-gen
                               errors errors-gen]
                  (let [out (plan-margin/margin-errors nil {:dex dex :quote-symbol "USDC"} errors)]
                    (every? #(not (str/includes? (str (:message %)) "perps account"))
                            (margin-errors-of out)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dec-of precision/parse-decimal)

(def ^:private sell-case-gen
  (gen/let [q (gen/choose -20 20)
            sizes (gen/vector (gen/choose 1 15) 1 4)
            prices (gen/vector (gen/choose 81 120) 4)
            capacity (gen/choose 0 3000)
            available (gen/choose 1 600)]
    {:q q :capacity capacity :available available
     :legs (mapv (fn [s p] {:size s :notional (str (* s p))}) sizes prices)}))

(deftest rung-priced-sell-refusals-state-the-margin-needed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [q capacity available legs]} sell-case-gen
                               leverage leverage-gen]
                  (let [errors (plan-margin/sell-margin-errors
                                {:q (dec-of (str q)) :sell-legs legs
                                 :sell-total (dec-of (str (reduce + (map :size legs))))
                                 :reserve nil :margin {:notional-capacity (str capacity)}})
                        out (plan-margin/margin-errors {:leverage leverage :available (str available)}
                                                       {:dex "xyz" :quote-symbol "USDC"} errors)]
                    (and (= (count errors) (count (margin-errors-of out)))
                         (every? (fn [e]
                                   (and (= :quote (get-in errors [0 :data :unit]))
                                        (str/includes? (:message e) (str "needed at " leverage "x"))))
                                 (margin-errors-of out))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private perp-fees
  (vr-fees/fee-capability {:quote {:effective {:maker 0.04}} :loaded-at-ms 1000
                           :settlement (vr-fees/perp-settlement) :settlement-verified? true
                           :source :user-fees}))

(defn- perp-plan [{:keys [dex withdrawable position]}]
  (planner/prepare-plan
   (fixtures/plan-input
    {:scope {:network :hyperliquid-mainnet :account-address "0xabc" :dex dex}
     :market (fixtures/market-snapshot {:market-type :perp :coin "xyz:NVDA"})
     :account (fixtures/account-snapshot
               (snapshots/perp-balances {:position (str position) :withdrawable (str withdrawable)
                                         :leverage 5 :mid "80" :sz-decimals 2}))
     :fees perp-fees
     :draft (assoc fixtures/draft-13-2 :inventory {:tilt-enabled? false})})))

(deftest a-perp-plan-refused-for-margin-names-the-dex-account-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [dex (gen/elements [nil "xyz" "flx" "km"])
                               withdrawable (gen/choose 0 100)
                               position (gen/choose -10 10)]
                  (let [margin (margin-errors-of (:errors (perp-plan {:dex dex :withdrawable withdrawable
                                                                      :position position})))]
                    (and (seq margin)
                         (every? #(and (string? (:message %))
                                       (str/includes? (:message %) (account-name dex)))
                                 margin)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
