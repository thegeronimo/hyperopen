(ns hyperopen.route-modules-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [shadow.loader :as loader]
            [hyperopen.route-modules :as route-modules]))

(deftest route-module-id-maps-non-trade-routes-test
  (is (nil? (route-modules/route-module-id "/trade")))
  (is (nil? (route-modules/route-module-id "/trade/HYPE")))
  (is (= :portfolio (route-modules/route-module-id "/portfolio")))
  (is (= :portfolio-optimizer (route-modules/route-module-id "/portfolio/optimize")))
  (is (= :portfolio-optimizer (route-modules/route-module-id "/portfolio/optimize/new")))
  (is (= :portfolio-optimizer (route-modules/route-module-id "/portfolio/optimize/scn_01")))
  (is (= :portfolio-optimizer (route-modules/route-module-id "/portfolio/optimize/draft/tear-sheet")))
  (is (= :portfolio
         (route-modules/route-module-id "/portfolio/trader/0x1234567890abcdef1234567890abcdef12345678")))
  (is (= :leaderboard (route-modules/route-module-id "/leaderboard")))
  (is (= :funding-comparison (route-modules/route-module-id "/funding-comparison")))
  (is (= :staking (route-modules/route-module-id "/staking")))
  (is (= :referrals (route-modules/route-module-id "/referrals")))
  (is (= :referrals (route-modules/route-module-id "/join/ABC123")))
  (is (= :api-wallets (route-modules/route-module-id "/api")))
  (is (= :subaccounts (route-modules/route-module-id "/subAccounts")))
  (is (= :subaccounts (route-modules/route-module-id "/subaccounts")))
  (is (= :vaults (route-modules/route-module-id "/vaults")))
  (is (nil? (route-modules/route-module-id "/portfoliox")))
  (is (= :vaults
         (route-modules/route-module-id "/vaults/0x1234567890abcdef1234567890abcdef12345678"))))

(deftest route-module-state-helpers-track-loading-loaded-and-failure-test
  (let [state {:route-modules (route-modules/default-state)}
        loading-state (route-modules/mark-route-module-loading state "/portfolio")
        loaded-state (route-modules/mark-route-module-loaded loading-state :portfolio)
        failed-state (route-modules/mark-route-module-failed state :staking (js/Error. "boom"))]
    (is (= :portfolio (get-in loading-state [:route-modules :loading])))
    (is (true? (route-modules/route-loading? loading-state "/portfolio")))
    (is (= #{:portfolio} (get-in loaded-state [:route-modules :loaded])))
    (is (= "boom" (route-modules/route-error failed-state "/staking")))))

(deftest route-ready-requires-a-resolved-exported-view-test
  (with-redefs [route-modules/resolved-route-view (fn [_module-id] nil)
                hyperopen.route-modules/resolve-module-view
                (fn [module-id]
                  (when (= module-id :vaults)
                    {:list nil
                     :detail nil}))]
    (is (false? (route-modules/route-ready? {:route-modules {:loaded #{:vaults}}}
                                            "/vaults")))))

(deftest load-route-module-restores-vault-preview-only-for-list-route-test
  (async done
    (let [store (atom {:route-modules (route-modules/default-state)})
          restore-calls (atom [])]
      (with-redefs [hyperopen.route-modules/load-shadow-module!
                    (fn [_module-id]
                      (.resolve js/Promise :vaults))
                    route-modules/resolved-route-view (fn [_module-id] nil)
                    hyperopen.route-modules/resolve-module-view
                    (fn [module-id]
                      (when (= module-id :vaults)
                        {:list (fn [_state] [:div "list"])
                         :detail (fn [_state] [:div "detail"])}))
                    hyperopen.route-modules/maybe-restore-vaults-list-preview!
                    (fn [store-arg path]
                      (swap! restore-calls conj [store-arg path]))]
        (-> (route-modules/load-route-module! store "/vaults")
            (.then (fn [_]
                     (is (= [[store "/vaults"]] @restore-calls))
                     (reset! restore-calls [])
                     (-> (route-modules/load-route-module! store "/vaults/0x1234567890abcdef1234567890abcdef12345678")
                         (.then (fn [_]
                                  (is (= [] @restore-calls))
                                  (done)))
                         (.catch (fn [err]
                                   (is false (str "unexpected detail-route module load failure: " err))
                                   (done))))))
            (.catch (fn [err]
                      (is false (str "unexpected list-route module load failure: " err))
                      (done))))))))

(deftest route-ready-requires-a-resolved-route-runtime-test
  (with-redefs [route-modules/resolved-route-view
                (fn [_module-id]
                  (fn [_state] [:div "optimizer"]))
                hyperopen.route-modules/cached-or-exported-route-runtime-exports
                (fn [_module-id] nil)]
    (is (false? (route-modules/route-ready? {:route-modules {:loaded #{:portfolio-optimizer}}}
                                            "/portfolio/optimize")))
    (is (true? (route-modules/route-ready? {:route-modules {:loaded #{:portfolio}}}
                                           "/portfolio"))
        "the portfolio page does not wait for the optimizer runtime")))

(deftest lazy-route-action-leaf-deps-invoke-loaded-route-runtime-handlers-test
  (let [action-handler (fn [state payload]
                         [:handled state payload])]
    (with-redefs [route-modules/resolved-route-runtime-action-deps
                  (fn [module-id]
                    (is (= :portfolio-optimizer module-id))
                    {:portfolio-optimizer
                     {:run-portfolio-optimizer action-handler}})]
      (let [wrapped-handler
            (get-in (route-modules/lazy-route-action-leaf-deps
                     :portfolio-optimizer
                     :portfolio-optimizer
                     [:run-portfolio-optimizer])
                    [:portfolio-optimizer :run-portfolio-optimizer])]
        (is (= [:handled :state :payload]
               (wrapped-handler :state :payload)))))))

(deftest lazy-route-effect-leaf-deps-load-route-module-before-invoking-handler-test
  (let [wrapped-handler
        (get-in (route-modules/lazy-route-effect-leaf-deps
                 :runtime
                 :vaults
                 :api
                 [:api-fetch-vault-index])
                [:api :api-fetch-vault-index])]
    (is (fn? wrapped-handler))))

(deftest dispatch-route-actions-after-load-loads-module-before-dispatch-test
  (async done
    (let [store (atom {:route-modules (route-modules/default-state)})
          calls (atom [])]
      (with-redefs [hyperopen.route-modules/route-module-id
                    (fn [path]
                      (is (= "/portfolio" path))
                      :portfolio)
                    hyperopen.route-modules/route-module-ready?
                    (fn [module-id]
                      (is (= :portfolio module-id))
                      false)
                    hyperopen.route-modules/load-route-module!
                    (fn [store-arg path]
                      (swap! calls conj [:load store-arg path])
                      (.resolve js/Promise :loaded))]
        (-> (route-modules/dispatch-route-actions-after-load!
             store
             (fn [store-arg ctx actions]
               (swap! calls conj [:dispatch store-arg ctx actions]))
             "/portfolio"
             [[:actions/run-portfolio-optimizer]])
            (.then (fn [_]
                     (is (= [[:load store "/portfolio"]
                             [:dispatch store nil [[:actions/run-portfolio-optimizer]]]]
                            @calls))
                     (done)))
            (.catch (fn [err]
                      (is false (str "unexpected dispatch-after-load failure: " err))
                      (done))))))))

(defn- with-fake-loader
  "Runs `f` with the files in `loaded` in place and `failing` ones that cannot
   be fetched. Files in `held` arrive when `f` calls `arrive!`. Like the real
   loader, it never answers for a file whose parent failed, and answers callers
   in the order they asked. `asked*` has the files asked for. Pages count as not
   loaded yet, also those that other tests require."
  [{:keys [loaded failing held]} f done]
  (let [loaded* (atom (set loaded))
        failing* (atom (set failing))
        waiting* (atom {})
        asked* (atom [])
        arrive! (fn [module-name]
                  (swap! loaded* conj module-name)
                  (doseq [answer! (get @waiting* module-name)]
                    (answer! nil)))
        original-loaded? loader/loaded?
        original-load loader/load
        original-ready? hyperopen.route-modules/route-module-ready?]
    (set! hyperopen.route-modules/route-module-ready? (constantly false))
    (set! loader/loaded? (fn [module-name] (contains? @loaded* module-name)))
    (set! loader/load (fn [module-name]
                        (swap! asked* conj module-name)
                        (cond
                          (contains? @failing* module-name)
                          (js/Promise.reject (js/Error. (str module-name " is offline")))

                          (and (= "portfolio_optimizer_route" module-name)
                               (contains? @failing* "portfolio_route"))
                          (js/Promise. (fn [_ _] nil))

                          (contains? held module-name)
                          (js/Promise. (fn [resolve _]
                                         (swap! waiting* update module-name
                                                (fnil conj []) resolve)))

                          :else
                          (do (swap! loaded* conj module-name)
                              (js/Promise.resolve nil)))))
    (-> (f {:asked* asked* :failing* failing* :arrive! arrive!})
        (.catch (fn [error] (is (nil? error))))
        (.finally (fn []
                    (set! loader/loaded? original-loaded?)
                    (set! loader/load original-load)
                    (set! hyperopen.route-modules/route-module-ready? original-ready?)
                    (done))))))

(deftest the-optimizer-file-is-asked-for-together-with-the-portfolio-file-test
  (async done
    (with-fake-loader
      {}
      (fn [{:keys [asked*]}]
        (let [loaded (#'route-modules/load-shadow-module! :portfolio-optimizer)]
          (is (= ["portfolio_route" "portfolio_optimizer_route"] @asked*)
              "both, before anything has arrived")
          (-> loaded
              (.then (fn [_]
                       (#'route-modules/load-shadow-module! :portfolio-optimizer)))
              (.then (fn [_]
                       (is (= 2 (count @asked*)) "nothing is asked for twice"))))))
      done)))

(deftest the-optimizer-asks-only-for-its-own-file-from-the-portfolio-page-test
  (async done
    (with-fake-loader
      {:loaded ["portfolio_route"]}
      (fn [{:keys [asked*]}]
        (.then (#'route-modules/load-shadow-module! :portfolio-optimizer)
               (fn [_]
                 (is (= ["portfolio_optimizer_route"] @asked*)))))
      done)))

(defn- answer-within-a-second
  [promise]
  (js/Promise.race
   #js [promise
        (js/Promise. (fn [_ reject]
                       (js/setTimeout #(reject (js/Error. "still waiting")) 1000)))]))

(defn- error-after-failure
  [failing]
  (let [store (atom {:route-modules (route-modules/default-state)})]
    (.then (answer-within-a-second
            (route-modules/load-route-module! store "/portfolio/optimize"))
           (fn [_] (is false "the page must not count as loaded"))
           (fn [_]
             (is (false? (route-modules/route-loading? @store "/portfolio/optimize")))
             (is (= (str failing " is offline")
                    (route-modules/route-error @store "/portfolio/optimize")))))))

(deftest the-optimizer-page-reports-a-portfolio-file-that-cannot-be-fetched-test
  (async done
    (with-fake-loader
      {:failing #{"portfolio_route"}}
      (fn [_loader]
        (error-after-failure "portfolio_route"))
      done)))

(deftest the-optimizer-page-reports-an-optimizer-file-that-cannot-be-fetched-test
  (async done
    (with-fake-loader
      {:failing #{"portfolio_optimizer_route"}}
      (fn [_loader]
        (error-after-failure "portfolio_optimizer_route"))
      done)))

(deftest retry-asks-for-both-files-again-test
  (async done
    (with-fake-loader
      {:failing #{"portfolio_route"}}
      (fn [{:keys [asked* failing*]}]
        (-> (answer-within-a-second
             (#'route-modules/load-shadow-module! :portfolio-optimizer))
            (.then (fn [_] (is false "the Portfolio file is missing"))
                   (fn [_]
                     (reset! asked* [])
                     (reset! failing* #{})
                     (answer-within-a-second
                      (#'route-modules/load-shadow-module! :portfolio-optimizer))))
            (.then (fn [_]
                     (is (= ["portfolio_route" "portfolio_optimizer_route"] @asked*))))))
      done)))

(deftest the-optimizer-file-answers-callers-in-the-order-they-asked-test
  (async done
    (with-fake-loader
      {:held #{"portfolio_route" "portfolio_optimizer_route"}}
      (fn [{:keys [arrive!]}]
        (let [answered* (atom [])
              ask! (fn [caller]
                     (.then (#'route-modules/load-shadow-module! :portfolio-optimizer)
                            (fn [_] (swap! answered* conj caller))))
              before-both-files (ask! :before-both-files)]
          (arrive! "portfolio_route")
          (-> (js/Promise. (fn [resolve _] (js/setTimeout resolve 0)))
              (.then (fn [_]
                       (let [between-the-files (ask! :between-the-files)]
                         (is (= [] @answered*))
                         (arrive! "portfolio_optimizer_route")
                         (js/Promise.all #js [before-both-files between-the-files]))))
              (.then (fn [_]
                       (is (= [:before-both-files :between-the-files] @answered*)))))))
      done)))
