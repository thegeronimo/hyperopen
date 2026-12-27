(ns hyperopen.startup.collaborators.borrow-lend-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.startup.collaborators.borrow-lend :as borrow-lend]))

(def ^:private address
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(defn- fetch!
  "Fetches lending with the two requests settled by `reserves` and `user-state`.
   Resolves to the outcome and what the store held at that moment."
  [reserves user-state]
  (let [store (atom {:wallet {:address address}})
        outcome (fn [kind] (fn [value] {kind value :borrow-lend (:borrow-lend @store)}))]
    (.then (borrow-lend/fetch-borrow-lend-state!
            {:request-borrow-lend-reserve-states! (fn [_opts] (js/Promise. reserves))
             :request-borrow-lend-user-state! (fn [_address _opts] (js/Promise. user-state))}
            store address {})
           (outcome :done)
           (outcome :failed))))

(defn- answer
  [value]
  (fn [resolve _reject] (resolve value)))

(defn- later
  [f]
  (fn [resolve reject]
    (js/setTimeout #(f resolve reject) 5)))

(defn- fail
  [message]
  (fn [_resolve reject] (reject (js/Error. message))))

(deftest a-failed-lending-request-is-reported-once-both-are-done-test
  (async done
    (-> (js/Promise.all
         #js [(fetch! (fail "no reserves") (later (answer {:positions []})))
              (fetch! (later (answer [])) (fail "no positions"))
              (fetch! (answer []) (answer {:positions []}))])
        (.then (fn [[no-reserves no-positions loaded]]
                 (is (= "no reserves" (.-message (:failed no-reserves))))
                 (is (= address (get-in no-reserves [:borrow-lend :user-address]))
                     "the positions that arrived afterwards are kept")
                 (is (= "no positions" (.-message (:failed no-positions))))
                 (is (= [] (get-in no-positions [:borrow-lend :reserves])))
                 (is (contains? loaded :done))
                 (is (= {:reserves false :user-state false}
                        (get-in loaded [:borrow-lend :loading])))))
        (.catch (fn [error] (is (nil? error))))
        (.finally done))))
