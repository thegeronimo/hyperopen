(ns hyperopen.api.fresh-reads-test
  "What decides whether something is sent is read anew, through the app's own request
  client. An answer from before, or one that is already on its way, does not do."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-vault-funding :as vault-funding]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-book :as execution-book]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-preflight :as execution-preflight]
            [hyperopen.strategies.infrastructure.executor :as strategies-executor]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.info-client :as info-client]))

(def ^:private account "0x1111111111111111111111111111111111111111")
(def ^:private vault "0x2222222222222222222222222222222222222222")

(defn- answer
  [{:strs [type]}]
  (case type
    "userVaultEquities" [{:vaultAddress vault :equity "6000.5" :lockedUntilTimestamp 7}]
    "clearinghouseState" {:assetPositions []}
    "spotClearinghouseState" {:balances []}
    []))

(def ^:private reads
  [["the vaults, before vault transfers"
    #(vault-funding/*read-vault-equities!* (atom {:wallet {:address account}}) account)
    (fn [rows]
      (is (= [{:vault-address vault :equity 6000.5 :locked-until-ms 7}]
             (map (fn [row] (dissoc row :equity-raw)) rows))))
    {"userVaultEquities" 1}]
   ["open orders and TWAPs, before orders of the optimizer"
    #(execution-book/request-open-orders! account #{"" "xyz"})
    (fn [{:keys [orders-by-venue]}]
      (is (= #{"" "xyz"} (set (keys orders-by-venue)))))
    {"twapHistory" 1 "frontendOpenOrders" 2}]
   ["the positions, before orders of the optimizer"
    #(execution-preflight/request-holdings! account {:venues #{"" "xyz"} :spot? true})
    (fn [{:keys [states-by-venue]}]
      (is (= #{"" "xyz"} (set (keys states-by-venue)))))
    {"spotClearinghouseState" 1 "clearinghouseState" 2}]])

(deftest a-read-before-sending-goes-out-every-time-test
  (async done
    (-> (reduce
         (fn [chain [label read! check! posts]]
           (.then chain
                  (fn [_]
                    (.then (info-client/with-answers!
                            answer
                            (fn [_]
                              (.then (js/Promise.all #js [(read!) (read!)])
                                     (fn [first-two]
                                       (.then (read!) #(conj (vec first-two) %))))))
                           (fn [[answers posted]]
                             (testing label
                               (is (= 3 (count answers)))
                               (run! check! answers)
                               (is (= (update-vals posts #(* 3 %))
                                      (frequencies (map #(get % "type") posted))))))))))
         (js/Promise.resolve nil)
         reads)
        (.catch (async-support/unexpected-error done))
        (.then (fn [_] (done))))))

(deftest the-fills-of-a-strategy-are-read-through-the-same-client-test
  (async done
    (-> (info-client/with-answers!
         (constantly [{:coin "xyz:A" :px "2" :sz "1" :side "B" :closedPnl "0" :fee "0" :oid 4 :time 3}])
         #(strategies-executor/read-fills! {:post-info! api-state/post-info! :now-ms! platform/now-ms}
                                           {:address account :dex "xyz" :start-ms 1 :end-ms 5}))
        (.then (fn [[fills posted]]
                 (is (= [4] (map :oid fills)))
                 (is (= [["userFillsByTime" 1 5]] (map (juxt #(get % "type") #(get % "startTime") #(get % "endTime")) posted)))))
        (.catch (async-support/unexpected-error done))
        (.then (fn [_] (done))))))
