(ns hyperopen.portfolio.application.metrics-bridge-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.application.metrics-bridge :as metrics-bridge]
            [hyperopen.system :as system]))

(def ^:private gen-metrics-result
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [n] {:portfolio-values {:n n}}) gen/small-integer)
               (gen/return {})]))

(def ^:private gen-signature
  (gen/map gen/keyword gen/small-integer {:max-elements 3}))

(defn- run-request
  [initial-ui previous-signature signature]
  (let [store (atom {:portfolio-ui initial-ui})]
    (with-redefs [system/store store
                  metrics-bridge/last-metrics-request (atom (when previous-signature
                                                              {:signature previous-signature}))
                  metrics-bridge/metrics-worker nil]
      (metrics-bridge/request-metrics-computation! {} signature)
      @store)))

(deftest background-recompute-never-raises-loading-over-existing-metrics-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [metrics-result gen-metrics-result
                               loading? gen/boolean
                               old-signature gen-signature
                               new-signature gen-signature]
                  (let [ui {:metrics-loading? loading?
                            :metrics-result metrics-result}
                        after (run-request ui old-signature new-signature)
                        ui-after (:portfolio-ui after)]
                    (cond
                      (= old-signature new-signature) (= {:portfolio-ui ui} after)
                      (some? metrics-result) (= {:portfolio-ui ui} after)
                      :else (and (true? (:metrics-loading? ui-after))
                                 (nil? (:metrics-result ui-after)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest repeated-signature-request-never-writes-store-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [metrics-result gen-metrics-result
                               signature gen-signature]
                  (let [store (atom {:portfolio-ui {:metrics-loading? false
                                                    :metrics-result metrics-result}})]
                    (with-redefs [system/store store
                                  metrics-bridge/last-metrics-request (atom nil)
                                  metrics-bridge/metrics-worker nil]
                      (metrics-bridge/request-metrics-computation! {} signature)
                      (swap! store assoc-in [:portfolio-ui :metrics-loading?] false)
                      (let [before-second @store]
                        (metrics-bridge/request-metrics-computation! {} signature)
                        (= before-second @store))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
