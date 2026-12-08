(ns hyperopen.api.gateway.funding-hyperunit-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [hyperopen.api.endpoints.funding-hyperunit :as funding-hyperunit-endpoints]
            [hyperopen.api.gateway.funding-hyperunit :as gateway]
            [hyperopen.funding.infrastructure.hyperunit-client :as hyperunit-client]))

(def ^:private default-url
  funding-hyperunit-endpoints/default-mainnet-base-url)

(def ^:private url-pool
  ["/api/hyperunit/mainnet"
   default-url
   "https://mirror-a.example"
   "https://mirror-b.example"])

(def ^:private destination-address
  "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private operations
  {:estimate-fees
   {:path-marker "/v2/estimate-fees"
    :gateway-fn gateway/request-hyperunit-estimate-fees!
    :client-fn hyperunit-client/request-hyperunit-estimate-fees!
    :opts {}
    :ok-body (fn [n] (str "{\"bitcoin\":{\"bitcoin-depositFee\":" n "}}"))
    :extract #(get-in % [:by-chain "bitcoin" :deposit-fee])
    :expected identity}

   :withdrawal-queue
   {:path-marker "/withdrawal-queue"
    :gateway-fn gateway/request-hyperunit-withdrawal-queue!
    :client-fn hyperunit-client/request-hyperunit-withdrawal-queue!
    :opts {}
    :ok-body (fn [n] (str "{\"bitcoin\":{\"withdrawalQueueLength\":" n "}}"))
    :extract #(get-in % [:by-chain "bitcoin" :withdrawal-queue-length])
    :expected identity}

   :operations
   {:path-marker "/operations/"
    :gateway-fn gateway/request-hyperunit-operations!
    :client-fn hyperunit-client/request-hyperunit-operations!
    :opts {:address destination-address}
    :ok-body (fn [n] (str "{\"operations\":[{\"operationId\":\"op-" n "\"}]}"))
    :extract #(get-in % [:operations 0 :operation-id])
    :expected #(str "op-" %)}

   :generate-address
   {:path-marker "/gen/"
    :gateway-fn gateway/request-hyperunit-generate-address!
    :client-fn hyperunit-client/request-hyperunit-generate-address!
    :opts {:source-chain "bitcoin"
           :destination-chain "hyperliquid"
           :asset "btc"
           :destination-address destination-address}
    :ok-body (fn [n] (str "{\"address\":\"addr-" n "\"}"))
    :extract :address
    :expected #(str "addr-" %)}})

(def ^:private outcome-gen
  (gen/elements [:ok :http-404 :sync-throw :rejected]))

(def ^:private method-gen
  (gen/elements [nil "GET" "get" "HEAD" "head" "POST" "post"]))

(def ^:private gateway-case-gen
  (gen/let [op (gen/elements (vec (keys operations)))
            urls (gen/vector-distinct (gen/elements url-pool)
                                      {:min-elements 1 :max-elements 4})
            outcomes (gen/vector outcome-gen 4)
            repeat-first? gen/boolean
            method method-gen]
    (let [listed (cond-> urls repeat-first? (conj (first urls)))
          candidates (vec (distinct (conj (vec urls) default-url)))]
      {:op op
       :method method
       :listed listed
       :candidates candidates
       :outcome-by-url (zipmap url-pool outcomes)})))

(defn- url-index
  [url]
  (inc (.indexOf (to-array url-pool) url)))

(defn- ok-response
  [op url]
  #js {:ok true
       :status 200
       :text (fn []
               (js/Promise.resolve ((get-in operations [op :ok-body]) (url-index url))))})

(defn- failing-response
  []
  #js {:ok false
       :status 404
       :text (fn [] (js/Promise.resolve "{\"error\":\"Not found\"}"))})

(defn- fake-fetch
  [{:keys [op outcome-by-url]} attempted]
  (fn [url init]
    (let [marker (get-in operations [op :path-marker])
          base (subs url 0 (or (str/index-of url marker) (count url)))]
      (swap! attempted conj {:base base
                             :method (some-> init .-method)
                             :content-type (some-> init .-headers (aget "Content-Type"))})
      (case (get outcome-by-url base)
        :ok (js/Promise.resolve (ok-response op base))
        :http-404 (js/Promise.resolve (failing-response))
        :sync-throw (throw (js/Error. "network down"))
        :rejected (js/Promise.reject (js/Error. "refused"))
        (js/Promise.reject (js/Error. (str "unexpected url " url)))))))

(defn- expected-attempts
  [candidates outcome-by-url]
  (let [[before after] (split-with #(not= :ok (get outcome-by-url %)) candidates)]
    (if (seq after)
      (conj (vec before) (first after))
      (vec before))))

(defn- simple-method?
  [method]
  (contains? #{"GET" "HEAD"} (str/upper-case (or method "GET"))))

(defn- headers-match-method?
  [{:keys [method]} attempts]
  (every? (fn [{:keys [content-type]}]
            (if (simple-method? method)
              (nil? content-type)
              (= "application/json" content-type)))
          attempts))

(defn- settle
  [thunk]
  (-> (js/Promise.resolve nil)
      (.then (fn [_] (thunk)))
      (.then (fn [value] {:resolved value})
             (fn [err] {:rejected (str err)}))))

(defn- run-gateway-case
  [{:keys [op method listed candidates outcome-by-url] :as case*}]
  (let [attempted (atom [])
        {:keys [gateway-fn opts extract expected]} (get operations op)
        winner (first (filter #(= :ok (get outcome-by-url %)) candidates))
        opts* (cond-> (assoc opts :base-url (first listed) :base-urls listed)
                method (assoc :fetch-opts {:method method}))]
    (-> (settle #(gateway-fn {:fetch-fn (fake-fetch case* attempted)} opts*))
        (.then (fn [{:keys [resolved rejected]}]
                 {:case case*
                  :attempted @attempted
                  :rejected rejected
                  :ok? (and (= (expected-attempts candidates outcome-by-url)
                               (mapv :base @attempted))
                            (headers-match-method? case* @attempted)
                            (if winner
                              (and (nil? rejected)
                                   (= (expected (url-index winner)) (extract resolved)))
                              (some? rejected)))})))))

(defn- results-then
  [promise done]
  (-> promise
      (.then (fn [results]
               (let [failures (remove :ok? (js->clj results :keywordize-keys true))]
                 (is (empty? failures) (pr-str (first failures)))
                 (done))))
      (.catch (fn [err]
                (is false (str "Unexpected error: " err))
                (done)))))

(deftest hyperunit-gateway-base-url-fallback-stops-at-first-success-or-rejects-after-all-property-test
  (async done
    (results-then (js/Promise.all (clj->js (mapv run-gateway-case (gen/sample gateway-case-gen 200))))
                  done)))

(deftest hyperunit-failing-proxy-falls-back-to-direct-url-test
  (async done
    (results-then
     (js/Promise.all
      (clj->js
       (for [op (keys operations)
             proxy-outcome [:http-404 :sync-throw :rejected]]
         (run-gateway-case {:op op
                            :method nil
                            :listed ["/api/hyperunit/mainnet" default-url]
                            :candidates ["/api/hyperunit/mainnet" default-url]
                            :outcome-by-url {"/api/hyperunit/mainnet" proxy-outcome
                                             default-url :ok}}))))
     done)))

(def ^:private blank-gen
  (gen/elements [nil "" "  "]))

(def ^:private client-case-gen
  (gen/let [base (gen/one-of [blank-gen (gen/elements url-pool)])
            extras (gen/vector (gen/one-of [blank-gen (gen/elements url-pool)]) 0 5)
            outcomes (gen/vector outcome-gen 4)]
    {:base-url base
     :base-urls extras
     :outcome-by-url (zipmap url-pool outcomes)}))

(defn- client-candidates
  [{:keys [base-url base-urls]}]
  (->> (cons base-url base-urls)
       (keep #(some-> % str/trim not-empty))
       distinct
       vec))

(defn- run-client-fallback-case
  [{:keys [base-url base-urls outcome-by-url] :as case*}]
  (let [attempted (atom [])
        candidates (client-candidates case*)
        winner (first (filter #(= :ok (get outcome-by-url %)) candidates))
        request-fn (fn [candidate]
                     (swap! attempted conj candidate)
                     (case (get outcome-by-url candidate)
                       :ok (js/Promise.resolve candidate)
                       :http-404 (js/Promise.reject (js/Error. "404"))
                       :sync-throw (throw (js/Error. "network down"))
                       :rejected (js/Promise.reject (js/Error. "refused"))))]
    (-> (settle #(hyperunit-client/with-hyperunit-base-url-fallbacks!
                  {:base-url base-url
                   :base-urls base-urls
                   :request-fn request-fn}))
        (.then (fn [{:keys [resolved rejected]}]
                 {:case case*
                  :attempted @attempted
                  :ok? (and (= (expected-attempts candidates outcome-by-url) @attempted)
                            (if winner
                              (= winner resolved)
                              (some? rejected)))})))))

(deftest hyperunit-client-base-url-fallback-stops-at-first-success-or-rejects-after-all-property-test
  (async done
    (results-then (js/Promise.all (clj->js (mapv run-client-fallback-case (gen/sample client-case-gen 150))))
                  done)))

(def ^:private client-wrapper-case-gen
  (gen/let [op (gen/elements (vec (keys operations)))
            urls (gen/vector-distinct (gen/elements url-pool)
                                      {:min-elements 1 :max-elements 4})
            outcomes (gen/vector outcome-gen 4)]
    {:op op
     :method nil
     :base-url (first urls)
     :base-urls (vec (rest urls))
     :outcome-by-url (zipmap url-pool outcomes)}))

(defn- wrapper-expected-attempts
  [case* outcome-by-url]
  (loop [remaining (client-candidates case*)
         attempts []]
    (if-let [candidate (first remaining)]
      (let [gateway-urls (vec (distinct [candidate default-url]))
            tried (expected-attempts gateway-urls outcome-by-url)
            attempts* (into attempts tried)]
        (if (= :ok (get outcome-by-url (peek tried)))
          attempts*
          (recur (rest remaining) attempts*)))
      attempts)))

(defn- with-global-fetch
  [fake thunk]
  (let [original (.-fetch js/globalThis)]
    (set! (.-fetch js/globalThis) fake)
    (-> (settle thunk)
        (.then (fn [outcome]
                 (set! (.-fetch js/globalThis) original)
                 outcome)))))

(defn- run-client-wrapper-case
  [{:keys [op base-url base-urls outcome-by-url] :as case*}]
  (let [attempted (atom [])
        {:keys [client-fn opts extract expected]} (get operations op)
        attempts (wrapper-expected-attempts case* outcome-by-url)
        winner (when (= :ok (get outcome-by-url (peek attempts)))
                 (peek attempts))]
    (-> (with-global-fetch (fake-fetch case* attempted)
          #(client-fn (assoc opts :base-url base-url :base-urls base-urls)))
        (.then (fn [{:keys [resolved rejected]}]
                 {:case case*
                  :attempted (mapv :base @attempted)
                  :ok? (and (= attempts (mapv :base @attempted))
                            (if winner
                              (= (expected (url-index winner)) (extract resolved))
                              (some? rejected)))})))))

(defn- run-sequentially
  [run cases]
  (reduce (fn [acc case*]
            (.then acc (fn [results]
                         (.then (run case*) #(conj results %)))))
          (js/Promise.resolve [])
          cases))

(deftest hyperunit-client-wrappers-fall-back-across-base-urls-property-test
  (async done
    (results-then (.then (run-sequentially run-client-wrapper-case
                                           (gen/sample client-wrapper-case-gen 80))
                         clj->js)
                  done)))
