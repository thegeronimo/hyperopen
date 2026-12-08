(ns hyperopen.trading-indicators-modules-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [goog.object :as gobj]
            [shadow.loader :as loader]
            [hyperopen.trading-crypto.module]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.trading-indicators-modules :as trading-indicators-modules]
            [hyperopen.views.trading-chart.indicators-module]))

(def ^:private case-count
  40)

(def ^:private loader-case-gen
  (gen/fmap (fn [[kind loaded? value]]
              {:kind kind :loaded? loaded? :value value})
            (gen/tuple (gen/elements [:nil :promise :thenable :rejected])
                       gen/boolean
                       gen/any-printable)))

(defn- loader-result
  [{:keys [kind value]}]
  (case kind
    :nil nil
    :promise (js/Promise.resolve value)
    :thenable #js {:then (fn [resolve _reject] (resolve value))}
    :rejected (js/Promise.reject (js/Error. "loader failed"))))

(defn- expect-resolved?
  [{:keys [kind loaded?]}]
  (or loaded? (not= kind :rejected)))

(defn- export-handle
  [path-segments export-key]
  (let [root (or (some-> js/goog .-global) js/globalThis)
        module-root (reduce (fn [acc segment] (gobj/get acc segment)) root path-segments)
        original (gobj/get module-root export-key)]
    {:hide! (fn [] (gobj/set module-root export-key nil))
     :restore! (fn [] (gobj/set module-root export-key original))}))

(defn- settle
  [promise]
  (.then promise
         (fn [result] {:outcome :resolved :result result})
         (fn [err] {:outcome :rejected :error err})))

(defn- run-case
  [{:keys [load! reset! loading? hide! restore! post-state]} loader-case]
  (reset!)
  (if (:loaded? loader-case) (restore!) (hide!))
  (let [promise (with-redefs [loader/loaded? (constantly (:loaded? loader-case))
                              loader/load (fn [_]
                                            (when (not= :rejected (:kind loader-case))
                                              (restore!))
                                            (loader-result loader-case))]
                  (load!))]
    (-> (settle promise)
        (.then (fn [settled]
                 (let [loading-after? (loading?)
                       state-ok? (post-state loader-case)]
                   (reset!)
                   (restore!)
                   (assoc settled
                          :loading-after? loading-after?
                          :state-ok? state-ok?
                          :case loader-case)))))))

(defn- run-cases
  [runtime cases]
  (reduce (fn [acc-promise loader-case]
            (.then acc-promise
                   (fn [acc]
                     (.then (run-case runtime loader-case)
                            (fn [settled] (conj acc settled))))))
          (js/Promise.resolve [])
          cases))

(defn- violations
  [export-key settled-cases]
  (remove (fn [{:keys [outcome result loading-after? state-ok?] :as settled}]
            (let [expected-resolved? (expect-resolved? (:case settled))]
              (and (false? loading-after?)
                   (true? state-ok?)
                   (= expected-resolved? (= :resolved outcome))
                   (or (not expected-resolved?)
                       (and (map? result) (fn? (get result export-key)))))))
          settled-cases))

(defn- assert-runtime-holds
  [export-key runtime done]
  (let [cases (gen/sample loader-case-gen case-count)]
    (-> (run-cases runtime cases)
        (.then (fn [settled-cases]
                 (let [bad (violations export-key settled-cases)]
                   (is (empty? bad) (pr-str (map :case (take 3 bad)))))
                 (done)))
        (.catch (fn [err]
                  (is false (str "Unexpected error: " err))
                  (done))))))

(deftest indicators-loader-resolves-and-clears-inflight-for-any-loader-result-shape-property-test
  (async done
    (let [store (atom nil)
          handle (export-handle ["hyperopen" "views" "trading_chart" "indicators_module"]
                                "calculateIndicator")
          runtime (merge
                   handle
                   {:load! (fn []
                             (reset! store {:trade-modules
                                            {:indicators (trading-indicators-modules/default-state)}})
                             (trading-indicators-modules/load-trading-indicators-module! store))
                    :reset! trading-indicators-modules/reset-trading-indicators-module-state!
                    :loading? (fn [] (trading-indicators-modules/trading-indicators-loading? {}))
                    :post-state (fn [loader-case]
                                  (if (expect-resolved? loader-case)
                                    (true? (get-in @store [:trade-modules :indicators :loaded?]))
                                    (some? (trading-indicators-modules/trading-indicators-error @store))))})]
      (assert-runtime-holds :calculate-indicator runtime done))))

(deftest crypto-loader-resolves-and-clears-inflight-for-any-loader-result-shape-property-test
  (async done
    (let [handle (export-handle ["hyperopen" "trading_crypto" "module"] "createAgentCredentials")
          runtime (merge
                   handle
                   {:load! trading-crypto-modules/load-trading-crypto-module!
                    :reset! trading-crypto-modules/reset-trading-crypto-module-state!
                    :loading? (fn []
                                (some? @@#'trading-crypto-modules/inflight-trading-crypto-load*))
                    :post-state (fn [_] true)})]
      (assert-runtime-holds :create-agent-credentials! runtime done))))
