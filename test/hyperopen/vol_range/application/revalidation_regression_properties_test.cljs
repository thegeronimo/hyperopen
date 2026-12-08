(ns hyperopen.vol-range.application.revalidation-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vol-range.application.planner :as planner]
            [hyperopen.vol-range.application.revalidation :as revalidation]
            [hyperopen.vol-range.fixtures :as fx]))

(def ^:private now-ms 1000)

(defn- reviewed-input [mode]
  (fx/plan-input {:draft (assoc fx/draft-13-2 :anchor {:mode mode :custom-price ""})
                  :market (fx/market-snapshot {:anchors {:vwap-24h {:price "80" :observed-at-ms 1000}
                                                         :utc-open {:price "79" :observed-at-ms 500}
                                                         :market-price {:price "80" :observed-at-ms 1000}}})}))

(defn- drifted [input mode per-mille]
  (assoc-in input [:market :anchors mode :price] (.toFixed (* 0.08 (+ 1000 per-mille)) 2)))

(defn- revalidate [reviewed live account]
  (let [plan (planner/prepare-plan reviewed)]
    [plan (revalidation/revalidate {:frozen-plan plan :frozen-scope (:scope reviewed) :input live
                                    :account account :pending {:usdc "0" :base "0"} :now-ms now-ms})]))

(def ^:private gen-mode (gen/elements [:vwap-24h :market-price]))

(deftest drifted-live-anchor-does-not-refuse-the-reviewed-ladder-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mode gen-mode per-mille (gen/choose -50 50)]
                  (let [reviewed (reviewed-input mode)
                        live (drifted reviewed mode per-mille)
                        [plan out] (revalidate reviewed live (:account reviewed))]
                    (and (= :ready (:status plan))
                         (true? (:ok? out))
                         (= (revalidation/fixed-vector (:legs plan))
                            (revalidation/fixed-vector (:legs (:plan out))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest pinned-anchor-makes-replanned-prices-independent-of-the-live-anchor-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mode gen-mode a (gen/choose -50 50) b (gen/choose -50 50)]
                  (let [reviewed (reviewed-input mode)
                        plan (planner/prepare-plan reviewed)
                        replan (fn [per-mille]
                                 (:legs (planner/prepare-plan
                                         (revalidation/pin-anchor (drifted reviewed mode per-mille) plan))))]
                    (= (revalidation/fixed-vector (replan a)) (revalidation/fixed-vector (replan b))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest underfunded-account-still-refuses-the-reviewed-ladder-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mode gen-mode per-mille (gen/choose -50 50) quote-available (gen/choose 0 1500)]
                  (let [reviewed (reviewed-input mode)
                        live (drifted reviewed mode per-mille)
                        thin (assoc-in (:account reviewed) [:quote :available] (str quote-available))
                        [_ out] (revalidate reviewed live thin)]
                    (and (false? (:ok? out)) (seq (:errors out))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest moved-book-still-refuses-the-reviewed-ladder-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [mode gen-mode per-mille (gen/choose -50 50) drop-pct (gen/choose 15 40)]
                  (let [reviewed (reviewed-input mode)
                        factor (- 100 drop-pct)
                        scale (fn [x] (.toFixed (* (js/parseFloat x) (/ factor 100)) 2))
                        live (-> (drifted reviewed mode per-mille)
                                 (update-in [:market :bbo :bid] scale)
                                 (update-in [:market :bbo :ask] scale))
                        [_ out] (revalidate reviewed live (:account reviewed))]
                    (false? (:ok? out)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
