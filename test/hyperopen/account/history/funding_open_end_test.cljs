(ns hyperopen.account.history.funding-open-end-test
  "The funding-history end bound tracks wall-clock now until the user sets it,
   so live userFundings rows that arrive after boot stay visible."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.history.funding-actions :as funding-actions]
            [hyperopen.platform :as platform]
            [hyperopen.websocket.user-runtime.handlers :as handlers]))

(def ^:private alice "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def ^:private boot-ms 1700000000000)
(def ^:private hour-ms 3600000)

(defn- funding-row [time-ms]
  {:time time-ms :coin "BTC" :szi "0.5" :usdc "-1.2" :fundingRate "0.0000125"})

(defn- booted-state []
  (with-redefs [platform/now-ms (fn [] boot-ms)]
    {:wallet {:address alice}
     :account-info {:funding-history (funding-actions/default-funding-history-state)}
     :orders {:fundings-raw [] :fundings []}}))

(defn- saved-value [effects path]
  (some (fn [[p v]] (when (= p path) v)) (second (first effects))))

(deftest live-funding-after-boot-is-shown-test
  (let [row-ms (+ boot-ms hour-ms)
        store (atom (booted-state))]
    (with-redefs [platform/now-ms (fn [] (+ boot-ms (* 2 hour-ms)))]
      ((handlers/user-fundings-handler store)
       {:channel "userFundings" :data {:user alice :fundings [(funding-row row-ms)]}})
      (testing "the websocket handler projects the live row"
        (is (= [row-ms] (mapv :time-ms (get-in @store [:orders :fundings])))))
      (testing "reopening the tab keeps it"
        (is (= [row-ms]
               (mapv :time-ms (saved-value (funding-actions/select-funding-history-tab @store)
                                           [:orders :fundings])))))
      (testing "the CSV export includes it"
        (is (= [row-ms]
               (mapv :time-ms (second (first (funding-actions/export-funding-history-csv @store))))))))))

(deftest view-all-keeps-the-end-open-test
  (let [row-ms (+ boot-ms (* 3 hour-ms))
        viewed (with-redefs [platform/now-ms (fn [] (+ boot-ms hour-ms))]
                 (saved-value (funding-actions/view-all-funding-history (booted-state))
                              [:account-info :funding-history :filters]))
        state (-> (booted-state)
                  (assoc-in [:account-info :funding-history :filters] viewed)
                  (assoc-in [:orders :fundings-raw]
                            [{:id "late" :time-ms row-ms :coin "BTC"}]))]
    (with-redefs [platform/now-ms (fn [] (+ boot-ms (* 4 hour-ms)))]
      (is (= [row-ms]
             (mapv :time-ms (saved-value (funding-actions/select-funding-history-tab state)
                                         [:orders :fundings])))))))

(deftest a-user-set-end-closes-the-window-test
  (testing "typing an end time closes the window"
    (is (= [[:effects/save-many [[[:account-info :funding-history :draft-filters :end-time-ms]
                                  1700000000000]
                                 [[:account-info :funding-history :draft-filters :end-time-open?]
                                  false]]]]
           (funding-actions/set-funding-history-filters
            {} [:draft-filters :end-time-ms] (.toISOString (js/Date. 1700000000000))))))
  (testing "clearing it reopens the window"
    (is (= [[:effects/save-many [[[:account-info :funding-history :filters :end-time-ms] nil]
                                 [[:account-info :funding-history :filters :end-time-open?] true]]]]
           (funding-actions/set-funding-history-filters {} [:filters :end-time-ms] "  "))))
  (testing "a closed end stays put as time passes"
    (let [closed-end (+ boot-ms hour-ms)
          state (-> (booted-state)
                    (assoc-in [:account-info :funding-history :filters]
                              {:coin-set #{} :start-time-ms 0 :end-time-ms closed-end
                               :end-time-open? false})
                    (assoc-in [:orders :fundings-raw]
                              [{:id "late" :time-ms (+ closed-end hour-ms) :coin "BTC"}]))]
      (with-redefs [platform/now-ms (fn [] (+ boot-ms (* 5 hour-ms)))]
        (is (= [] (saved-value (funding-actions/select-funding-history-tab state)
                               [:orders :fundings])))))))
