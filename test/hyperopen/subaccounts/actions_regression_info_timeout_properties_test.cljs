(ns hyperopen.subaccounts.actions-regression-info-timeout-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.info-client.runtime :as runtime]
            [hyperopen.platform :as platform]))

(def ^:private default-timeout-ms 15000)

(def ^:private default-max-retries 4)

(def ^:private client-config-gen
  (gen/let [pass-config? gen/boolean
            max-retries (gen/one-of [(gen/return nil) (gen/choose 0 3)])
            timeout-ms (gen/one-of [(gen/return nil) (gen/choose 1 600000)])
            inject-timers? gen/boolean]
    (let [config (cond-> {}
                   (some? max-retries) (assoc :max-retries max-retries)
                   (some? timeout-ms) (assoc :request-timeout-ms timeout-ms))]
      {:config (when (or pass-config? (seq config)) config)
       :inject-timers? inject-timers?
       :expected-ms (or timeout-ms default-timeout-ms)
       :expected-attempts (inc (or max-retries default-max-retries))})))

(def ^:private request-type-gen
  (gen/elements ["subAccounts" "clearinghouseState" "spotClearinghouseState" "userRole" "meta"]))

(defn- immediately-expiring-timer-fn
  [scheduled-ms]
  (fn [callback ms]
    (swap! scheduled-ms conj ms)
    (.then (js/Promise.resolve nil) (fn [_] (callback)))
    (count @scheduled-ms)))

(defn- recording-abort-controller
  []
  (let [signal #js {:aborted false}]
    #js {:signal signal
         :abort (fn [] (aset signal "aborted" true))}))

(defn- stalled-client-deps
  [config fetch-signals]
  (cond-> {:fetch-fn (fn [_url init]
                       (swap! fetch-signals conj (aget init "signal"))
                       (js/Promise. (fn [_resolve _reject] nil)))
           :now-ms-fn (fn [] 0)
           :sleep-ms-fn (fn [_] (js/Promise.resolve nil))
           :log-fn (fn [& _] nil)}
    (some? config) (assoc :config config)))

(defn- stalled-client
  [{:keys [config inject-timers?]}]
  (let [scheduled-ms (atom [])
        fetch-signals (atom [])
        timer-fn (immediately-expiring-timer-fn scheduled-ms)
        deps (stalled-client-deps config fetch-signals)
        client (if inject-timers?
                 (runtime/make-info-client
                  (assoc deps
                         :set-timeout-fn timer-fn
                         :clear-timeout-fn (fn [_] nil)
                         :make-abort-controller recording-abort-controller))
                 (with-redefs [platform/set-timeout! timer-fn
                               platform/clear-timeout! (fn [_] nil)]
                   (runtime/make-info-client deps)))]
    {:client client
     :scheduled-ms scheduled-ms
     :fetch-signals fetch-signals}))

(defn- aborted-signal?
  [signal]
  (true? (some-> signal (aget "aborted"))))

(defn- stalled-request-times-out-at-configured-deadline
  [{:keys [expected-ms expected-attempts] :as client-config} request-type]
  (let [{:keys [client scheduled-ms fetch-signals]} (stalled-client client-config)]
    (-> ((:request-info! client) {"type" request-type} {:priority :high})
        (.then (fn [_] false)
               (fn [err]
                 (and (true? (aget err "timeout"))
                      (= (repeat expected-attempts expected-ms) @scheduled-ms)
                      (= expected-attempts (count @fetch-signals))
                      (every? aborted-signal? @fetch-signals)))))))

(defn- unsettled-after-macrotask
  []
  (js/Promise. (fn [resolve _] (js/setTimeout #(resolve :unsettled) 100))))

(defn- labelled-outcome
  [label check]
  (-> (js/Promise.race #js [check (unsettled-after-macrotask)])
      (.then (fn [outcome] [label outcome]))))

(deftest info-client-applies-its-request-deadline-to-every-stalled-fetch-property-test
  (async done
    (let [checks (atom [])
          result (tc/quick-check
                  120
                  (prop/for-all [client-config client-config-gen
                                 request-type request-type-gen]
                    (swap! checks conj
                           (labelled-outcome [client-config request-type]
                                             (stalled-request-times-out-at-configured-deadline
                                              client-config
                                              request-type)))
                    true))]
      (is (true? (:pass? result)) (pr-str (:shrunk result)))
      (-> (js/Promise.all (clj->js @checks))
          (.then (fn [outcomes]
                   (let [failures (remove (fn [[_ outcome]] (true? outcome)) (vec outcomes))]
                     (is (zero? (count failures))
                         (str "stalled requests that did not abort and reject at the configured deadline: "
                              (pr-str (take 3 failures)))))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected async error: " err))
                    (done)))))))
