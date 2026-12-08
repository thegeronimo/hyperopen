(ns hyperopen.runtime.api-effects-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.runtime.api-effects :as api-effects]))

(deftest fetch-asset-selector-markets-uses-default-and-explicit-options-test
  (let [calls (atom [])
        request-fn (fn [store opts]
                     (swap! calls conj [store opts])
                     (js/Promise.resolve
                      {:phase (if (= :bootstrap (:phase opts)) :bootstrap :full)
                       :market-state {:markets [] :loaded-at-ms 1}}))
        store (atom {})]
    (api-effects/fetch-asset-selector-markets!
     {:store store
      :request-asset-selector-markets-fn request-fn
      :begin-asset-selector-load (fn [state phase]
                                   (assoc-in state [:asset-selector :phase] phase))
      :apply-asset-selector-success (fn [state phase _]
                                      (assoc-in state [:asset-selector :phase] phase))
      :apply-asset-selector-error (fn [state _] state)})
    (api-effects/fetch-asset-selector-markets!
     {:store store
      :opts {:phase :bootstrap}
      :request-asset-selector-markets-fn request-fn
      :begin-asset-selector-load (fn [state phase]
                                   (assoc-in state [:asset-selector :phase] phase))
      :apply-asset-selector-success (fn [state phase _]
                                      (assoc-in state [:asset-selector :phase] phase))
      :apply-asset-selector-error (fn [state _] state)})
    (is (= [[store {:phase :full}]
            [store {:phase :bootstrap}]]
           @calls))))

(deftest fetch-asset-selector-markets-persists-spot-meta-when-returned-test
  (async done
  (let [store (atom {})
        request-fn (fn [_store _opts]
                     (js/Promise.resolve
                      {:phase :full
                       :spot-meta {:tokens [{:index 0 :name "USDC"}]}
                       :market-state {:markets [] :loaded-at-ms 1}}))]
    (-> (api-effects/fetch-asset-selector-markets!
         {:store store
          :request-asset-selector-markets-fn request-fn
          :begin-asset-selector-load (fn [state phase]
                                       (assoc-in state [:asset-selector :phase] phase))
          :apply-spot-meta-success (fn [state spot-meta]
                                     (assoc-in state [:spot :meta] spot-meta))
          :apply-asset-selector-success (fn [state phase _]
                                          (assoc-in state [:asset-selector :phase] phase))
          :apply-asset-selector-error (fn [state _] state)})
        (.then (fn [_]
                 (is (= {:tokens [{:index 0 :name "USDC"}]}
                        (get-in @store [:spot :meta])))
                 (done)))
        (.catch (fn [err]
                  (is false (str "Unexpected error: " err))
                  (done)))))))

(deftest fetch-asset-selector-markets-applies-a-shared-result-once-and-runs-every-callers-hook-test
  (async done
    (let [store (atom {})
          shared (js/Promise.resolve
                  {:phase :full
                   :spot-meta {:tokens [{:index 0 :name "USDC"}]}
                   :market-state {:markets [{:key "perp:BTC"}] :loaded-at-ms 1}})
          applies (atom 0)
          after-success (atom [])
          notifications (atom 0)
          deps {:store store
                :request-asset-selector-markets-fn (fn [_store _opts] shared)
                :begin-asset-selector-load (fn [state phase]
                                             (-> state
                                                 (assoc-in [:asset-selector :loading?] true)
                                                 (assoc-in [:asset-selector :phase] phase)))
                :apply-spot-meta-success (fn [state spot-meta]
                                           (assoc-in state [:spot :meta] spot-meta))
                :apply-asset-selector-success (fn [state _phase market-state]
                                                (swap! applies inc)
                                                (-> state
                                                    (assoc-in [:asset-selector :markets] (:markets market-state))
                                                    (assoc-in [:asset-selector :loading?] false)))
                :apply-asset-selector-error (fn [state _] state)
                :after-asset-selector-success! (fn [_store phase _market-state]
                                                 (swap! after-success conj [:startup phase]))}
          first-load (api-effects/fetch-asset-selector-markets! deps)
          second-load (api-effects/fetch-asset-selector-markets!
                       (assoc deps :after-asset-selector-success!
                              (fn [_store phase _market-state]
                                (swap! after-success conj [:effect phase]))))]
      (add-watch store ::count (fn [_ _ _ _] (swap! notifications inc)))
      (-> (js/Promise.all #js [first-load second-load])
          (.then (fn [results]
                   (is (= [[{:key "perp:BTC"}] [{:key "perp:BTC"}]] (vec results)))
                   (is (= 2 @applies))
                   (is (= [[:startup :full] [:effect :full]] @after-success))
                   (is (= 2 @notifications) "spot meta and catalog of the first apply only")
                   (is (= {:spot {:meta {:tokens [{:index 0 :name "USDC"}]}}
                           :asset-selector {:loading? false
                                            :phase :full
                                            :markets [{:key "perp:BTC"}]}}
                          @store))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))

(deftest load-user-data-issues-fetches-only-when-address-present-test
  (let [open-orders-calls (atom [])
        fills-calls (atom [])
        funding-calls (atom [])
        store (atom {})]
    (api-effects/load-user-data!
     {:store store
      :address nil
      :request-frontend-open-orders! (fn [address _opts]
                                       (swap! open-orders-calls conj [address])
                                       (js/Promise.resolve []))
      :request-user-fills! (fn [address _opts]
                             (swap! fills-calls conj [address])
                             (js/Promise.resolve []))
      :apply-open-orders-success (fn [state _dex rows]
                                   (assoc-in state [:orders :open-orders-snapshot] rows))
      :apply-open-orders-error (fn [state err]
                                 (assoc-in state [:orders :open-error] (str err)))
      :apply-user-fills-success (fn [state rows]
                                  (assoc-in state [:orders :fills] rows))
      :apply-user-fills-error (fn [state err]
                                (assoc-in state [:orders :fills-error] (str err)))
      :fetch-and-merge-funding-history! (fn [runtime-store address opts]
                                          (swap! funding-calls conj [runtime-store address opts]))})
    (is (empty? @open-orders-calls))
    (is (empty? @fills-calls))
    (is (empty? @funding-calls))
    (api-effects/load-user-data!
     {:store store
      :address "0xabc"
      :request-frontend-open-orders! (fn [address _opts]
                                       (swap! open-orders-calls conj [address])
                                       (js/Promise.resolve []))
      :request-user-fills! (fn [address _opts]
                             (swap! fills-calls conj [address])
                             (js/Promise.resolve []))
      :apply-open-orders-success (fn [state _dex rows]
                                   (assoc-in state [:orders :open-orders-snapshot] rows))
      :apply-open-orders-error (fn [state err]
                                 (assoc-in state [:orders :open-error] (str err)))
      :apply-user-fills-success (fn [state rows]
                                  (assoc-in state [:orders :fills] rows))
      :apply-user-fills-error (fn [state err]
                                (assoc-in state [:orders :fills-error] (str err)))
      :fetch-and-merge-funding-history! (fn [runtime-store address opts]
                                          (swap! funding-calls conj [runtime-store address opts]))})
    (is (= [["0xabc"]] @open-orders-calls))
    (is (= [["0xabc"]] @fills-calls))
    (is (= [[store "0xabc" {:priority :high}]] @funding-calls))))

(deftest load-user-data-defaults-to-selected-subaccount-test
  (let [owner-address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        subaccount-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        open-orders-calls (atom [])
        fills-calls (atom [])
        funding-calls (atom [])
        store (atom {:wallet {:address owner-address}
                     :account-context {:subaccounts
                                       {:selected-address subaccount-address
                                        :rows [{:sub-account-user subaccount-address
                                                :master owner-address
                                                :name "Desk A"}]}}})]
    (api-effects/load-user-data!
     {:store store
      :request-frontend-open-orders! (fn [address opts]
                                       (swap! open-orders-calls conj [address opts])
                                       (js/Promise.resolve []))
      :request-user-fills! (fn [address opts]
                             (swap! fills-calls conj [address opts])
                             (js/Promise.resolve []))
      :apply-open-orders-success (fn [state _dex rows]
                                   (assoc-in state [:orders :open-orders-snapshot] rows))
      :apply-open-orders-error (fn [state err]
                                 (assoc-in state [:orders :open-error] (str err)))
      :apply-user-fills-success (fn [state rows]
                                  (assoc-in state [:orders :fills] rows))
      :apply-user-fills-error (fn [state err]
                                (assoc-in state [:orders :fills-error] (str err)))
      :fetch-and-merge-funding-history! (fn [runtime-store address opts]
                                          (swap! funding-calls conj [runtime-store address opts]))})
    (is (= [[subaccount-address {:priority :high}]]
           @open-orders-calls))
    (is (= [[subaccount-address {:priority :high}]]
           @fills-calls))
    (is (= [[store subaccount-address {:priority :high}]]
           @funding-calls))))
