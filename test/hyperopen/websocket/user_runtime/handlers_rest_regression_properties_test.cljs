(ns hyperopen.websocket.user-runtime.handlers-rest-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.default :as api]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.websocket.user-runtime.refresh :as refresh-runtime]))

(def ^:private pooled-addresses
  ["0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
   "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
   "0x1234567890abcdef1234567890abcdef12345678"])

(defn- respell
  [canonical upper-flags upper-prefix?]
  (str (if upper-prefix? "0X" "0x")
       (apply str (map (fn [ch upper?]
                         (if upper? (str/upper-case ch) ch))
                       (subs canonical 2)
                       upper-flags))))

(defn- spelled-address-gen
  [canonical]
  (gen/let [upper-flags (gen/vector gen/boolean 40)
            upper-prefix? gen/boolean]
    {:canonical canonical
     :text (respell canonical upper-flags upper-prefix?)}))

(def ^:private pooled-spelled-address-gen
  (gen/bind (gen/elements pooled-addresses) spelled-address-gen))

(declare settled)

(defn- adopt
  [value]
  (cond
    (and (some? value) (true? (unchecked-get value "settledThenable"))) value
    (instance? js/Promise value) (do (.catch value (fn [_] nil))
                                     (settled :resolved nil))
    :else (settled :resolved value)))

(defn- settled
  [state value]
  (let [run (fn [f]
              (try
                (adopt (f value))
                (catch :default e
                  (settled :rejected e))))]
    (js-obj "settledThenable" true
            "then" (fn [f] (if (= state :resolved) (run f) (settled state value)))
            "catch" (fn [g] (if (= state :rejected) (run g) (settled state value))))))

(defn- switch-viewed-account
  [state switch-mode address-text]
  (case switch-mode
    :wallet (assoc-in state [:wallet :address] address-text)
    :spectate (assoc state :account-context {:spectate-mode {:active? true
                                                             :address address-text}})))

(defn- settled-response
  [outcome payload]
  (settled (if (= :success outcome) :resolved :rejected) payload))

(defn- in-flight-request
  [store snapshot {:keys [switch-mode next-address]} outcome payload]
  (let [respond (fn []
                  (swap! store switch-viewed-account switch-mode (:text next-address))
                  (reset! snapshot @store)
                  (settled-response outcome payload))]
    (fn
      ([_] (respond))
      ([_ _] (respond))
      ([_ _ _] (respond))
      ([_ _ _ _] (respond)))))

(defn- settled-request
  [outcome payload]
  (let [respond (fn [] (settled-response outcome payload))]
    (fn
      ([_] (respond))
      ([_ _] (respond))
      ([_ _ _] (respond))
      ([_ _ _ _] (respond)))))

(defn- response-payload
  [outcome success-payload]
  (if (= :success outcome)
    success-payload
    (js/Error. "request failed")))

(def ^:private startup-fetch-cases
  [{:fetch :fetch-frontend-open-orders! :op :request-frontend-open-orders!
    :args [{:dex "xyz"}] :payload [{:coin "xyz:BTC" :oid 3}]}
   {:fetch :fetch-frontend-open-orders! :op :request-frontend-open-orders!
    :args [{}] :payload [{:coin "BTC" :oid 4}]}
   {:fetch :fetch-clearinghouse-state! :op :request-clearinghouse-state!
    :args ["xyz"] :payload {:withdrawable "3.0"}}
   {:fetch :fetch-default-clearinghouse-state! :op :request-clearinghouse-state!
    :args [] :payload {:withdrawable "4.0"}}
   {:fetch :fetch-user-fills! :op :request-user-fills!
    :args [] :payload [{:tid 101 :coin "BTC" :time 1700000000000}]}
   {:fetch :fetch-spot-clearinghouse-state! :op :request-spot-clearinghouse-state!
    :args [] :payload {:balances [{:coin "USDC" :total "5.0"}]}}
   {:fetch :fetch-user-fees! :op :request-user-fees!
    :args [] :payload {:userCrossRate "0.00035"}}])

(def ^:private switch-gen
  (gen/let [requested pooled-spelled-address-gen
            next-address (gen/one-of [(spelled-address-gen (:canonical requested))
                                      pooled-spelled-address-gen])
            switch-mode (gen/elements [:wallet :spectate])]
    {:requested requested
     :next-address next-address
     :switch-mode switch-mode}))

(defn- still-viewing-requested-account?
  [{:keys [requested next-address]}]
  (= (:canonical requested) (:canonical next-address)))

(defn- initial-store
  [{:keys [requested]}]
  (atom {:wallet {:address (:text requested)}
         :orders {:fills []}
         :portfolio {}
         :spot {}}))

(defn- settles-only-for-the-viewed-account?
  [switch snapshot after]
  (if (still-viewing-requested-account? switch)
    (not= snapshot after)
    (= snapshot after)))

(def ^:private outcomes
  [:success :failure])

(defn- startup-fetch-settles-only-for-the-viewed-account?
  [switch [fetch-case outcome]]
  (let [store (initial-store switch)
        snapshot (atom nil)
        deps (collaborators/startup-base-deps
              {:api {(:op fetch-case)
                     (in-flight-request store snapshot switch outcome
                                        (response-payload outcome (:payload fetch-case)))}})]
    (adopt (apply (get deps (:fetch fetch-case))
                  store
                  (:text (:requested switch))
                  (:args fetch-case)))
    (settles-only-for-the-viewed-account? switch @snapshot @store)))

(deftest startup-fetch-responses-for-a-replaced-account-never-touch-the-store-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [switch switch-gen]
                  (every? #(startup-fetch-settles-only-for-the-viewed-account? switch %)
                          (for [fetch-case startup-fetch-cases
                                outcome outcomes]
                            [fetch-case outcome]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private portfolio-scenario-gen
  (gen/let [switch switch-gen
            portfolio-outcome (gen/elements [:success :failure])
            ledger-mode (gen/elements [:none :success :failure])
            switch-at-ledger? gen/boolean]
    (let [ledger-requested? (and (= :success portfolio-outcome)
                                 (not= :none ledger-mode))]
      {:switch switch
       :portfolio-outcome portfolio-outcome
       :ledger-mode ledger-mode
       :switch-point (if (and ledger-requested? switch-at-ledger?) :ledger :portfolio)})))

(def ^:private portfolio-summary
  {:day {:accountValueHistory [[1000 "1.0"] [2000 "2.0"]]
         :pnlHistory [[1000 "0.0"] [2000 "1.0"]]
         :vlm "0.0"}})

(defn- portfolio-api
  [store snapshot {:keys [switch portfolio-outcome ledger-mode switch-point]}]
  (let [respond (fn [point outcome payload]
                  (if (= switch-point point)
                    (in-flight-request store snapshot switch outcome payload)
                    (settled-request outcome payload)))]
    (cond-> {:request-portfolio!
             (respond :portfolio portfolio-outcome
                      (response-payload portfolio-outcome portfolio-summary))}
      (not= :none ledger-mode)
      (assoc :request-user-non-funding-ledger-updates!
             (respond :ledger ledger-mode
                      (response-payload ledger-mode
                                        [{:time 1500 :hash "0xabc"
                                          :delta {:type "deposit" :usdc "3.0"}}]))))))

(deftest startup-portfolio-and-ledger-responses-for-a-replaced-account-never-touch-the-store-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [switch] :as scenario} portfolio-scenario-gen]
                  (let [store (initial-store switch)
                        snapshot (atom nil)
                        api-ops (portfolio-api store snapshot scenario)]
                    (with-redefs [api/request-user-non-funding-ledger-updates!
                                  (get api-ops :request-user-non-funding-ledger-updates!)]
                      (let [deps (collaborators/startup-base-deps {:api api-ops})]
                        (adopt ((:fetch-portfolio! deps) store (:text (:requested switch)) {}))))
                    (settles-only-for-the-viewed-account? switch @snapshot @store))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private post-fill-refresh-cases
  [{:refresh #'refresh-runtime/refresh-open-orders-snapshot!
    :api-op :frontend-open-orders :args [nil {}]
    :payload [{:coin "BTC" :oid 9}] :failure-writes? true}
   {:refresh #'refresh-runtime/refresh-open-orders-snapshot!
    :api-op :frontend-open-orders :args ["xyz" {}]
    :payload [{:coin "xyz:BTC" :oid 10}] :failure-writes? true}
   {:refresh #'refresh-runtime/refresh-default-clearinghouse-snapshot!
    :api-op :clearinghouse :args [{}]
    :payload {:withdrawable "6.0"} :failure-writes? false}
   {:refresh #'refresh-runtime/refresh-spot-clearinghouse-snapshot!
    :api-op :spot-clearinghouse :args [{}]
    :payload {:balances [{:coin "USDC" :total "7.0"}]} :failure-writes? true}
   {:refresh #'refresh-runtime/refresh-perp-dex-clearinghouse-snapshot!
    :api-op :clearinghouse :args ["xyz" {}]
    :payload {:withdrawable "8.0"} :failure-writes? true}])

(defn- post-fill-refresh-settles-only-for-the-viewed-account?
  [switch [refresh-case outcome]]
  (let [store (initial-store switch)
        snapshot (atom nil)
        request (in-flight-request store snapshot switch outcome
                                   (response-payload outcome (:payload refresh-case)))
        unused (settled-request :failure (js/Error. "unexpected request"))]
    (with-redefs [api/request-frontend-open-orders!
                  (if (= :frontend-open-orders (:api-op refresh-case)) request unused)
                  api/request-clearinghouse-state!
                  (if (= :clearinghouse (:api-op refresh-case)) request unused)
                  api/request-spot-clearinghouse-state!
                  (if (= :spot-clearinghouse (:api-op refresh-case)) request unused)
                  telemetry/log! (fn [& _] nil)]
      (adopt (apply (:refresh refresh-case)
                    store
                    (:text (:requested switch))
                    (:args refresh-case))))
    (if (and (= :failure outcome)
             (not (:failure-writes? refresh-case)))
      (= @snapshot @store)
      (settles-only-for-the-viewed-account? switch @snapshot @store))))

(deftest post-fill-refresh-responses-for-a-replaced-account-never-touch-the-store-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [switch switch-gen]
                  (every? #(post-fill-refresh-settles-only-for-the-viewed-account? switch %)
                          (for [refresh-case post-fill-refresh-cases
                                outcome outcomes]
                            [refresh-case outcome]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdefABCDEF")))

(defn- hex-text-gen
  [min-length max-length]
  (gen/fmap #(apply str %) (gen/vector hex-char-gen min-length max-length)))

(def ^:private junk-address-gen
  (gen/one-of
   [(gen/fmap #(str "0x" %) (hex-text-gen 0 39))
    (gen/fmap #(str "0x" %) (hex-text-gen 41 48))
    (gen/let [prefix (gen/elements ["" "0" "x" "1x" "0y" "00" "xx" "0x0x"])
              body (hex-text-gen 40 40)]
      (str prefix body))
    (gen/let [body (hex-text-gen 39 39)
              bad-char (gen/elements (vec "ghijklmnopqrstuvwxyz-_ "))
              position (gen/choose 0 39)]
      (str "0x" (subs body 0 position) bad-char (subs body position)))
    (gen/elements ["" " " "not-an-address" "0x1234" "0x" "wallet" "0xzzzz"])
    gen/string-alphanumeric]))

(defn- well-formed-address-text?
  [text]
  (boolean (re-matches #"(?i)\s*0x[0-9a-f]{40}\s*" text)))

(def ^:private unusable-address-gen
  (gen/such-that (complement well-formed-address-text?) junk-address-gen 100))

(def ^:private viewed-account-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap :text pooled-spelled-address-gen)]))

(defn- recording-request
  [calls]
  (fn [& args]
    (swap! calls conj args)
    (settled :resolved {})))

(def ^:private address-scoped-loads
  [{:fetch :fetch-portfolio! :ops [:request-portfolio! :request-user-non-funding-ledger-updates!]}
   {:fetch :fetch-user-fees! :ops [:request-user-fees!]}])

(defn- unusable-address-load-is-a-no-op?
  [viewed-account address-text {:keys [fetch ops]}]
  (let [store (atom {:wallet {:address viewed-account}
                     :portfolio {}
                     :orders {:fills []}
                     :spot {}})
        before @store
        calls (atom [])
        request (recording-request calls)]
    (with-redefs [api/request-user-non-funding-ledger-updates! request]
      (let [deps (collaborators/startup-base-deps {:api (zipmap ops (repeat request))})]
        (adopt ((get deps fetch) store address-text {}))))
    (and (= before @store)
         (empty? @calls))))

(deftest loads-for-an-unusable-address-never-mark-loading-or-send-requests-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [viewed-account viewed-account-gen
                               address-text unusable-address-gen]
                  (every? #(unusable-address-load-is-a-no-op? viewed-account address-text %)
                          address-scoped-loads)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
