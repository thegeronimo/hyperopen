(ns hyperopen.api.service-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.api.runtime :as api-runtime]
            [hyperopen.api.service :as api-service]))

(defn- stub-client
  [{:keys [stats reset-calls]}]
  {:request-info! (fn [& _] (js/Promise.resolve {}))
   :get-request-stats (fn [] stats)
   :reset! (fn [] (swap! reset-calls inc))})

(deftest service-resets-client-and-runtime-state-test
  (let [reset-calls (atom 0)
        stats {:started {:high 1 :low 0}}
        service (api-service/make-service
                 {:info-client-instance (stub-client {:stats stats
                                                      :reset-calls reset-calls})})
        runtime (api-service/runtime service)]
    (is (= stats (api-service/get-request-stats service)))
    (api-runtime/set-public-webdata2-cache! runtime {:snapshot true})
    (api-runtime/set-ensure-perp-dexs-flight! runtime (js/Promise.resolve :inflight))
    (api-service/reset-service! service)
    (is (= 1 @reset-calls))
    (is (nil? (api-runtime/public-webdata2-cache runtime)))
    (is (nil? (api-runtime/ensure-perp-dexs-flight runtime)))))

(deftest ensure-perp-dexs-data-single-flight-test
  (async done
    (let [reset-calls (atom 0)
          service (api-service/make-service
                   {:info-client-instance (stub-client {:stats {}
                                                        :reset-calls reset-calls})})
          store (atom {:perp-dexs []})
          calls (atom 0)
          resolve! (atom nil)
          request-perp-dexs! (fn [_opts]
                               (swap! calls inc)
                               (js/Promise.
                                (fn [resolve _]
                                  (reset! resolve! resolve))))
          p1 (api-service/ensure-perp-dexs-data! service store request-perp-dexs! {})
          p2 (api-service/ensure-perp-dexs-data! service store request-perp-dexs! {})]
      (is (identical? p1 p2))
      (is (= 1 @calls))
      (@resolve! ["dex-a"])
      (-> (js/Promise.all #js [p1 p2])
          (.then (fn [results]
                   (is (= [{:dex-names ["dex-a"]
                            :fee-config-by-name {}}
                           {:dex-names ["dex-a"]
                            :fee-config-by-name {}}]
                          (js->clj results)))
                   (is (nil? (api-runtime/ensure-perp-dexs-flight (api-service/runtime service))))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))

(deftest ensure-public-webdata2-caches-unless-forced-test
  (async done
    (let [reset-calls (atom 0)
          service (api-service/make-service
                   {:info-client-instance (stub-client {:stats {}
                                                        :reset-calls reset-calls})})
          calls (atom 0)
          request-public-webdata2! (fn [_opts]
                                     (let [n (swap! calls inc)]
                                       (js/Promise.resolve {:snapshot n})))]
      (-> (api-service/ensure-public-webdata2! service request-public-webdata2! {})
          (.then (fn [first-snapshot]
                   (is (= {:snapshot 1} first-snapshot))
                   (api-service/ensure-public-webdata2! service request-public-webdata2! {})))
          (.then (fn [cached-snapshot]
                   (is (= {:snapshot 1} cached-snapshot))
                   (is (= 1 @calls))
                   (api-service/ensure-public-webdata2! service request-public-webdata2! {:force? true})))
          (.then (fn [forced-snapshot]
                   (is (= {:snapshot 2} forced-snapshot))
                   (is (= 2 @calls))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))

(defn- catalog-service
  []
  (api-service/make-service
   {:info-client-instance (stub-client {:stats {}
                                        :reset-calls (atom 0)})}))

(deftest request-asset-selector-catalog-shares-one-in-flight-full-load-test
  (async done
    (let [service (catalog-service)
          store (atom {:active-asset "BTC"})
          calls (atom [])
          resolvers (atom [])
          request! (fn [label]
                     (fn []
                       (swap! calls conj label)
                       (js/Promise.
                        (fn [resolve _]
                          (swap! resolvers conj resolve)))))
          full-a (api-service/request-asset-selector-catalog! service store {:phase :full} (request! :full-a))
          full-b (api-service/request-asset-selector-catalog! service store nil (request! :full-b))
          bootstrap (api-service/request-asset-selector-catalog! service store {:phase :bootstrap} (request! :bootstrap))]
      (is (identical? full-a full-b))
      (is (not (identical? full-a bootstrap)))
      (is (= [:full-a :bootstrap] @calls))
      (doseq [resolve! @resolvers]
        (resolve! {:phase :full}))
      (-> (js/Promise.all #js [full-a full-b])
          (.then (fn [results]
                   (is (= [{:phase :full} {:phase :full}] (vec results)))
                   (is (nil? (api-runtime/asset-selector-catalog-flight (api-service/runtime service)
                                                                        [:full "BTC"])))
                   (api-service/request-asset-selector-catalog! service store {:phase :full} (request! :full-again))
                   (is (= [:full-a :bootstrap :full-again] @calls))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))

(deftest request-asset-selector-catalog-does-not-share-across-active-assets-test
  (let [service (catalog-service)
        store (atom {:active-asset "BTC"})
        calls (atom [])
        request! (fn [label]
                   (fn []
                     (swap! calls conj label)
                     (js/Promise. (fn [_ _] nil))))
        btc (api-service/request-asset-selector-catalog! service store {:phase :full} (request! :btc))
        _ (swap! store assoc :active-asset "ETH")
        eth (api-service/request-asset-selector-catalog! service store {:phase :full} (request! :eth))]
    (is (not (identical? btc eth)))
    (is (= [:btc :eth] @calls))))

(deftest request-asset-selector-catalog-releases-a-rejected-flight-test
  (async done
    (let [service (catalog-service)
          store (atom {:active-asset "BTC"})
          calls (atom 0)
          failing (api-service/request-asset-selector-catalog!
                   service store {:phase :full}
                   (fn []
                     (swap! calls inc)
                     (js/Promise.reject (js/Error. "boom"))))]
      (-> failing
          (.then (fn [_]
                   (is false "Expected the catalog request to reject")
                   (done)))
          (.catch (fn [err]
                    (is (= "boom" (.-message err)))
                    (is (nil? (api-runtime/asset-selector-catalog-flight (api-service/runtime service)
                                                                         [:full "BTC"])))
                    (api-service/request-asset-selector-catalog!
                     service store {:phase :full}
                     (fn []
                       (swap! calls inc)
                       (js/Promise.resolve :ok)))
                    (is (= 2 @calls))
                    (done)))))))

(deftest request-asset-selector-catalog-passes-through-non-promise-results-test
  (let [service (catalog-service)
        store (atom {:active-asset "BTC"})]
    (is (= {:ok true}
           (api-service/request-asset-selector-catalog! service store {:phase :full} (constantly {:ok true}))))
    (is (nil? (api-runtime/asset-selector-catalog-flight (api-service/runtime service) [:full "BTC"])))))
