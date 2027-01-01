(ns hyperopen.websocket.diagnostics.view-model-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is]]
            [hyperopen.websocket.diagnostics.schema :as diagnostics-schema]
            [hyperopen.websocket.diagnostics.view-model :as diagnostics-vm]))

(def ^:private address
  "0x1234567890abcdef1234567890abcdef12345678")

(defn- base-state
  []
  {:router {:path "/trade"}
   :trade-ui {:mobile-surface :ticket}
   :websocket {:health {:generated-at-ms 1700000000000
                        :transport {:state :connected
                                    :freshness :live
                                    :last-recv-at-ms 1699999999500
                                    :expected-traffic? true
                                    :attempt 2
                                    :last-close {:code 1006
                                                 :reason "abnormal"
                                                 :at-ms 1699999999000}}
                        :groups {:orders_oms {:worst-status :idle}
                                 :market_data {:worst-status :live}
                                 :account {:worst-status :n-a}}
                        :streams {["openOrders" nil address nil nil]
                                  {:group :orders_oms
                                   :topic "openOrders"
                                   :subscribed? true
                                   :status :n-a
                                   :last-payload-at-ms 1699999999500
                                   :stale-threshold-ms nil
                                   :descriptor {:type "openOrders"
                                                :user address}}}
                        :market-projection {:stores [{:store-id nil
                                                      :pending-count 0
                                                      :overwrite-total 0
                                                      :flush-count 1
                                                      :max-pending-depth 1
                                                      :p95-flush-duration-ms 6
                                                      :last-flush-duration-ms 6
                                                      :last-queue-wait-ms 2}]
                                            :flush-events [{:seq 1
                                                            :at-ms 1699999999900
                                                            :store-id nil
                                                            :pending-count 1
                                                            :overwrite-count 0
                                                            :flush-duration-ms 6
                                                            :queue-wait-ms 2}]}}}
   :websocket-ui {:diagnostics-open? true
                  :reveal-sensitive? false
                  :copy-status nil
                  :show-surface-freshness-cues? true
                  :reset-counts {:orders_oms 1}
                  :diagnostics-timeline [{:event :connected
                                          :at-ms 1699999999800
                                          :details {:user address}}]}})

(deftest footer-view-model-satisfies-schema-and-omits-addresses-test
  (let [vm (diagnostics-vm/footer-view-model
            (base-state)
            {:wall-now-ms 1700000001000
             :diagnostics-timeline-limit 10
             :network-hint {:effective-type "3g"
                            :rtt 450
                            :downlink 0.7
                            :save-data? false}})]
    (is (s/valid? ::diagnostics-schema/footer-vm vm))
    (is (= "Connected" (get-in vm [:diagnostics :support :events 0 :label])))
    (is (not (.includes (pr-str vm) address)))))

(deftest footer-view-model-surfaces-info-rate-limit-test
  (let [vm (diagnostics-vm/footer-view-model
            (assoc-in (base-state) [:websocket-ui :info-rate-limit]
                      {:count 2 :until-ms 1700000005000 :last-at-ms 1700000000500})
            {:wall-now-ms 1700000001000
             :diagnostics-timeline-limit 10})
        diagnostics (:diagnostics vm)
        rate-limit (:rate-limit diagnostics)
        counter-labels (mapv :label (get-in diagnostics [:support :counters]))]
    (is (s/valid? ::diagnostics-schema/footer-vm vm))
    (is (true? (:active? rate-limit)))
    (is (= 2 (:count rate-limit)))
    (is (= 4 (:retry-in-seconds rate-limit)))
    (is (some #{"Rate limits hit"} counter-labels))))

(deftest footer-view-model-omits-info-rate-limit-when-never-throttled-test
  (let [vm (diagnostics-vm/footer-view-model
            (base-state)
            {:wall-now-ms 1700000001000
             :diagnostics-timeline-limit 10})
        diagnostics (:diagnostics vm)
        counter-labels (mapv :label (get-in diagnostics [:support :counters]))]
    (is (nil? (:rate-limit diagnostics)))
    (is (not (some #{"Rate limits hit"} counter-labels)))))

(deftest footer-view-model-hides-market-projection-from-visible-diagnostics-test
  (let [vm (diagnostics-vm/footer-view-model
            (base-state)
            {:wall-now-ms 1700000001000
             :diagnostics-timeline-limit 10})]
    (is (not (contains? (:diagnostics vm) :market-projection)))))

(deftest footer-and-panel-agree-when-the-connection-drops-test
  (let [vm (diagnostics-vm/footer-view-model
            (update-in (base-state) [:websocket :health :transport] merge
                       {:state :disconnected
                        :freshness :offline
                        :last-recv-at-ms 1699999980000})
            {:wall-now-ms 1700000001000})]
    (is (= "Offline" (get-in vm [:connection-meter :label])))
    (is (= :offline (get-in vm [:diagnostics :state])))
    (is (= "Disconnected for 20s" (get-in vm [:diagnostics :title])))))

(deftest open-order-safety-setting-reaches-the-disconnected-panel-test
  (let [disconnected (update-in (base-state) [:websocket :health :transport] merge
                                {:state :disconnected
                                 :freshness :offline
                                 :last-recv-at-ms 1699999980000})]
    (doseq [[settings warned?] [[nil false]
                                [{:open-order-safety-mode :off} false]
                                [{:open-order-safety-mode :strict} true]
                                [{:open-order-safety-mode :extended} true]]]
      (let [reason (get-in (diagnostics-vm/footer-view-model
                            (assoc disconnected :trading-settings settings)
                            {:wall-now-ms 1700000001000})
                           [:diagnostics :reason])]
        (is (= warned? (.includes reason "Open order safety may cancel your open orders"))
            (pr-str settings))))))
