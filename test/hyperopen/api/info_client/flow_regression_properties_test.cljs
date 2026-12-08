(ns hyperopen.api.info-client.flow-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [hyperopen.api.info-client :as info-client]
            [hyperopen.api.info-client.runtime :as runtime]
            [hyperopen.test-support.info-client :as info-support]))

(def ^:private retryable-failures
  #{429 500 502 503 504 :network})

(def ^:private retry-case-gen
  (gen/hash-map :max-retries (gen/choose 0 6)
                :failure (gen/elements [429 500 502 503 504 :network 400 404])
                :failures-before-success (gen/one-of [(gen/return nil)
                                                      (gen/choose 0 8)])))

(defn- expected-retry-outcome
  [{:keys [max-retries failure failures-before-success]}]
  (cond
    (= 0 failures-before-success)
    {:outcome :resolved :fetches 1}

    (not (contains? retryable-failures failure))
    {:outcome :rejected :fetches 1}

    (and (some? failures-before-success)
         (<= failures-before-success max-retries))
    {:outcome :resolved :fetches (inc failures-before-success)}

    :else
    {:outcome :rejected :fetches (inc max-retries)}))

(defn- failing-response
  [failure]
  (if (= :network failure)
    (js/Promise.reject (js/Error. "network down"))
    (js/Promise.resolve (info-support/fake-http-response failure {:error "failed"}))))

(defn- observe-retry-outcome!
  [{:keys [max-retries failure failures-before-success]}]
  (let [fetch-calls (atom 0)
        client (info-client/make-info-client
                {:config {:max-retries max-retries
                          :request-timeout-ms nil}
                 :fetch-fn (fn [_ _]
                             (let [call (swap! fetch-calls inc)]
                               (if (and (some? failures-before-success)
                                        (> call failures-before-success))
                                 (js/Promise.resolve (info-support/fake-http-response 200 {:ok true}))
                                 (failing-response failure))))
                 :sleep-ms-fn (fn [_] (js/Promise.resolve nil))
                 :log-fn (fn [& _] nil)})]
    (-> ((:request-info! client) {"type" "meta"} {})
        (.then (fn [_] {:outcome :resolved :fetches @fetch-calls})
               (fn [_] {:outcome :rejected :fetches @fetch-calls})))))

(defn- check-cases-sequentially!
  [cases check-case!]
  (reduce (fn [chain case*]
            (.then chain
                   (fn [failures]
                     (-> (check-case! case*)
                         (.then (fn [failure]
                                  (cond-> failures
                                    (some? failure) (conj failure))))))))
          (js/Promise.resolve [])
          cases))

(defn- retry-case-failure!
  [case*]
  (-> (observe-retry-outcome! case*)
      (.then (fn [observed]
               (let [expected (expected-retry-outcome case*)]
                 (when-not (= expected observed)
                   {:case case* :expected expected :observed observed}))))))

(deftest info-request-fetches-at-most-max-retries-plus-one-times-property-test
  (async done
    (let [cases (gen/generate (gen/vector retry-case-gen 150) 30)]
      (-> (check-cases-sequentially! cases retry-case-failure!)
          (.then (fn [failures]
                   (is (nil? (first failures)) (str (count failures) " failing cases"))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))

(def ^:private failing-task-gen
  (gen/hash-map :failure-mode (gen/elements [:rejects :throws])
                :message gen/string-alphanumeric))

(defn- failing-request-fn
  [{:keys [failure-mode message]}]
  (let [err (js/Error. message)]
    {:err err
     :request-fn (case failure-mode
                   :rejects (fn [] (js/Promise.reject err))
                   :throws (fn [] (throw err)))}))

(defn- settle-as-outcome
  [value]
  (-> (js/Promise.resolve value)
      (.then (fn [_] :fulfilled)
             (fn [_] :rejected))))

(defn- failing-task-failure!
  [case*]
  (let [{:keys [err request-fn]} (failing-request-fn case*)
        rejections (atom [])
        completions (atom 0)
        task {:request-fn request-fn
              :resolve (fn [_] nil)
              :reject (fn [e] (swap! rejections conj e))}
        started (runtime/start-request-task! (fn [_] (swap! completions inc)) task)]
    (-> (settle-as-outcome started)
        (.then (fn [outcome]
                 (let [observed {:internal-chain outcome
                                 :rejections (count @rejections)
                                 :rejected-with-original? (identical? err (first @rejections))
                                 :completions @completions}
                       expected {:internal-chain :fulfilled
                                 :rejections 1
                                 :rejected-with-original? true
                                 :completions 1}]
                   (when-not (= expected observed)
                     {:case case* :expected expected :observed observed})))))))

(deftest failed-queue-task-hands-its-error-only-to-the-caller-property-test
  (async done
    (let [cases (gen/generate (gen/vector failing-task-gen 100) 30)]
      (-> (check-cases-sequentially! cases failing-task-failure!)
          (.then (fn [failures]
                   (is (nil? (first failures)) (str (count failures) " failing cases"))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected error: " err))
                    (done)))))))
