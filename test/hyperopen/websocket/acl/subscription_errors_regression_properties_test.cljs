(ns hyperopen.websocket.acl.subscription-errors-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.websocket.acl.subscription-errors :as acl-errors]
            [hyperopen.websocket.application.runtime :as runtime]
            [hyperopen.websocket.application.runtime-reducer :as reducer]
            [hyperopen.websocket.client :as ws-client]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.health :as health]
            [hyperopen.websocket.subscription-errors :as subscription-errors]
            [hyperopen.websocket.user-runtime.handlers :as handlers]
            [hyperopen.websocket.user-runtime.subscriptions :as user-subscriptions]))

(def ^:private rejected-prefixes
  ["Error parsing JSON into valid websocket request" "Invalid subscription"])

(def ^:private benign-prefixes
  ["Already subscribed" "Already unsubscribed"])

(def ^:private address-gen
  (gen/fmap #(apply str "0x" %)
            (gen/vector (gen/elements (seq "0123456789abcdef")) 40)))

(def ^:private subscription-gen
  (gen/let [topic (gen/elements ["webData2" "clearinghouseState" "openOrders" "userFills" "l2Book"])
            user address-gen
            dex (gen/elements [::absent "" "xyz" "ALL_DEXS"])]
    (cond-> {:type topic :user user}
      (not= ::absent dex) (assoc :dex dex))))

(def ^:private method-gen
  (gen/elements [::absent "subscribe" "Subscribe" "SUBSCRIBE" "unsubscribe" "Unsubscribe" "UNSUBSCRIBE"]))

(def ^:private echo-shape-gen
  (gen/elements [:full-request :bare-subscription]))

(def ^:private prefix-gen
  (gen/one-of [(gen/elements rejected-prefixes)
               (gen/elements benign-prefixes)
               (gen/elements ["Unexpected server error" "Rate limited" ""])]))

(defn- echo-text
  [prefix shape method subscription]
  (let [body (case shape
               :bare-subscription subscription
               :full-request (cond-> {:subscription subscription}
                               (not= ::absent method) (assoc :method method)))]
    (str prefix ": " (js/JSON.stringify (clj->js body)))))

(defn- subscribe-method?
  [shape method]
  (or (= shape :bare-subscription)
      (= ::absent method)
      (= "subscribe" (str/lower-case method))))

(defn- expected-kind
  [prefix shape method]
  (cond
    (some #(= prefix %) benign-prefixes) :benign
    (and (some #(= prefix %) rejected-prefixes)
         (subscribe-method? shape method)) :rejected
    :else :unknown))

(deftest classify-error-text-rejects-only-subscribe-echoes-under-schema-prefixes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [prefix prefix-gen
                               shape echo-shape-gen
                               method method-gen
                               subscription subscription-gen]
                  (let [{:keys [kind] :as classified}
                        (acl-errors/classify-error-text (echo-text prefix shape method subscription))
                        expected (expected-kind prefix shape method)]
                    (and (= expected kind)
                         (or (not= :rejected kind)
                             (= subscription (:subscription classified)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest error-frame-handler-publishes-rejection-only-for-rejected-subscribe-echoes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [channel (gen/elements ["error" "error" "subscriptionResponse" "l2Book"])
                               prefix prefix-gen
                               shape echo-shape-gen
                               method method-gen
                               subscription subscription-gen
                               now-ms gen/nat]
                  (let [published (atom [])
                        handle! (subscription-errors/create-error-handler
                                 {:publish-control! #(swap! published conj %)
                                  :now-ms-fn (constantly now-ms)
                                  :log-fn (fn [& _] nil)})]
                    (handle! {:channel channel
                              :data (echo-text prefix shape method subscription)})
                    (if (and (= "error" channel)
                             (= :rejected (expected-kind prefix shape method)))
                      (= [{:msg/type :evt/subscription-rejected
                           :ts now-ms
                           :subscription subscription}]
                         @published)
                      (empty? @published)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unrecoverable-echo-gen
  (gen/elements [""
                 ": no echo attached"
                 ": {broken"
                 ": {\"method\":\"subscribe\"}"
                 ": {\"method\":\"subscribe\",\"subscription\":\"webData2\"}"
                 ": {\"method\":\"subscribe\",\"subscription\":null}"
                 ": {\"type\":7}"]))

(deftest schema-errors-without-recoverable-subscription-echo-never-reject-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [prefix prefix-gen
                               tail unrecoverable-echo-gen
                               now-ms gen/nat]
                  (let [text (str prefix tail)
                        published (atom [])
                        handle! (subscription-errors/create-error-handler
                                 {:publish-control! #(swap! published conj %)
                                  :now-ms-fn (constantly now-ms)
                                  :log-fn (fn [& _] nil)})]
                    (handle! {:channel "error" :data text})
                    (and (= {:kind (if (some #(= prefix %) benign-prefixes) :benign :unknown)
                             :subscription nil}
                            (acl-errors/classify-error-text text))
                         (empty? @published)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private optional-ms-gen
  (gen/one-of [(gen/return nil) (gen/choose 0 100000)]))

(deftest derive-stream-status-is-rejected-exactly-when-unsubscribed-with-rejection-stamp-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [now-ms (gen/choose 0 200000)
                               subscribed? gen/boolean
                               rejected-at-ms optional-ms-gen
                               subscribed-at-ms optional-ms-gen
                               first-payload-at-ms optional-ms-gen
                               last-payload-at-ms optional-ms-gen
                               stale-threshold-ms optional-ms-gen]
                  (let [status (health/derive-stream-status
                                now-ms
                                {:subscribed? subscribed?
                                 :rejected-at-ms rejected-at-ms
                                 :subscribed-at-ms subscribed-at-ms
                                 :first-payload-at-ms first-payload-at-ms
                                 :last-payload-at-ms last-payload-at-ms
                                 :stale-threshold-ms stale-threshold-ms})]
                    (and (= (= :rejected status)
                            (and (not subscribed?) (number? rejected-at-ms)))
                         (or subscribed?
                             (some? rejected-at-ms)
                             (= :idle status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private severity-order
  [:idle :n-a :live :delayed :rejected :reconnecting :offline])

(def ^:private severity
  (zipmap severity-order (range)))

(deftest worst-status-ranks-rejected-above-delayed-and-below-reconnecting-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [statuses (gen/vector (gen/elements severity-order) 1 8)]
                  (let [folded (reduce health/worst-status statuses)
                        expected (apply max-key severity (reverse statuses))]
                    (and (= expected folded)
                         (= (health/worst-status (first statuses) (last statuses))
                            (health/worst-status (last statuses) (first statuses)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dex-field-gen
  (gen/elements [::absent nil "" "   " "xyz" " xyz " "vault"]))

(deftest clearinghouse-descriptor-candidates-keep-base-dex-as-empty-string-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [user address-gen
                               dex dex-field-gen
                               nest? gen/boolean]
                  (let [fields (cond-> {:user user}
                                 (not= ::absent dex) (assoc :dex dex))
                        payload (if nest? {:data fields} fields)
                        candidates (health/descriptor-candidates {:topic "clearinghouseState"
                                                                  :payload payload})
                        expected-dex (when (not= ::absent dex)
                                       (let [trimmed (some-> dex str/trim)]
                                         (if (str/blank? trimmed) "" trimmed)))]
                    (if (= ::absent dex)
                      (= [] candidates)
                      (= [{:type "clearinghouseState" :user user :dex expected-dex}]
                         candidates)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private reducer-config
  {:stale-threshold-ms {"l2Book" 5000 "trades" 10000}
   :market-coalesce-window-ms 5})

(defn- reducer-step
  [state msg]
  (:state (reducer/step {:calculate-retry-delay-ms (fn [_ _ _ _] 500)} state msg)))

(defn- connected-runtime-state
  []
  (-> (reducer/initial-runtime-state reducer-config)
      (assoc :status :connected :active-socket-id 1 :online? true)
      (assoc-in [:transport :connected-at-ms] 10)))

(defn- apply-op
  [state [op ts subscription]]
  (case op
    :subscribe (reducer-step state (model/make-runtime-msg :cmd/send-message ts
                                                           {:data {:method "subscribe"
                                                                   :subscription subscription}}))
    :unsubscribe (reducer-step state (model/make-runtime-msg :cmd/send-message ts
                                                             {:data {:method "unsubscribe"
                                                                     :subscription subscription}}))
    :reject (reducer-step state (model/make-runtime-msg :evt/subscription-rejected ts
                                                        {:subscription subscription}))))

(defn- model-op
  [model [op ts _]]
  (case op
    :subscribe (assoc model :tracked? true :subscribed? true :rejected-at nil :desired? true)
    :unsubscribe (assoc model :tracked? true :subscribed? false :rejected-at nil :desired? false)
    :reject (if (:tracked? model)
              (assoc model :subscribed? false :rejected-at ts)
              model)))

(deftest subscription-rejection-downgrades-health-and-resubscribe-clears-it-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [subscription subscription-gen
                               ops (gen/vector (gen/elements [:subscribe :unsubscribe :reject :reject]) 1 10)]
                  (let [stamped (map-indexed (fn [idx op] [op (+ 100 (* 10 idx)) subscription]) ops)
                        sub-key (model/subscription-key subscription)
                        final (reduce apply-op (connected-runtime-state) stamped)
                        expected (reduce model-op {:tracked? false :desired? false} stamped)
                        stream (get-in final [:streams sub-key])]
                    (and (= (:desired? expected)
                            (contains? (:desired-subscriptions final) sub-key))
                         (if (:tracked? expected)
                           (and (= (:subscribed? expected) (boolean (:subscribed? stream)))
                                (= (:rejected-at expected) (:rejected-at-ms stream))
                                (= (some? (:rejected-at expected))
                                   (= :rejected (health/derive-stream-status 100000 stream))))
                           (nil? stream))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private bystander-l2-subscription
  {:type "l2Book" :coin "BYSTANDER"})

(defn- subscribed-runtime-state
  [subscription bystander? seeded-status]
  (let [sub-key (model/subscription-key subscription)]
    (-> (cond-> (apply-op (connected-runtime-state) [:subscribe 100 subscription])
          bystander? (apply-op [:subscribe 110 bystander-l2-subscription]))
        (assoc-in [:streams sub-key :status] seeded-status))))

(deftest subscription-rejection-marks-stream-rejected-stops-expecting-its-traffic-and-refreshes-health-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [subscription subscription-gen
                               bystander? gen/boolean
                               seeded-status (gen/elements [:idle :live :delayed])
                               pending-count (gen/choose 0 3)
                               reject-delay-ms (gen/choose 1 900)]
                  (let [sub-key (model/subscription-key subscription)
                        bystander-key (model/subscription-key bystander-l2-subscription)
                        reject-ts (+ 110 reject-delay-ms)
                        before (-> (subscribed-runtime-state subscription bystander? seeded-status)
                                   (update-in [:streams sub-key] assoc
                                              :status-pending-status :delayed
                                              :status-pending-count pending-count))
                        after (apply-op before [:reject reject-ts subscription])
                        stream (get-in after [:streams sub-key])]
                    (and (= (or bystander? (= "l2Book" (:type subscription)))
                            (get-in before [:transport :expected-traffic?]))
                         (= bystander? (get-in after [:transport :expected-traffic?]))
                         (= :rejected (:status stream))
                         (nil? (:status-pending-status stream))
                         (= 0 (:status-pending-count stream))
                         (= reject-ts (:health-projection-last-refresh-at-ms after))
                         (= bystander? (true? (get-in after [:streams bystander-key :subscribed?])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest published-subscription-rejection-reaches-reducer-through-runtime-intake-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [subscription subscription-gen
                               prefix (gen/elements rejected-prefixes)
                               shape echo-shape-gen
                               now-ms (gen/choose 200 100000)]
                  (let [dispatched (atom [])
                        fake-runtime {:clock nil
                                      :dispatch! #(swap! dispatched conj %)}
                        handle! (subscription-errors/create-error-handler
                                 {:publish-control! #(runtime/publish-command! fake-runtime %)
                                  :now-ms-fn (constantly now-ms)
                                  :log-fn (fn [& _] nil)})
                        sub-key (model/subscription-key subscription)
                        subscribed (apply-op (connected-runtime-state) [:subscribe 100 subscription])]
                    (handle! {:channel "error"
                              :data (echo-text prefix shape "subscribe" subscription)})
                    (let [after (reduce reducer-step subscribed @dispatched)
                          stream (get-in after [:streams sub-key])]
                      (and (= [:evt/subscription-rejected] (mapv :msg/type @dispatched))
                           (true? (get-in subscribed [:streams sub-key :subscribed?]))
                           (false? (:subscribed? stream))
                           (= now-ms (:rejected-at-ms stream)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest clearinghouse-handler-routes-blank-dex-frames-to-base-book-property-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        result (tc/quick-check
                200
                (prop/for-all [dex dex-field-gen
                               nested? gen/boolean
                               account-value (gen/choose 0 1000000)]
                  (let [book {:marginSummary {:accountValue (str account-value)}}
                        data (cond-> {:user address}
                               (not= ::absent dex) (assoc :dex dex)
                               nested? (assoc :clearinghouseState book))
                        initial {:wallet {:address address}
                                 :webdata2 {:clearinghouseState nil :marker :kept}
                                 :perp-dex-clearinghouse {}}
                        store (atom initial)
                        named-dex (some-> (when (string? dex) dex) str/trim not-empty)]
                    ((handlers/clearinghouse-state-handler store)
                     {:channel "clearinghouseState" :data data})
                    (cond
                      named-dex
                      (and (= (if nested? book data)
                              (get-in @store [:perp-dex-clearinghouse named-dex]))
                           (nil? (get-in @store [:webdata2 :clearinghouseState])))

                      (and (not= ::absent dex) nested?)
                      (and (= book (get-in @store [:webdata2 :clearinghouseState]))
                           (= :kept (get-in @store [:webdata2 :marker]))
                           (empty? (:perp-dex-clearinghouse @store)))

                      :else
                      (= initial @store)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- runtime-view-with-streams
  [streams]
  {:active-socket-id nil
   :connection {:status :disconnected}
   :stream {:streams streams
            :metrics {}
            :tier-depth {:market 0 :lossless 0}
            :market-coalesce {:pending {}}
            :transport {:state :disconnected}}})

(defn- clearinghouse-stream-entry
  [address dex]
  [["clearinghouseState" nil address dex nil]
   {:topic "clearinghouseState"
    :subscribed? true
    :descriptor {:type "clearinghouseState" :user address :dex dex}}])

(deftest clearinghouse-subscription-sync-always-targets-base-dex-property-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        dex-pool ["dex-a" "dex-b" "xyz"]
        result (tc/quick-check
                150
                (prop/for-all [dex-names (gen/vector (gen/elements (into dex-pool ["" "  " nil])) 0 5)
                               existing (gen/set (gen/elements (into dex-pool [""])))]
                  (let [outbound (atom [])
                        desired (into #{""}
                                      (keep #(some-> % str/trim not-empty))
                                      dex-names)
                        sent-dexes (fn [method]
                                     (->> @outbound
                                          (filter #(= method (:method %)))
                                          (map (comp :dex :subscription))
                                          set))]
                    (reset! ws-client/runtime-view
                            (runtime-view-with-streams
                             (into {} (map #(clearinghouse-stream-entry address %)) existing)))
                    (with-redefs [ws-client/send-message! (fn [payload]
                                                            (swap! outbound conj payload)
                                                            true)]
                      (user-subscriptions/sync-perp-dex-clearinghouse-subscriptions! address dex-names))
                    (reset! ws-client/runtime-view (runtime-view-with-streams {}))
                    (and (= (set (remove existing desired)) (sent-dexes "subscribe"))
                         (= (set (remove desired existing)) (sent-dexes "unsubscribe"))
                         (every? #(= {:type "clearinghouseState" :user address}
                                     (dissoc (:subscription %) :dex))
                                 @outbound)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
