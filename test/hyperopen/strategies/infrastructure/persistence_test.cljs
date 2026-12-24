(ns hyperopen.strategies.infrastructure.persistence-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.platform.indexed-db :as idb]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.strategies.infrastructure.persistence :as persistence]
            [hyperopen.strategies.simulator :as sim]))

(defn- failure
  "Promise of the text `promise` was refused with, or nil."
  [promise]
  (.then promise (fn [_] nil) (fn [e] (.-message e))))

(defn- aborted!
  ([_ _] (aborted! nil nil nil))
  ([_ _ _] (js/Promise.reject (js/Error. "The read was aborted."))))

(def ^:private resized (assoc sim/sleeve :allocated-usd 7000))
(def ^:private change (settings/changes {sim/sleeve-id sim/sleeve} {sim/sleeve-id resized}))

(deftest a-change-is-written-onto-what-is-stored-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (persistence/persist-changes! {:sleeves {sim/sleeve-id (assoc sim/sleeve :armed? false)}} @(:now s))
                (.then (fn [_] (persistence/persist-changes! change @(:now s))))
                (.then (fn [_] (persistence/load-sleeve! sim/sleeve-id)))
                (.then (fn [stored] (is (= (assoc resized :armed? false) stored)))))))
        (.finally done))))

(deftest a-read-that-failed-is-not-taken-for-a-removal-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (let [read! idb/get-json!]
              (-> (sim/seed! s sim/sleeve)
                  (.then (fn [_]
                           (set! idb/get-json! aborted!)
                           (failure (persistence/persist-changes! change @(:now s)))))
                  (.then (fn [text] (is (= "The read was aborted." text))))
                  (.then (fn [_] (persistence/load-sleeve! sim/sleeve-id)))
                  (.then (fn [stored] (is (nil? stored) "what cannot be read allows no entry")))
                  (.then (fn [_]
                           (set! idb/get-json! read!)
                           (persistence/load-sleeve! sim/sleeve-id)))
                  (.then (fn [stored] (is (= sim/sleeve stored) "nothing was written")))
                  (.finally (fn [] (set! idb/get-json! read!)))))))
        (.finally done))))
