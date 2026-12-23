(ns hyperopen.websocket.application.market-coalescing-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.runtime.validation :as validation]
            [hyperopen.schema.contracts]
            [hyperopen.websocket.acl.hyperliquid :as acl]
            [hyperopen.websocket.application.runtime-reducer :as reducer]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.domain.policy :as policy]))

(defn- step
  [state msg]
  (reducer/step {:calculate-retry-delay-ms (constantly 500)} state msg))

(defn- receive
  "The runtime message for one raw websocket frame."
  [topic data at-ms]
  (let [{:keys [ok error]} (acl/parse-raw-envelope
                            {:raw (js/JSON.stringify (clj->js {:channel topic :data data}))
                             :socket-id 1
                             :now-ms (constantly at-ms)
                             :topic->tier #(policy/topic->tier %)})]
    (when error (throw error))
    (model/make-runtime-msg :evt/decoded-envelope
                            at-ms
                            {:recv-at-ms at-ms
                             :envelope ok})))

(defn- flush-now
  [at-ms]
  (model/make-runtime-msg :evt/timer-market-flush-fired at-ms))

(defn- dispatched
  "Envelopes as the topic handlers get them while `msgs` run, in order."
  [msgs]
  (:envelopes
   (reduce (fn [{:keys [state envelopes]} msg]
             (let [result (step state msg)]
               {:state (:state result)
                :envelopes (into envelopes
                                 (comp (filter #(= :fx/router-dispatch-envelope (:fx/type %)))
                                       (map :envelope)
                                       (map acl/hydrate-envelope))
                                 (:effects result))}))
           {:state (reducer/initial-runtime-state {:market-coalesce-window-ms 16})
            :envelopes []}
           msgs)))

(def ^:private builds
  "Only the development build checks, and so parses, every message on arrival."
  {"development" true
   "released" false})

(deftest two-trades-messages-before-one-flush-both-reach-the-handler-test
  (doseq [[build validation?] builds]
    (with-redefs [validation/validation-enabled? (constantly validation?)]
      (testing build
        (let [envelopes (dispatched [(receive "trades" [{:coin "BTC" :tid 1} {:coin "BTC" :tid 2}] 100)
                                     (receive "trades" [{:coin "ETH" :tid 3}] 101)
                                     (receive "trades" [{:coin "BTC" :tid 4}] 102)
                                     (flush-now 116)])
              by-coin (group-by #(get-in % [:payload :data 0 :coin]) envelopes)]
          (is (= {"BTC" 1 "ETH" 1} (update-vals by-coin count))
              "one handler call per market")
          (is (= [1 2 4] (map :tid (get-in (first (get by-coin "BTC")) [:payload :data])))
              "oldest first, as the exchange sends them")
          (is (= 102 (:ts (first (get by-coin "BTC"))))))))))

(deftest prices-and-books-still-show-only-the-latest-message-test
  (doseq [[build validation?] builds
          topic ["activeAssetCtx" "l2Book" "bbo"]]
    (with-redefs [validation/validation-enabled? (constantly validation?)]
      (testing (str build " " topic)
        (let [envelopes (dispatched [(receive topic {:coin "BTC" :n 1} 100)
                                     (receive topic {:coin "BTC" :n 2} 101)
                                     (flush-now 116)])]
          (is (= [{:coin "BTC" :n 2}] (map #(get-in % [:payload :data]) envelopes))))))))

(def ^:private trades-event-gen
  (gen/frequency
   [[4 (gen/tuple (gen/return :trades)
                  (gen/elements ["BTC" "ETH" "@107"])
                  (gen/choose 1 4))]
    [1 (gen/return [:flush])]]))

(deftest every-trade-reaches-the-handler-once-and-in-order-property-test
  (doseq [[build validation?] builds]
    (with-redefs [validation/validation-enabled? (constantly validation?)]
      (let [result (tc/quick-check
                    100
                    (prop/for-all [events (gen/vector trades-event-gen 0 30)]
                      (let [events* (map-indexed vector (conj events [:flush]))
                            batch (fn [idx coin n]
                                    (mapv (fn [k] {:coin coin :tid (+ (* 10 idx) k)}) (range n)))
                            msgs (mapv (fn [[idx [kind coin n]]]
                                         (if (= :flush kind)
                                           (flush-now (+ 1000 idx))
                                           (receive "trades" (batch idx coin n) (+ 1000 idx))))
                                       events*)
                            sent (mapcat (fn [[idx [kind coin n]]]
                                           (when (= :trades kind) (batch idx coin n)))
                                         events*)
                            received (mapcat #(get-in % [:payload :data]) (dispatched msgs))]
                        (= (group-by :coin sent)
                           (group-by :coin received)))))]
        (testing (str build " " (pr-str (:shrunk result)))
          (is (true? (:pass? result))))))))
