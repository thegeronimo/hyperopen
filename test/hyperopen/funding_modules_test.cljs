(ns hyperopen.funding-modules-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [nexus.registry :as nxr]
            [shadow.loader :as loader]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.application.modal-state :as modal-state]
            [hyperopen.funding.domain.modal-defaults :as modal-defaults]
            [hyperopen.funding-modules :as funding-modules]
            [hyperopen.funding-modules.runtime :as funding-runtime]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.runtime.funding-module :as funding-module]
            [hyperopen.schema.runtime-registration.funding :as funding-registration]
            [hyperopen.schema.runtime-registration.hyperevm :as hyperevm-registration]))

(defn- stub-module!
  "Stub the loader until the returned restore fn runs (async tests outlive
  with-redefs). `exports` appear once `load-funding-module!` resolves;
  `load-results` are the outcomes of successive loads (`:ok` or `:fail`)."
  [exports load-results]
  (let [loaded? (atom false)
        attempts (atom 0)
        results (atom load-results)
        dispatched (atom [])
        toasts (atom [])
        orig-action funding-modules/action-handler
        orig-effect funding-modules/effect-handler
        orig-export funding-modules/export-fn
        orig-load funding-modules/load-funding-module!
        orig-dispatch nxr/dispatch
        orig-toast order-adapters/show-order-feedback-toast!]
    (set! funding-modules/action-handler (fn [k] (when @loaded? (get-in exports [:action-handlers k]))))
    (set! funding-modules/effect-handler (fn [k] (when @loaded? (get-in exports [:effect-handlers k]))))
    (set! funding-modules/export-fn (fn [k] (when @loaded? (get exports k))))
    (set! funding-modules/load-funding-module!
          (fn []
            (swap! attempts inc)
            (let [result (or (first @results) :ok)]
              (swap! results rest)
              (if (= :fail result)
                (js/Promise.reject (js/Error. "offline"))
                (do (reset! loaded? true)
                    (js/Promise.resolve exports))))))
    (set! nxr/dispatch (fn [store _ actions] (swap! dispatched conj [store actions])))
    (set! order-adapters/show-order-feedback-toast!
          (fn
            ([store kind message] (swap! toasts conj [store kind message]))
            ([_runtime store kind message] (swap! toasts conj [store kind message]))))
    {:attempts attempts
     :dispatched dispatched
     :toasts toasts
     :restore! (fn []
                 (set! funding-modules/action-handler orig-action)
                 (set! funding-modules/effect-handler orig-effect)
                 (set! funding-modules/export-fn orig-export)
                 (set! funding-modules/load-funding-module! orig-load)
                 (set! nxr/dispatch orig-dispatch)
                 (set! order-adapters/show-order-feedback-toast! orig-toast))}))

(defn- after-tasks [f] (js/setTimeout f 0))

(deftest module-exports-resolve-from-goog-globals-test
  (funding-modules/reset-funding-module-state!)
  (is (true? (funding-modules/ready?)))
  (is (identical? funding-actions/open-funding-deposit-modal
                  (funding-modules/action-handler :open-funding-deposit-modal)))
  (is (identical? funding-actions/set-funding-modal-compat
                  (funding-modules/action-handler :set-funding-modal)))
  (is (identical? funding-module/transfer-capacity-refresh-index
                  (funding-modules/export-fn :transfer-capacity-refresh-index))))

(deftest eager-handler-keys-match-the-module-exports-test
  (is (= (set funding-runtime/action-handler-keys)
         (set (keys (funding-module/action-deps)))))
  (is (= (set funding-runtime/effect-handler-keys)
         (set (keys (funding-module/effect-deps)))))
  (let [action-rows (into {} (map (juxt second first)) funding-registration/action-binding-rows)
        effect-rows (into {}
                          (map (juxt second first))
                          (concat funding-registration/effect-binding-rows
                                  hyperevm-registration/effect-binding-rows))]
    (doseq [k funding-runtime/action-handler-keys]
      (is (= (keyword "actions" (name k)) (get action-rows k)) (str k)))
    (doseq [k funding-runtime/effect-handler-keys]
      (is (contains? effect-rows k) (str k)))
    (is (= :effects/load-funding-module-then-dispatch
           (get effect-rows :load-funding-module-then-dispatch)))))

(deftest default-modal-state-is-shared-with-the-module-test
  (is (identical? modal-defaults/default-funding-modal-state
                  modal-state/default-funding-modal-state))
  (is (identical? modal-defaults/default-funding-modal-state
                  funding-actions/default-funding-modal-state)))

(deftest loaded-action-runs-its-handler-synchronously-test
  (let [{:keys [restore!]} (stub-module! {:action-handlers {:open-funding-deposit-modal
                                                            (fn [state anchor role]
                                                              [[:opened (:n state) anchor role]])}}
                                         [])]
    (try
      (funding-modules/load-funding-module!)
      (is (= [[:opened 1 {:left 2} "deposit"]]
             ((funding-runtime/lazy-action-handler :open-funding-deposit-modal)
              {:n 1} {:left 2} "deposit")))
      (finally (restore!)))))

(deftest unloaded-action-emits-one-redispatch-effect-test
  (let [{:keys [restore!]} (stub-module! {} [])]
    (try
      (is (= [[:effects/load-funding-module-then-dispatch
               [:actions/open-funding-transfer-modal {:left 2} "role" {:dex "xyz"}]]]
             ((funding-runtime/lazy-action-handler :open-funding-transfer-modal)
              {} {:left 2} "role" {:dex "xyz"})))
      (is (= [[:effects/load-funding-module-then-dispatch [:actions/set-funding-modal :deposit]]]
             ((funding-runtime/lazy-action-handler :set-funding-modal) {} :deposit)))
      (finally (restore!)))))

(deftest redispatch-loads-the-module-then-dispatches-the-action-once-test
  (async done
    (let [{:keys [attempts dispatched toasts restore!]} (stub-module! {} [:ok])
          store (atom {})
          action [:actions/open-funding-deposit-modal {:left 1} "deposit"]]
      (-> (funding-runtime/load-funding-module-then-dispatch nil store action)
          (.then (fn [_]
                   (is (= 1 @attempts))
                   (is (= [[store [action]]] @dispatched))
                   (is (= [] @toasts))))
          (.catch (fn [e] (is false (str "unexpected rejection: " e))))
          (.finally (fn [] (restore!) (done)))))))

(deftest redispatch-refuses-actions-outside-the-funding-module-test
  (async done
    (let [{:keys [attempts dispatched restore!]} (stub-module! {} [:ok])]
      (-> (funding-runtime/load-funding-module-then-dispatch nil (atom {}) [:actions/submit-order])
          (.then (fn [_]
                   (-> (funding-runtime/load-funding-module-then-dispatch nil (atom {}) :not-an-action)
                       (.then (fn [_]
                                (is (= 0 @attempts))
                                (is (= [] @dispatched)))))))
          (.catch (fn [e] (is false (str "unexpected rejection: " e))))
          (.finally (fn [] (restore!) (done)))))))

(deftest failed-load-toasts-and-the-next-dispatch-retries-test
  (async done
    (let [{:keys [attempts dispatched toasts restore!]} (stub-module! {} [:fail :ok])
          store (atom {})
          action [:actions/open-funding-withdraw-modal nil nil]]
      (-> (funding-runtime/load-funding-module-then-dispatch nil store action)
          (.then (fn [_]
                   (testing "a failed load dispatches nothing and tells the user"
                     (is (= [] @dispatched))
                     (is (= [[store :error funding-runtime/load-failed-message]] @toasts)))
                   (funding-runtime/load-funding-module-then-dispatch nil store action)))
          (.then (fn [_]
                   (is (= 2 @attempts))
                   (is (= [[store [action]]] @dispatched))))
          (.catch (fn [e] (is false (str "unexpected rejection: " e))))
          (.finally (fn [] (restore!) (done)))))))

(deftest redispatched-action-error-is-not-reported-as-a-load-failure-test
  (async done
    (let [{:keys [dispatched toasts restore!]} (stub-module! {} [:ok])
          orig-dispatch nxr/dispatch
          store (atom {})
          action [:actions/open-funding-deposit-modal nil nil]]
      (set! nxr/dispatch (fn [store* _ actions]
                           (swap! dispatched conj [store* actions])
                           (throw (js/Error. "handler bug"))))
      (-> (funding-runtime/load-funding-module-then-dispatch nil store action)
          (.then (fn [_] (is false "a handler error must reject")))
          (.catch (fn [e]
                    (is (= "handler bug" (.-message e)))
                    (is (= [[store [action]]] @dispatched))
                    (is (= [] @toasts) "no connection toast for a code error")))
          (.finally (fn []
                      (set! nxr/dispatch orig-dispatch)
                      (restore!)
                      (done)))))))

(deftest lazy-effect-handler-rejection-propagates-after-a-cold-load-test
  (async done
    (let [{:keys [restore!]}
          (stub-module! {:effect-handlers {:api-submit-funding-send
                                           (fn [& _] (js/Promise.reject (js/Error. "rejected by exchange")))}}
                        [:ok])]
      (-> ((funding-runtime/lazy-effect-handler :api-submit-funding-send) nil (atom {}) {})
          (.then (fn [_] (is false "the submit rejection must reach the caller")))
          (.catch (fn [e] (is (= "rejected by exchange" (.-message e)))))
          (.finally (fn [] (restore!) (done)))))))

(deftest lazy-effect-loads-the-module-before-running-test
  (async done
    (let [calls (atom [])
          {:keys [attempts restore!]}
          (stub-module! {:effect-handlers {:fetch-hyperevm-in-flight-receipt
                                           (fn [ctx store owner tx-hash]
                                             (swap! calls conj [ctx store owner tx-hash])
                                             :ran)}}
                        [:ok])
          store (atom {})
          handler (funding-runtime/lazy-effect-handler :fetch-hyperevm-in-flight-receipt)]
      (-> (handler nil store "0xowner" "0xhash")
          (.then (fn [result]
                   (is (= :ran result))
                   (is (= 1 @attempts))
                   (is (= [[nil store "0xowner" "0xhash"]] @calls))
                   (is (= :ran (handler nil store "0xowner" "0xhash"))
                       "once loaded the handler runs synchronously")
                   (is (= 1 @attempts))))
          (.catch (fn [e] (is false (str "unexpected rejection: " e))))
          (.finally (fn [] (restore!) (done)))))))

(deftest lazy-effect-after-failed-load-runs-nothing-test
  (async done
    (let [calls (atom [])
          {:keys [restore!]}
          (stub-module! {:effect-handlers {:wallet-watch-asset (fn [& args] (swap! calls conj args))}}
                        [:fail])]
      (-> ((funding-runtime/lazy-effect-handler :wallet-watch-asset) nil (atom {}) {})
          (.then (fn [result]
                   (is (nil? result))
                   (is (= [] @calls))))
          (.catch (fn [e] (is false (str "unexpected rejection: " e))))
          (.finally (fn [] (restore!) (done)))))))

(deftest capacity-refresh-index-is-nil-until-the-module-loads-test
  (let [{:keys [restore!]} (stub-module! {:transfer-capacity-refresh-index (fn [_ now-ms] [:index now-ms])}
                                         [])]
    (try
      (is (nil? (funding-runtime/transfer-capacity-refresh-index {} 5)))
      (funding-modules/load-funding-module!)
      (is (= [:index 5] (funding-runtime/transfer-capacity-refresh-index {} 5)))
      (finally (restore!)))))

(deftest load-funding-module-shares-one-load-and-forgets-a-failure-test
  (async done
    (let [loads (atom 0)
          rejecting? (atom true)
          loaded? (atom false)
          orig-resolved funding-modules/resolved-exports
          orig-load loader/load
          restore! (fn []
                     (set! funding-modules/resolved-exports orig-resolved)
                     (set! loader/load orig-load)
                     (funding-modules/reset-funding-module-state!))]
      (funding-modules/reset-funding-module-state!)
      (set! funding-modules/resolved-exports (fn [] (when @loaded? {:ready true})))
      (set! loader/load (fn [_]
                          (swap! loads inc)
                          (if @rejecting?
                            (js/Promise.reject (js/Error. "offline"))
                            (do (reset! loaded? true)
                                (js/Promise.resolve nil)))))
      (let [first-load (funding-modules/load-funding-module!)
            second-load (funding-modules/load-funding-module!)]
        (is (identical? first-load second-load) "concurrent calls share one load")
        (-> first-load
            (.then (fn [_] (is false "the first load fails")))
            (.catch (fn [_]
                      (is (= 1 @loads))
                      (reset! rejecting? false)
                      (funding-modules/load-funding-module!)))
            (.then (fn [exports]
                     (is (= 2 @loads) "a failed load is retried")
                     (is (= {:ready true} exports))))
            (.finally (fn []
                        (after-tasks (fn [] (restore!) (done))))))))))
