(ns hyperopen.app.bootstrap-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.app.bootstrap :as app-bootstrap]
            [hyperopen.app.startup :as app-startup]
            [hyperopen.startup.runtime :as startup-runtime-lib]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.wallet.core :as wallet]))

(def ^:private init-keys
  [:init-active-ctx!
   :init-candles!
   :init-orderbook!
   :init-trades!
   :init-user-ws!
   :init-webdata2!])

(def ^:private gen-reload-count (gen/choose 1 5))

(def ^:private gen-present-flags
  (gen/vector gen/boolean (count init-keys)))

(defn- run-reloads
  [reload-count initially-bootstrapped?]
  (let [bootstrap-calls (atom [])
        binding-calls (atom [])
        render-calls (atom [])
        connected-handler-calls (atom 0)
        runtime (atom {:runtime-bootstrapped? initially-bootstrapped?})
        store (atom {:marker :reload-store})]
    (with-redefs [app-bootstrap/bootstrap-runtime! (fn [system]
                                                     (swap! bootstrap-calls conj system))
                  app-startup/reload-runtime-bindings! (fn [system]
                                                         (swap! binding-calls conj system))
                  app-bootstrap/render-app! (fn [state]
                                              (swap! render-calls conj state))
                  telemetry/log! (fn [& _] nil)
                  wallet/set-on-connected-handler! (fn [_handler]
                                                     (swap! connected-handler-calls inc))]
      (dotimes [_ reload-count]
        (app-bootstrap/reload! {:runtime runtime :store store})))
    {:runtime runtime
     :store store
     :bootstrap-calls @bootstrap-calls
     :binding-calls @binding-calls
     :render-calls @render-calls
     :connected-handler-calls @connected-handler-calls}))

(deftest reload-rebootstraps-and-rebinds-on-every-call-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n gen-reload-count
                               initially-bootstrapped? gen/boolean]
                  (let [{:keys [runtime store bootstrap-calls binding-calls
                                render-calls connected-handler-calls]}
                        (run-reloads n initially-bootstrapped?)
                        expected-system {:runtime runtime :store store}]
                    (and (= (vec (repeat n expected-system)) bootstrap-calls)
                         (= (vec (repeat n expected-system)) binding-calls)
                         (= (vec (repeat n @store)) render-calls)
                         (= n connected-handler-calls)
                         (true? (:runtime-bootstrapped? @runtime))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-reload-bindings
  [present-flags]
  (let [calls (atom [])
        store (atom {:marker :bindings-store})
        dispatch! (fn [& _] nil)
        fn-for (fn [k] (fn [s] (swap! calls conj [k s])))
        base-deps (merge {:store store :dispatch! dispatch!}
                         (into {}
                               (keep (fn [[k present?]]
                                       (when present? [k (fn-for k)])))
                               (map vector init-keys present-flags)))
        shortcut-calls (atom [])
        clickaway-calls (atom [])]
    (with-redefs [app-startup/startup-base-deps (fn [_system] base-deps)
                  app-startup/init-router! (fn [_store _opts] nil)
                  app-startup/reload-address-handlers! (fn [_system] nil)
                  wallet/attach-listeners! (fn [_store] nil)
                  startup-runtime-lib/install-asset-selector-shortcuts!
                  (fn [deps] (swap! shortcut-calls conj deps))
                  startup-runtime-lib/install-position-tpsl-clickaway!
                  (fn [deps] (swap! clickaway-calls conj deps))]
      (app-startup/reload-runtime-bindings! {:runtime (atom {}) :store store}))
    {:store store
     :dispatch! dispatch!
     :init-calls @calls
     :shortcut-calls @shortcut-calls
     :clickaway-calls @clickaway-calls}))

(deftest reload-runtime-bindings-calls-each-present-init-exactly-once-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [present-flags gen-present-flags]
                  (let [{:keys [store init-calls]} (run-reload-bindings present-flags)
                        expected (->> (map vector init-keys present-flags)
                                      (filter second)
                                      (mapv (fn [[k _]] [k store])))]
                    (= expected init-calls))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest reload-runtime-bindings-reinstalls-listener-handlers-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [present-flags gen-present-flags]
                  (let [{:keys [store dispatch! shortcut-calls clickaway-calls]}
                        (run-reload-bindings present-flags)
                        expected [{:store store :dispatch! dispatch!}]]
                    (and (= expected shortcut-calls)
                         (= expected clickaway-calls)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
