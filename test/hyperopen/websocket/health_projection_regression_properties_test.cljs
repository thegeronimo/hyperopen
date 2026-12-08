(ns hyperopen.websocket.health-projection-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-policy :as surface-policy]
            [hyperopen.websocket.application.runtime-reducer :as reducer]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.health-projection :as health-projection]))

(def ^:private ms-per-second 1000)

(def ^:private status-gen
  (gen/elements [:live :n-a :idle :delayed :stale nil]))

(def ^:private group-gen
  (gen/hash-map :worst-status status-gen
                :gap-detected? gen/boolean))

(def ^:private base-health-gen
  (gen/hash-map
   :transport (gen/hash-map :state (gen/elements [:connected :connecting :reconnecting :disconnected])
                            :freshness (gen/elements [:live :delayed :offline nil]))
   :groups (gen/hash-map :orders_oms group-gen
                         :market_data group-gen
                         :account group-gen)
   :market-projection (gen/hash-map :latest-flush-event-seq gen/nat
                                    :flush-event-count gen/nat)))

(def ^:private second-offset-gen
  (gen/choose 0 (dec ms-per-second)))

(def ^:private second-advance-gen
  (gen/frequency [[3 (gen/return 0)]
                  [3 (gen/choose 1 3)]
                  [1 (gen/choose 4 100000)]]))

(def ^:private clock-pair-gen
  (gen/let [second-1 (gen/one-of [(gen/choose 0 10)
                                  (gen/large-integer* {:min 0 :max 10000000000})])
            advance second-advance-gen
            offset-1 second-offset-gen
            offset-2 second-offset-gen]
    {:same-second? (zero? advance)
     :t1 (+ (* second-1 ms-per-second) offset-1)
     :t2 (+ (* (+ second-1 advance) ms-per-second) offset-2)}))

(deftest websocket-health-fingerprint-changes-exactly-when-the-wall-clock-second-changes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [health base-health-gen
                               {:keys [same-second? t1 t2]} clock-pair-gen]
                  (let [fingerprint-1 (health-projection/websocket-health-fingerprint
                                       (assoc health :generated-at-ms t1))
                        fingerprint-2 (health-projection/websocket-health-fingerprint
                                       (assoc health :generated-at-ms t2))]
                    (= same-second? (= fingerprint-1 fingerprint-2)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest websocket-health-fingerprint-tolerates-non-numeric-clock-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [health base-health-gen
                               clock-a (gen/elements [nil "1000" :now {} []])
                               clock-b (gen/elements [nil "2500" :later])]
                  (= (health-projection/websocket-health-fingerprint
                      (assoc health :generated-at-ms clock-a))
                     (health-projection/websocket-health-fingerprint
                      (assoc health :generated-at-ms clock-b)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private reducer-config
  {:max-queue-size 3
   :watchdog-interval-ms 10000
   :health-tick-interval-ms 1000
   :transport-live-threshold-ms 10000
   :stale-visible-ms 45000
   :stale-hidden-ms 180000
   :market-coalesce-window-ms 5})

(defn- health-tick-fingerprint
  [state now-ms]
  (let [result (reducer/step {:calculate-retry-delay-ms (fn [_ _ _ _] 500)}
                             state
                             (model/make-runtime-msg :evt/timer-health-tick now-ms {:now-ms now-ms}))]
    [(:state result) (get-in result [:state :health-projection-fingerprint])]))

(deftest runtime-health-projection-fingerprint-advances-on-each-new-second-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [same-second? t1 t2]} clock-pair-gen]
                  (let [initial (reducer/initial-runtime-state reducer-config)
                        [state-1 fingerprint-1] (health-tick-fingerprint initial t1)
                        [_ fingerprint-2] (health-tick-fingerprint state-1 t2)]
                    (and (some? fingerprint-1)
                         (= same-second? (= fingerprint-1 fingerprint-2))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private user-addresses
  ["0x1111111111111111111111111111111111111111"
   "0x2222222222222222222222222222222222222222"
   "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd"
   "0x9999999999999999999999999999999999999999"])

(defn- stream-entry
  [topic user subscribed? status]
  [(model/subscription-key {:type topic :user user})
   {:topic topic
    :subscribed? subscribed?
    :status status
    :descriptor {:type topic :user user}}])

(def ^:private extra-stream-gen
  (gen/tuple (gen/elements user-addresses) gen/boolean status-gen))

(def ^:private gating-transport-gen
  (gen/frequency [[6 (gen/return [:connected :live])]
                  [1 (gen/tuple (gen/elements [:connected :connecting :disconnected])
                                (gen/elements [:live :delayed :offline]))]]))

(def ^:private gating-subscribed-gen
  (gen/frequency [[4 (gen/return true)]
                  [1 (gen/return false)]]))

(def ^:private gating-status-gen
  (gen/frequency [[3 (gen/return :n-a)]
                  [2 (gen/return :live)]
                  [2 status-gen]]))

(def ^:private gating-scenario-gen
  (gen/let [[transport-state transport-freshness] gating-transport-gen
            topic (gen/elements ["openOrders" "webData2" "userFills"])
            user-index (gen/choose 0 (dec (count user-addresses)))
            subscribed? gating-subscribed-gen
            status gating-status-gen
            query-upper-case? gen/boolean
            extras (gen/vector extra-stream-gen 0 3)]
    (let [user (nth user-addresses user-index)
          other-streams (->> extras
                             (remove (fn [[extra-user]] (= extra-user user)))
                             (map (fn [[extra-user extra-subscribed? extra-status]]
                                    (stream-entry topic extra-user extra-subscribed? extra-status))))
          streams (into {} (cons (stream-entry topic user subscribed? status) other-streams))
          query-user (if query-upper-case?
                       (str "0x" (str/upper-case (subs user 2)))
                       user)]
      {:health {:transport {:state transport-state :freshness transport-freshness}
                :streams streams}
       :topic topic
       :query-user query-user
       :transport-live? (and (= :connected transport-state) (= :live transport-freshness))
       :subscribed? subscribed?
       :status status})))

(defn- expected-usable?
  [{:keys [transport-live? subscribed? status]}]
  (boolean (and transport-live? subscribed? (#{:live :n-a} status))))

(defn- expected-live?
  [{:keys [transport-live? subscribed? status]}]
  (boolean (and transport-live? subscribed? (= :live status))))

(deftest topic-stream-usable-accepts-event-driven-n-a-streams-and-live-requires-heartbeat-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario gating-scenario-gen]
                  (let [{:keys [health topic query-user]} scenario
                        selector {:user query-user}
                        usable? (health-projection/topic-stream-usable? health topic selector)
                        live? (health-projection/topic-stream-live? health topic selector)]
                    (and (= (expected-usable? scenario) usable?)
                         (= (expected-live? scenario) live?)
                         (or (not live?) usable?)
                         (= usable? (boolean (health-projection/find-usable-topic-stream
                                              health
                                              {:topic topic :selector selector})))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest surface-policy-ws-first-gate-treats-n-a-account-streams-as-usable-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario gating-scenario-gen]
                  (let [{:keys [health topic query-user]} scenario
                        state {:websocket {:health health}}]
                    (= (expected-usable? scenario)
                       (boolean (surface-policy/topic-usable-for-address? state topic query-user))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
