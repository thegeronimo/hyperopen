(ns hyperopen.websocket.application.runtime-reducer-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.actions :as asset-actions]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.runtime.effect-adapters.asset-selector :as asset-adapters]
            [hyperopen.websocket.application.runtime-reducer :as reducer]
            [hyperopen.websocket.domain.model :as model]))

(def ^:private delay-ms-per-attempt 100)

(declare replay-runtime-config-lifetimes)

(defn- replay-connection-lifetimes
  [stable-connection-ms lifetimes]
  (replay-runtime-config-lifetimes {:stable-connection-ms stable-connection-ms} lifetimes))

(defn- replay-runtime-config-lifetimes
  [runtime-config lifetimes]
  (let [attempts (atom [])
        deps {:calculate-retry-delay-ms (fn [attempt _ _ _]
                                          (swap! attempts conj attempt)
                                          (* delay-ms-per-attempt attempt))}
        initial (assoc (reducer/initial-runtime-state runtime-config)
                       :ws-url "wss://example.test/ws")]
    (loop [state initial
           remaining lifetimes
           t 1000
           observations []]
      (if-let [lived-ms (first remaining)]
        (let [socket-id (inc (:socket-id state))
              connecting (assoc state :socket-id socket-id :active-socket-id socket-id)
              never-opened? (= :never-opened lived-ms)
              opened (if never-opened?
                       connecting
                       (:state (reducer/step deps connecting
                                             (model/make-runtime-msg :evt/socket-open t
                                                                     {:socket-id socket-id :at-ms t}))))
              close-at (if never-opened? t (+ t lived-ms))
              {closed :state effects :effects}
              (reducer/step deps opened (model/make-runtime-msg :evt/socket-close close-at
                                                                {:socket-id socket-id
                                                                 :code 1006
                                                                 :at-ms close-at}))
              retry-ms (some #(when (and (= :fx/timer-set-timeout (:fx/type %))
                                         (= :retry (:timer-key %)))
                                (:ms %))
                             effects)]
          (recur (assoc closed :active-socket-id nil)
                 (rest remaining)
                 (+ close-at 1000)
                 (conj observations {:attempt-after-open (when-not never-opened? (:attempt opened))
                                     :streak (:short-lived-streak closed)
                                     :retry-ms retry-ms})))
        {:observations observations
         :attempts @attempts}))))

(defn- reference-retries
  [stable-connection-ms lifetimes]
  (rest (reductions (fn [{:keys [attempt streak]} lived-ms]
                      (let [attempt* (inc (if (= :never-opened lived-ms) attempt 0))
                            streak* (cond
                                      (= :never-opened lived-ms) streak
                                      (< lived-ms stable-connection-ms) (inc streak)
                                      :else 0)]
                        {:attempt attempt*
                         :streak streak*
                         :retry-attempt (+ (max 1 attempt*) streak*)}))
                    {:attempt 0 :streak 0}
                    lifetimes)))

(def ^:private lifetimes-scenario-gen
  (gen/let [stable-connection-ms (gen/elements [1 500 10000 25000])
            lifetimes (gen/vector (gen/one-of [(gen/choose 0 30000)
                                               (gen/return 350)
                                               (gen/return stable-connection-ms)
                                               (gen/return (max 0 (dec stable-connection-ms)))
                                               (gen/return :never-opened)])
                                  1 12)]
    {:stable-connection-ms stable-connection-ms
     :lifetimes lifetimes}))

(deftest short-lived-sockets-grow-retry-backoff-and-stable-sockets-reset-it-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [stable-connection-ms lifetimes]} lifetimes-scenario-gen]
                  (let [{:keys [observations attempts]} (replay-connection-lifetimes stable-connection-ms lifetimes)
                        expected (reference-retries stable-connection-ms lifetimes)
                        expected-attempts (mapv :retry-attempt expected)]
                    (and (= expected-attempts attempts)
                         (= (mapv :streak expected) (mapv :streak observations))
                         (= (mapv #(* delay-ms-per-attempt %) expected-attempts)
                            (mapv :retry-ms observations))
                         (every? zero? (keep :attempt-after-open observations))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest consecutive-short-lived-sockets-never-shrink-retry-delay-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [stable-connection-ms (gen/choose 1000 20000)
                               lifetimes (gen/vector (gen/choose 0 999) 2 10)]
                  (let [{:keys [observations]} (replay-connection-lifetimes stable-connection-ms lifetimes)
                        delays (mapv :retry-ms observations)]
                    (and (apply < delays)
                         (< delay-ms-per-attempt (first delays))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private documented-stable-connection-ms 10000)

(def ^:private config-without-stable-connection-gen
  (gen/let [overrides (gen/hash-map :max-queue-size (gen/choose 1 2000)
                                    :watchdog-interval-ms (gen/choose 1 30000)
                                    :market-coalesce-window-ms (gen/choose 1 100))
            keep-keys (gen/vector-distinct (gen/elements (keys overrides)) {:max-elements 3})]
    (select-keys overrides keep-keys)))

(def ^:private default-config-lifetimes-gen
  (gen/vector (gen/one-of [(gen/choose 0 (dec documented-stable-connection-ms))
                           (gen/return 350)
                           (gen/choose documented-stable-connection-ms 30000)
                           (gen/return :never-opened)])
              1 12))

(deftest default-runtime-config-keeps-growing-backoff-for-sockets-dying-within-ten-seconds-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [runtime-config config-without-stable-connection-gen
                               lifetimes default-config-lifetimes-gen]
                  (let [{:keys [observations attempts]} (replay-runtime-config-lifetimes runtime-config lifetimes)
                        expected (reference-retries documented-stable-connection-ms lifetimes)
                        short-lived-run (take-while #(and (number? %) (< % documented-stable-connection-ms))
                                                    lifetimes)]
                    (and (= (mapv :retry-attempt expected) attempts)
                         (= (mapv :streak expected) (mapv :streak observations))
                         (apply < 1 (take (count short-lived-run) attempts))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private perp-names ["BTC" "ETH" "SOL" "HYPE"])

(def ^:private dex-perp-names ["TSLA" "NVDA"])

(def ^:private spot-pairs [[336 "KHYPE"] [250 "PURR"] [107 "JEFF"]])

(defn- build-catalog
  [perps dex-perps spots]
  (merge
   (into {} (map (fn [coin] [(str "perp:" coin) {:key (str "perp:" coin) :market-type :perp :coin coin}])) perps)
   (into {} (map (fn [[dex name]]
                   (let [coin (str dex ":" name)]
                     [(str "perp:" coin) {:key (str "perp:" coin) :market-type :perp :coin coin :dex dex}])))
         dex-perps)
   (into {} (map (fn [[idx base]]
                   (let [coin (str "@" idx)]
                     [(str "spot:" coin) {:key (str "spot:" coin) :market-type :spot :coin coin
                                          :base base :quote "USDC"}])))
         spots)))

(def ^:private catalog-scenario-gen
  (gen/let [perps (gen/set (gen/elements perp-names))
            dex-perps (gen/set (gen/tuple (gen/elements ["xyz" "abc"]) (gen/elements dex-perp-names)))
            spots (gen/set (gen/elements spot-pairs))
            fresh-suffix gen/nat
            choice (gen/choose 0 99)]
    (let [catalog (build-catalog perps dex-perps spots)
          present-dexes (set (map first dex-perps))
          fresh-name (str "ZQ" fresh-suffix)
          candidates (cond-> [{:kind :fresh-plain :coin fresh-name}
                              {:kind :absent-dex :coin (str "qqq:" fresh-name)}]
                       (seq perps) (into (map (fn [coin] {:kind :listed :coin coin})) perps)
                       (seq dex-perps) (into (map (fn [[dex name]] {:kind :listed :coin (str dex ":" name)})) dex-perps)
                       (seq spots) (into (mapcat (fn [[idx base]]
                                                   [{:kind :listed :coin (str "@" idx)}
                                                    {:kind :spot-base :coin base :pair (str "@" idx)}]))
                                         spots)
                       (seq present-dexes) (into (map (fn [dex] {:kind :fresh-in-listed-dex
                                                                 :coin (str dex ":" fresh-name)}))
                                                 present-dexes))]
      {:catalog catalog
       :query (nth candidates (mod choice (count candidates)))})))

(defn- expected-unknown?
  [catalog {:keys [kind]}]
  (and (seq catalog)
       (contains? #{:fresh-plain :fresh-in-listed-dex} kind)))

(deftest unknown-market-coin-flags-only-coins-a-full-catalog-cannot-resolve-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [catalog query]} catalog-scenario-gen]
                  (= (boolean (expected-unknown? catalog query))
                     (markets/unknown-market-coin? catalog (:coin query)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest select-asset-never-emits-effects-for-unknown-coin-in-full-catalog-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [catalog query]} catalog-scenario-gen
                               phase (gen/elements [:full :full :bootstrap nil])]
                  (let [state {:asset-selector {:phase phase :market-by-key catalog}
                               :active-asset "BTC"}
                        effects (asset-actions/select-asset state (:coin query))]
                    (if (and (= :full phase) (expected-unknown? catalog query))
                      (= [] effects)
                      (seq effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unresolved-active-asset-is-corrected-after-full-catalog-load-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [catalog query]} catalog-scenario-gen
                               phase (gen/elements [:full :full :bootstrap])]
                  (let [dispatched (atom [])
                        store (atom {:active-asset (:coin query)
                                     :asset-selector {:phase phase :market-by-key catalog}})
                        returned (asset-adapters/correct-unresolved-active-asset!
                                  store
                                  (fn [_ _ actions] (swap! dispatched conj actions)))
                        expected-coin (when (= :full phase)
                                        (cond
                                          (= :spot-base (:kind query)) (:pair query)
                                          (expected-unknown? catalog query) "BTC"
                                          :else nil))]
                    (and (= expected-coin returned)
                         (= (if expected-coin [[[:actions/select-asset expected-coin]]] [])
                            @dispatched)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
