(ns hyperopen.vol-range.runtime-module-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.config :as config]
            [hyperopen.runtime.collaborators.vol-range :as vol-range-collaborators]
            [hyperopen.views.vol-range-module :as view-module]
            [hyperopen.vol-range-modules :as vol-range-modules]
            [hyperopen.vol-range-modules.runtime :as vol-range-runtime]
            [hyperopen.vol-range.infrastructure.execution-watcher :as execution-watcher]
            [hyperopen.vol-range.infrastructure.freshness-watcher :as freshness-watcher]
            [hyperopen.vol-range.infrastructure.live-ingress :as live-ingress]
            [hyperopen.vol-range.infrastructure.report-watcher :as report-watcher]
            [hyperopen.runtime.vol-range-module :as runtime-module]))

(deftest module-exports-resolve-from-goog-globals-test
  (vol-range-modules/reset-vol-range-module-state!)
  (is (true? (vol-range-modules/ready?)))
  (is (identical? runtime-module/install-runtime! (vol-range-modules/export-fn :install-runtime!)))
  (is (identical? view-module/render-dock-panel (vol-range-modules/export-fn :render-dock-panel))))

(deftest eager-handler-keys-match-the-module-registration-test
  (let [deps (runtime-module/action-deps)]
    (is (= (set (keys (vol-range-collaborators/action-deps)))
           (set (get vol-range-runtime/action-handler-keys :vol-range))))
    (is (= (set (keys (vol-range-collaborators/execution-action-deps)))
           (set (get vol-range-runtime/action-handler-keys :vol-range-execution))))
    (is (= (set (keys (vol-range-collaborators/report-action-deps)))
           (set (get vol-range-runtime/action-handler-keys :vol-range-report))))
    (doseq [[group handler-keys] vol-range-runtime/action-handler-keys
            k handler-keys]
      (is (fn? (get-in deps [group k])) (str group " " k))))
  (is (= (set vol-range-runtime/effect-handler-keys)
         (set (keys (runtime-module/effect-deps))))))

(defn- install-with-stub-watchers!
  [store dispatched execution?]
  (let [installed (atom [])]
    (with-redefs [config/vol-range-execution-built? (constantly execution?)
                  config/vol-range-preview-enabled? (constantly true)
                  freshness-watcher/install-vol-range-freshness-watcher! (fn [_] (swap! installed conj :freshness))
                  execution-watcher/install-vol-range-execution-watcher! (fn [_] (swap! installed conj :execution))
                  live-ingress/install! (fn [_] (swap! installed conj :live-ingress))
                  report-watcher/install-vol-range-report-watcher! (fn [_] (swap! installed conj :report))]
      (runtime-module/install-runtime! {:store store
                                        :dispatch! (fn [_ _ actions] (swap! dispatched into actions))}))
    @installed))

(deftest install-runtime-installs-every-watcher-and-catches-up-on-the-ladder-sync-test
  (async done
    (let [dispatched (atom [])
          store (atom {:wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
                       :active-market {:coin "SYN/USDC" :market-type :spot}})]
      (is (= [:freshness :execution :live-ingress :report]
             (install-with-stub-watchers! store dispatched true)))
      (js/queueMicrotask
       (fn []
         (is (= [[:actions/sync-vol-ladders]] @dispatched)
             "an account known at install asks for one sync")
         (done))))))

(deftest install-runtime-skips-the-catch-up-without-an-account-or-placement-test
  (async done
    (let [dispatched (atom [])]
      (install-with-stub-watchers! (atom {:active-market {:coin "SYN/USDC"}}) dispatched true)
      (install-with-stub-watchers! (atom {:wallet {:address "0x1234567890abcdef1234567890abcdef12345678"}
                                          :active-market {:coin "SYN/USDC"}})
                                   dispatched
                                   false)
      (js/queueMicrotask
       (fn []
         (is (= [] @dispatched))
         (done))))))
