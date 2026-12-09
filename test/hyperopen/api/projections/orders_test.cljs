(ns hyperopen.api.projections.orders-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.account.rest-fill-aggregates :as rest-fill-aggregates]
            [hyperopen.api.projections.orders :as orders]))

(deftest named-dex-snapshot-carries-its-request-time-only-when-given-test
  (let [stamped (orders/apply-open-orders-success {:orders {}} "xyz" [{:oid 2}] 1500)
        restamped (orders/apply-open-orders-success stamped "xyz" [{:oid 3}])
        base (orders/apply-open-orders-success {:orders {}} nil [{:oid 1}] 1500)]
    (is (= {"xyz" 1500} (get-in stamped orders/open-orders-snapshot-requested-at-path)))
    (is (= {} (get-in restamped orders/open-orders-snapshot-requested-at-path))
        "a snapshot stored without a request time does not inherit the previous one")
    (is (nil? (get-in base orders/open-orders-snapshot-requested-at-path)))
    (is (= {:open-orders-hydrated? true :open-orders-snapshot-by-dex {"vault" [{:oid 2}]}}
           (:orders (orders/apply-open-orders-success {:orders {}} "vault" [{:oid 2}]))))))

(deftest order-projections-target-expected-state-paths-test
  (let [state {:orders {}}
        open-orders (orders/apply-open-orders-success state nil [{:oid 1}])
        open-orders-by-dex (orders/apply-open-orders-success state "vault" [{:oid 2}])
        open-orders-error (orders/apply-open-orders-error state (js/Error. "open-orders"))
        fills (orders/apply-user-fills-success state [{:tid 1}])
        fills-error (orders/apply-user-fills-error state (js/Error. "fills"))]
    (is (= true (get-in open-orders [:orders :open-orders-hydrated?])))
    (is (= true (get-in open-orders-by-dex [:orders :open-orders-hydrated?])))
    (is (= [{:oid 1}] (get-in open-orders [:orders :open-orders-snapshot])))
    (is (= [{:oid 2}] (get-in open-orders-by-dex [:orders :open-orders-snapshot-by-dex "vault"])))
    (is (= "Error: open-orders" (get-in open-orders-error [:orders :open-error])))
    (is (= :unexpected (get-in open-orders-error [:orders :open-error-category])))
    (is (= [{:tid 1}] (get-in fills [:orders :fills])))
    (is (= "Error: fills" (get-in fills-error [:orders :fills-error])))
    (is (= :unexpected (get-in fills-error [:orders :fills-error-category])))))

(deftest apply-open-orders-success-filters-recently-canceled-oids-for-base-and-dex-snapshots-test
  (let [state {:orders {:recently-canceled-oids #{22}}}
        base (orders/apply-open-orders-success state
                                               nil
                                               [{:coin "BTC" :oid 22}
                                                {:coin "ETH" :oid 23}])
        per-dex (orders/apply-open-orders-success state
                                                  "dex-a"
                                                  [{:order {:coin "BTC" :oid 22}}
                                                   {:order {:coin "SOL" :oid 24}}])]
    (is (= [{:coin "ETH" :oid 23}]
           (get-in base [:orders :open-orders-snapshot])))
    (is (= [{:order {:coin "SOL" :oid 24}}]
           (get-in per-dex [:orders :open-orders-snapshot-by-dex "dex-a"])))
    (is (= #{22}
           (get-in base [:orders :recently-canceled-oids])))
    (is (= true
           (get-in base [:orders :open-orders-hydrated?])))
    (is (= true
           (get-in per-dex [:orders :open-orders-hydrated?])))))

(deftest a-rest-page-keeps-websocket-fills-that-arrived-while-it-was-in-flight-test
  (let [earlier-ws {:tid 1 :coin "BTC" :oid 10 :time 1000}
        arrived-ws {:tid 3 :coin "BTC" :oid 30 :time 4000}
        same-instant-ws {:tid 6 :coin "SOL" :oid 60 :time 3500}
        summarised-ws {:tid 4 :coin "ETH" :oid 40 :time 3500}
        page [{:tid 5 :coin "ETH" :oid 40 :time 3500}
              {:tid 2 :coin "BTC" :oid 20 :time 2000}]
        state {:orders {:fills [arrived-ws same-instant-ws summarised-ws earlier-ws]}}
        fills (get-in (orders/apply-user-fills-success state page) [:orders :fills])]
    (is (= [3 6 5 2] (mapv :tid fills))
        "rows from the page's newest instant on lead unless the page summarises their order; older rows go")
    (is (= [2 3 5 6] (sort (mapv :tid (get-in (orders/apply-user-fills-success state "0xabc" page)
                                            [:orders :fills])))))))

(deftest a-second-rest-page-replaces-the-first-test
  (let [first-page (get-in (orders/apply-user-fills-success {:orders {:fills []}}
                                                            [{:tid 1 :coin "BTC" :oid 1 :time 1000}])
                           [:orders :fills])
        fills (get-in (orders/apply-user-fills-success {:orders {:fills first-page}}
                                                       [{:tid 2 :coin "BTC" :oid 2 :time 900}])
                      [:orders :fills])]
    (is (= [2] (mapv :tid fills)))
    (is (= [] (rest-fill-aggregates/outside-rest-aggregates fills [{:coin "BTC" :oid 2 :time 900}])))))
