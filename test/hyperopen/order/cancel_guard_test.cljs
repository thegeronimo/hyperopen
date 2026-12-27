(ns hyperopen.order.cancel-guard-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.order.cancel-guard :as cancel-guard]))

(deftest prune-open-order-payload-keeps-same-oid-row-when-rich-identity-conflicts-test
  (let [guard #{:ignored
                {:oid 22
                 :asset-id 0
                 :dex "dex-a"}}
        matching-row {:coin "BTC"
                      :oid 22
                      :asset-id 0
                      :dex "dex-a"}
        conflicting-row {:coin "ETH"
                         :oid 22
                         :asset-id 1
                         :dex "dex-b"}
        oid-only-row {:coin "UNKNOWN"
                      :oid 22}
        unrelated-row {:coin "SOL"
                       :oid 23
                       :asset-id 0
                       :dex "dex-a"}]
    (is (= {:openOrders [conflicting-row unrelated-row]}
           (cancel-guard/prune-open-order-payload
            {:openOrders [matching-row
                          conflicting-row
                          oid-only-row
                          unrelated-row]}
            guard))
        "guarded rows with matching rich identity and oid-only fallback rows are pruned; same-oid rows with conflicting asset/dex identity remain")))

(deftest a-late-refusal-is-about-its-own-row-test
  (let [cancel-of (fn [twap-id] {:action {:type "twapCancel" :a 0 :t twap-id}})
        held-back? (fn [state twap-id] (some? (cancel-guard/held-back state (cancel-of twap-id) 1200)))
        pressed (-> {}
                    (cancel-guard/note-press (cancel-of 1) 1000)
                    (cancel-guard/note-press (cancel-of 2) 1100))]
    (is (held-back? pressed 2))
    (is (held-back? (cancel-guard/forget-press pressed (cancel-of 1)) 2))
    (is (not (held-back? (cancel-guard/forget-press pressed (cancel-of 2)) 2)))))
