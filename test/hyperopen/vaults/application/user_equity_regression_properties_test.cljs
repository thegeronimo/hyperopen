(ns hyperopen.vaults.application.user-equity-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vaults.application.user-equity :as user-equity]
            [hyperopen.views.portfolio.vm.equity :as vm-equity]))

(def ^:private account-a
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private account-b
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private cents-gen
  (gen/choose -1000000 1000000))

(def ^:private good-raw-gen
  (gen/one-of [(gen/fmap #(/ % 100) cents-gen)
               (gen/fmap #(str (/ % 100)) cents-gen)
               (gen/fmap #(str "  " (/ % 100) " ") cents-gen)]))

(def ^:private bad-raw-gen
  (gen/elements ["abc" nil "" "   " "NaN" "Infinity" ##Inf ##NaN :kw]))

(defn- parsed
  [raw]
  (if (string? raw)
    (js/Number raw)
    raw))

(defn- state-for
  ([rows source error]
   (state-for rows source error "999999"))
  ([rows source error decoy]
   {:wallet {:address account-a}
    :webdata2 {:totalVaultEquity decoy}
    :vaults {:user-equities rows
             :user-equities-for-address source
             :user-equities-error-for-address error}}))

(def ^:private good-rows-gen
  (gen/vector (gen/fmap (fn [raw] {:equity-raw raw}) good-raw-gen) 0 6))

(deftest vault-equity-sums-rows-and-ignores-retired-webdata2-total-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows good-rows-gen]
                  (let [state (state-for rows account-a nil)
                        expected (reduce + 0 (map (comp parsed :equity-raw) rows))
                        actual (user-equity/current-vault-equity state)
                        status (user-equity/vault-equity-status state)]
                    (and (number? actual)
                         (< (Math/abs (- expected actual)) 1e-6)
                         (= :ready (:status status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-equity-is-unknown-when-any-row-does-not-parse-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [before good-rows-gen
                               bad bad-raw-gen
                               after good-rows-gen]
                  (let [rows (vec (concat before [{:equity-raw bad}] after))
                        state (state-for rows account-a nil)]
                    (and (nil? (user-equity/current-vault-equity state))
                         (= :unavailable (:status (user-equity/vault-equity-status state)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-equity-is-unknown-for-foreign-failed-or-malformed-reads-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows good-rows-gen
                               scenario (gen/elements [:other-address :error :not-vector :first-load])]
                  (let [state (case scenario
                                :other-address (state-for rows account-b nil)
                                :error (state-for rows account-a account-a)
                                :not-vector (state-for (list* rows) account-a nil)
                                :first-load (state-for nil nil nil))]
                    (and (nil? (user-equity/current-vault-equity state))
                         (not= :ready (:status (user-equity/vault-equity-status state)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private decoy-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(/ % 100) cents-gen)
               (gen/fmap #(str (/ % 100)) cents-gen)]))

(def ^:private portfolio-scenario-gen
  (gen/let [rows good-rows-gen
            bad bad-raw-gen
            decoy decoy-gen
            scenario (gen/elements [:ready :no-account :other-address :error :bad-row :first-load])]
    (let [state (case scenario
                  :ready (state-for rows account-a nil decoy)
                  :no-account (dissoc (state-for rows account-a nil decoy) :wallet)
                  :other-address (state-for rows account-b nil decoy)
                  :error (state-for rows account-a account-a decoy)
                  :bad-row (state-for (conj rows {:equity-raw bad}) account-a nil decoy)
                  :first-load (state-for nil nil nil decoy))]
      {:scenario scenario
       :state state
       :expected (case scenario
                   :ready (reduce + 0 (map (comp parsed :equity-raw) rows))
                   :no-account 0
                   nil)})))

(deftest portfolio-vault-equity-is-row-sum-zero-without-account-and-nil-while-unknown-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state expected]} portfolio-scenario-gen]
                  (let [actual (vm-equity/vault-equity state)]
                    (if (nil? expected)
                      (nil? actual)
                      (and (number? actual)
                           (< (Math/abs (- expected actual)) 1e-6))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private optional-amount-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(/ % 100) cents-gen)]))

(deftest portfolio-total-equity-is-unknown-iff-vault-or-classic-earn-equity-is-unknown-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [vault-equity (gen/one-of [(gen/return nil)
                                                         (gen/return 0)
                                                         (gen/fmap #(/ % 100) cents-gen)])
                               top-up-enabled? gen/boolean
                               spot optional-amount-gen
                               staking optional-amount-gen
                               perp optional-amount-gen
                               earn optional-amount-gen]
                  (let [total (vm-equity/compute-total-equity {:top-up-enabled? top-up-enabled?
                                                               :vault-equity vault-equity
                                                               :spot-equity spot
                                                               :staking-value-usd staking
                                                               :perp-equity perp
                                                               :earn-equity earn})
                        known (fn [x] (or x 0))
                        expected (when (and (some? vault-equity)
                                            (or top-up-enabled? (some? earn)))
                                   (+ vault-equity
                                      (known spot)
                                      (known staking)
                                      (if top-up-enabled? 0 (+ (known perp) earn))))]
                    (if (nil? expected)
                      (nil? total)
                      (and (number? total)
                           (< (Math/abs (- expected total)) 1e-6))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
