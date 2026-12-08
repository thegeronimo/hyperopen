(ns hyperopen.vol-range-modules-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.config :as config]
            [hyperopen.platform :as platform]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.trade.vol-range.dock-shell :as dock-shell]
            [hyperopen.views.trade.vol-range.mode-control :as mode-control]
            [hyperopen.vol-range-modules :as vol-range-modules]
            [hyperopen.vol-range-modules.runtime :as vol-range-runtime]))

(def ^:private addr "0x1234567890abcdef1234567890abcdef12345678")

(defn- fake-module
  "Exports of a loaded module whose install and taps record what they see."
  [log]
  {:install-runtime! (fn [deps] (swap! log conj [:install (:store deps)]))
   :user-stream-taps (fn []
                       {:on-raw-user-fills (fn [_ msg at] (swap! log conj [:fills msg at]))
                        :on-raw-open-orders (fn [_ msg at] (swap! log conj [:orders msg at]))})
   :action-deps (fn [] {:vol-range {:select-scale-mode (fn [state mode] [[:picked (:n state) mode]])}})
   :effect-deps (fn [] {:vol-range-execute (fn [_ctx _store op] [:ran op])})})

(defn- with-module
  [exports f]
  (with-redefs [vol-range-modules/export-fn (fn [k] (get exports k))
                vol-range-modules/ready? (fn [] (some? exports))]
    (f)))

(defn- stub-module!
  "Stub the loader until the returned restore fn runs (async tests outlive
  with-redefs). `exports` appear once `load-vol-range-module!` resolves."
  [exports load-result]
  (let [loaded? (atom false)
        attempts (atom 0)
        orig-ready vol-range-modules/ready?
        orig-export vol-range-modules/export-fn
        orig-load vol-range-modules/load-vol-range-module!]
    (set! vol-range-modules/ready? (fn [] @loaded?))
    (set! vol-range-modules/export-fn (fn [k] (when @loaded? (get exports k))))
    (set! vol-range-modules/load-vol-range-module!
          (fn []
            (swap! attempts inc)
            (if (= :fail load-result)
              (js/Promise.reject (js/Error. "offline"))
              (do (reset! loaded? true)
                  (js/Promise.resolve exports)))))
    {:attempts attempts
     :restore! (fn []
                 (set! vol-range-modules/ready? orig-ready)
                 (set! vol-range-modules/export-fn orig-export)
                 (set! vol-range-modules/load-vol-range-module! orig-load)
                 (vol-range-runtime/reset-for-tests!))}))

(defn- after-tasks [f] (js/setTimeout f 0))

(deftest load-wanted-only-when-vol-range-can-matter-test
  (is (false? (vol-range-runtime/load-wanted? {})))
  (is (false? (vol-range-runtime/load-wanted? {:order-form {:type :limit}
                                               :account-info {:selected-tab :balances}})))
  (is (true? (vol-range-runtime/load-wanted? {:wallet {:address addr}})))
  (is (true? (vol-range-runtime/load-wanted? {:order-form {:type "scale"}})))
  (is (true? (vol-range-runtime/load-wanted? {:account-info {:selected-tab :vol-ladders}})))
  (is (true? (vol-range-runtime/load-wanted? {:portfolio-ui {:account-info-tab :vol-range}}))))

(deftest action-stubs-delegate-to-the-loaded-module-and-refuse-before-test
  (let [handler (get-in (vol-range-runtime/lazy-action-deps) [:vol-range :select-scale-mode])]
    (with-module (fake-module (atom []))
      #(is (= [[:picked 7 :volatility-range]] (handler {:n 7} :volatility-range))))
    (with-module nil
      #(is (thrown-with-msg? js/Error #"not loaded" (handler {:n 7} :price-range))))))

(deftest effect-stubs-load-the-module-before-running-test
  (async done
    (let [{:keys [restore!]} (stub-module! (fake-module (atom [])) :ok)
          handler (:vol-range-execute (vol-range-runtime/lazy-effect-deps))]
      (-> (handler nil (atom {}) :sync)
          (.then (fn [result]
                   (is (= [:ran :sync] result))
                   (restore!)
                   (done)))))))

(deftest effect-stub-handler-error-propagates-after-a-cold-load-test
  (async done
    (let [module (assoc (fake-module (atom []))
                        :effect-deps (fn [] {:vol-range-execute (fn [& _] (throw (js/Error. "handler bug")))}))
          {:keys [restore!]} (stub-module! module :ok)
          handler (:vol-range-execute (vol-range-runtime/lazy-effect-deps))]
      (-> (handler nil (atom {}) :sync)
          (.then (fn [_] (is false "a handler error must reject")))
          (.catch (fn [e] (is (= "handler bug" (.-message e)))))
          (.finally (fn [] (restore!) (done)))))))

(deftest taps-buffer-until-install-then-replay-in-order-test
  (async done
    (vol-range-runtime/reset-for-tests!)
    (let [log (atom [])
          {:keys [restore!]} (stub-module! (fake-module log) :ok)
          store (atom {})
          taps (with-redefs [config/vol-range-execution-built? (constantly true)
                             config/vol-range-preview-enabled? (constantly true)]
                 (vol-range-runtime/user-stream-taps))]
      (vol-range-runtime/install-vol-range-runtime! {:store store :dispatch! (fn [& _])})
      (is (= [] @log) "nothing loads for an anonymous visitor")
      ((:on-raw-user-fills taps) store {:n 1} 10)
      ((:on-raw-open-orders taps) store {:n 2} 11)
      (after-tasks
       (fn []
         (testing "the first raw message loads the module; install runs before replay"
           (is (= [[:install store] [:fills {:n 1} 10] [:orders {:n 2} 11]] @log))
           (is (true? (vol-range-modules/module-loaded? @store))))
         ((:on-raw-user-fills taps) store {:n 3} 12)
         (is (= [:fills {:n 3} 12] (last @log)) "after install taps forward directly")
         (remove-watch store :hyperopen.vol-range-modules.runtime/vol-range-load-trigger)
         (restore!)
         (done))))))

(deftest install-loads-when-an-account-appears-and-writes-the-gate-test
  (async done
    (vol-range-runtime/reset-for-tests!)
    (let [log (atom [])
          {:keys [restore!]} (stub-module! (fake-module log) :ok)
          store (atom {:order-form {:type :limit}})]
      (with-redefs [config/vol-range-execution-built? (constantly true)
                    config/vol-range-preview-enabled? (constantly true)]
        (vol-range-runtime/install-vol-range-runtime! {:store store :dispatch! (fn [& _])}))
      (is (true? (get-in @store [:vol-range :execution :enabled?]))
          "the Vol ladders tab shows before the module loads")
      (is (= [] @log))
      (swap! store assoc :wallet {:address addr})
      (after-tasks
       (fn []
         (is (= [[:install store]] @log))
         (swap! store assoc :order-form {:type :scale})
         (is (= 1 (count @log)) "installs once")
         (remove-watch store :hyperopen.vol-range-modules.runtime/vol-range-load-trigger)
         (restore!)
         (done))))))

(deftest failed-load-retries-after-the-delay-test
  (async done
    (vol-range-runtime/reset-for-tests!)
    (let [now (atom 1000)
          {:keys [attempts restore!]} (stub-module! {} :fail)
          orig-now platform/now-ms
          orig-set-timeout platform/set-timeout!
          store (atom {})]
      (set! platform/now-ms (fn [] @now))
      (set! platform/set-timeout! (fn [_f _ms] :timer))
      (vol-range-runtime/install-vol-range-runtime! {:store store :dispatch! (fn [& _])})
      (swap! store assoc :wallet {:address addr})
      (after-tasks
       (fn []
         (is (= 1 @attempts))
         (swap! store assoc :order-form {:type :scale})
         (is (= 1 @attempts) "inside the retry delay")
         (reset! now (+ 1000 vol-range-runtime/retry-delay-ms))
         (swap! store assoc :account-info {:selected-tab :vol-ladders})
         (is (= 2 @attempts) "retried after the delay")
         (after-tasks
          (fn []
            (set! platform/now-ms orig-now)
            (set! platform/set-timeout! orig-set-timeout)
            (remove-watch store :hyperopen.vol-range-modules.runtime/vol-range-load-trigger)
            (restore!)
            (done))))))))

(deftest failed-load-retries-on-a-backoff-timer-without-store-changes-test
  (async done
    (vol-range-runtime/reset-for-tests!)
    (let [now (atom 1000)
          timers (atom [])
          {:keys [attempts restore!]} (stub-module! {} :fail)
          orig-now platform/now-ms
          orig-set-timeout platform/set-timeout!
          store (atom {:wallet {:address addr}})]
      (set! platform/now-ms (fn [] @now))
      (set! platform/set-timeout! (fn [f ms] (swap! timers conj [f ms]) :timer))
      (vol-range-runtime/install-vol-range-runtime! {:store store :dispatch! (fn [& _])})
      (after-tasks
       (fn []
         (is (= 1 @attempts))
         (is (= [vol-range-runtime/retry-delay-ms] (mapv second @timers)))
         (reset! now (+ 1000 vol-range-runtime/retry-delay-ms))
         ((ffirst @timers))
         (is (= 2 @attempts) "the timer retries with no store change")
         (after-tasks
          (fn []
            (is (= [vol-range-runtime/retry-delay-ms (* 2 vol-range-runtime/retry-delay-ms)]
                   (mapv second @timers))
                "the next wait doubles")
            (is (= vol-range-runtime/max-retry-delay-ms
                   (vol-range-runtime/retry-delay-after 20)))
            (set! platform/now-ms orig-now)
            (set! platform/set-timeout! orig-set-timeout)
            (remove-watch store :hyperopen.vol-range-modules.runtime/vol-range-load-trigger)
            (restore!)
            (done))))))))

(deftest order-form-ui-is-pending-for-scale-until-loaded-test
  (with-module nil
    (fn []
      (is (= {:vol-range-pending? true} (vol-range-modules/order-form-ui {} {:type :scale} 0)))
      (is (nil? (vol-range-modules/order-form-ui {} {:type :limit} 0)))
      (is (nil? (vol-range-modules/ticket-model {} 0)))
      (is (nil? (vol-range-modules/stable-chart-model {} 0))))))

(deftest mode-control-disables-both-choices-while-pending-test
  (let [node (mode-control/mode-control {:scale-mode :price-range :pending? true :on-select (fn [_] [])})]
    (is (true? (get-in (hiccup/find-by-data-role node "vol-range-mode-price-range") [1 :disabled])))
    (is (true? (get-in (hiccup/find-by-data-role node "vol-range-mode-volatility-range") [1 :disabled]))))
  (let [node (mode-control/mode-control {:scale-mode :price-range :eligible? true :on-select (fn [_] [])})]
    (is (false? (get-in (hiccup/find-by-data-role node "vol-range-mode-volatility-range") [1 :disabled])))))

(deftest dock-shell-renders-loading-lines-until-loaded-test
  (with-module nil
    (fn []
      (let [opts (dock-shell/with-tab {} {:vol-range {:execution {:enabled? true}}})
            tab (first (:extra-tabs opts))]
        (is (= :vol-ladders (:id tab)))
        (is (some? (hiccup/find-by-data-role (:content tab) "vol-ladder-dock-loading"))))
      (is (some? (hiccup/find-by-data-role (dock-shell/render-ticket {:visible? true} nil)
                                           "vol-range-ticket-loading")))
      (is (nil? (dock-shell/render-review-dialog {})))
      (is (nil? (get-in (dock-shell/view-state {:vol-range {:execution {:grids {"g" {}}}}})
                        [:vol-range-dock :current-scope-key]))))))
