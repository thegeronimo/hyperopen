(ns hyperopen.funding.infrastructure.route-clients-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [hyperopen.funding.infrastructure.route-clients :as route-clients]
            [hyperopen.test-support.async :as async-support]))

(def ^:private sample-count 60)

(def ^:private lifi-request
  {:from-address "0xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
   :amount-units (js/BigInt "42")
   :to-token-address "0xBBBB"
   :from-chain-id 1
   :to-chain-id 42161
   :from-token-address "0xCCCC"
   :integrator nil})

(def ^:private across-request
  {:base-url "https://across.example/approval"
   :from-address "0xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
   :amount-units (js/BigInt "9000")
   :input-token-address "0xCCCC"
   :origin-chain-id 1
   :output-token-address "0xBBBB"
   :destination-chain-id 42161})

(def ^:private providers
  [{:fetch route-clients/fetch-lifi-quote!
    :request lifi-request
    :failure-prefix "LiFi quote request failed"}
   {:fetch route-clients/fetch-across-approval!
    :request across-request
    :failure-prefix "Across approval request failed"}])

(def ^:private scalar-gen
  (gen/one-of [gen/small-integer gen/string-alphanumeric gen/boolean]))

(def ^:private payload-gen
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/map gen/keyword inner {:max-elements 4})
                  (gen/vector inner 0 4)]))
   scalar-gen))

(def ^:private payload-map-gen
  (gen/map gen/keyword payload-gen {:min-elements 1 :max-elements 5}))

(def ^:private error-body-gen
  (gen/one-of [(gen/return nil) gen/string-alphanumeric]))

(def ^:private status-gen
  (gen/choose 400 599))

(defn- run-case!
  [fetch-fn request response]
  (let [original-fetch (.-fetch js/globalThis)]
    (set! (.-fetch js/globalThis)
          (fn [_url _init] (js/Promise.resolve response)))
    (let [promise (try
                    (fetch-fn request)
                    (finally
                      (set! (.-fetch js/globalThis) original-fetch)))]
      (-> promise
          (.then (fn [value] {:resolved value}))
          (.catch (fn [err] {:rejected (some-> err .-message)}))))))

(defn- run-cases!
  [cases check]
  (reduce (fn [acc case*]
            (.then acc
                   (fn [failures]
                     (-> (run-case! (:fetch case*) (:request case*) (:response case*))
                         (.then (fn [outcome]
                                  (if (check case* outcome)
                                    failures
                                    (conj failures {:case (dissoc case* :fetch :response)
                                                    :outcome outcome}))))))))
          (js/Promise.resolve [])
          cases))

(defn- ok-response
  [payload]
  #js {:ok true
       :status 200
       :json (fn [] (js/Promise.resolve (clj->js payload)))})

(defn- error-response
  [status text]
  #js {:ok false
       :status status
       :text (fn [] (js/Promise.resolve text))})

(defn- finish-with-failures!
  [done promise]
  (-> promise
      (.then (fn [failures]
               (is (empty? failures) (pr-str (first failures)))
               (done)))
      (.catch (async-support/unexpected-error done))))

(deftest successful-fetch-resolves-to-the-keywordized-payload-property-test
  (async done
    (let [payloads (gen/sample payload-map-gen sample-count)
          cases (for [payload payloads
                      provider providers]
                  (assoc provider
                         :payload payload
                         :response (ok-response payload)))]
      (finish-with-failures!
       done
       (run-cases! cases (fn [case* outcome]
                           (= {:resolved (:payload case*)} outcome)))))))

(deftest failed-fetch-rejects-with-provider-status-and-body-property-test
  (async done
    (let [bodies (gen/sample (gen/tuple status-gen error-body-gen) sample-count)
          cases (for [[status text] bodies
                      provider providers]
                  (assoc provider
                         :status status
                         :text text
                         :response (error-response status text)))]
      (finish-with-failures!
       done
       (run-cases! cases
                   (fn [{:keys [failure-prefix status text]} {:keys [rejected]}]
                     (and (string? rejected)
                          (= (str failure-prefix " (" status "): " (or text "Unknown response"))
                             rejected)
                          (str/includes? rejected (str status)))))))))
