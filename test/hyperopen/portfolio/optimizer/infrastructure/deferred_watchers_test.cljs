(ns hyperopen.portfolio.optimizer.infrastructure.deferred-watchers-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.portfolio.optimizer.infrastructure.deferred-watchers :as deferred-watchers]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.portfolio.route-runtime-module :as route-runtime-module]))

(use-fixtures :each
  {:before deferred-watchers/reset-for-tests!
   :after (fn []
            (deferred-watchers/reset-for-tests!)
            (deferred-watchers/register-module-installers!
             route-runtime-module/module-installers))})

(def ^:private address
  "0x1111111111111111111111111111111111111111")

(def ^:private optimize-new-path
  "/portfolio/optimize/new")

(defn- touched-draft
  []
  (assoc (optimizer-defaults/default-draft)
         :universe [{:instrument-id "perp:BTC"
                     :market-type :perp
                     :coin "BTC"}]))

(defn- recording-installer
  [calls installer-key]
  (fn [deps]
    (swap! calls conj [installer-key deps])))

(deftest installs-recorded-deps-when-the-module-registers-test
  (let [calls (atom [])
        store (atom {:phase :boot})
        install-draft-watchers! (deferred-watchers/installer :optimizer-draft-watchers)]
    (is (identical? store (install-draft-watchers! {:store store})))
    (swap! store assoc :phase :later)
    (is (empty? @calls) "nothing installs before the module arrives")
    (is (not (deferred-watchers/module-installed?)))
    (deferred-watchers/register-module-installers!
     {:optimizer-draft-watchers (recording-installer calls :optimizer-draft-watchers)
      :working-order-refresh (recording-installer calls :working-order-refresh)})
    (is (deferred-watchers/module-installed?))
    (is (= 1 (count @calls)) "only installers the bootstrap asked for run")
    (let [[installer-key deps] (first @calls)]
      (is (= :optimizer-draft-watchers installer-key))
      (is (identical? store (:store deps)))
      (is (= {:phase :boot} (:baseline-state deps))
          "the baseline is the store value at bootstrap, not at module load"))))

(deftest a-throwing-installer-does-not-stop-the-others-test
  (let [calls (atom [])
        rethrown (atom [])
        store (atom {:phase :boot})]
    (with-redefs [platform/set-timeout! (fn [f _ms]
                                          (try (f) (catch :default e (swap! rethrown conj (.-message e)))))]
      ((deferred-watchers/installer :working-order-refresh) {:store store})
      ((deferred-watchers/installer :optimizer-draft-watchers) {:store store})
      (is (map? (deferred-watchers/register-module-installers!
                 {:working-order-refresh (fn [_] (throw (js/Error. "bad ledger row")))
                  :optimizer-draft-watchers (recording-installer calls :optimizer-draft-watchers)}))
          "registration finishes, so the module's evaluation does too"))
    (is (= [:optimizer-draft-watchers] (mapv first @calls)))
    (is (= ["bad ledger row"] @rethrown) "the error is rethrown in a later task")
    (is (deferred-watchers/module-installed?))))

(deftest installs-at-once-when-the-module-is-already-registered-test
  (let [calls (atom [])
        store (atom {:phase :boot})]
    (deferred-watchers/register-module-installers!
     {:working-order-refresh (recording-installer calls :working-order-refresh)})
    ((deferred-watchers/installer :working-order-refresh) {:store store})
    (is (= [[:working-order-refresh {:store store
                                     :baseline-state {:phase :boot}
                                     :route-baseline-state {:phase :boot}}]]
           @calls))
    ((deferred-watchers/installer :working-order-refresh) {:store store})
    (is (= 2 (count @calls)) "a repeated bootstrap reinstalls")))

(deftest late-install-replays-identity-arrival-since-boot-test
  (let [dispatches (atom [])
        store (atom {:router {:path optimize-new-path}
                     :portfolio {:optimizer {:draft nil}}})
        dispatch! (fn [_store _event actions]
                    (swap! dispatches conj actions))]
    ((deferred-watchers/installer :identity-restore) {:store store :dispatch! dispatch!})
    (swap! store assoc-in [:wallet :address] address)
    (deferred-watchers/register-module-installers!
     {:identity-restore draft-autosave/install-identity-restore-watcher!})
    (is (= [[[:actions/restore-or-preseed-portfolio-optimizer-draft optimize-new-path]]]
           @dispatches))
    (remove-watch store :hyperopen.portfolio.optimizer.infrastructure.draft-autosave/identity-restore)))

(deftest late-install-without-a-transition-since-boot-dispatches-nothing-test
  (let [dispatches (atom [])
        store (atom {:router {:path optimize-new-path}
                     :wallet {:address address}
                     :portfolio {:optimizer {:draft nil}}})
        dispatch! (fn [_store _event actions]
                    (swap! dispatches conj actions))]
    ((deferred-watchers/installer :identity-restore) {:store store :dispatch! dispatch!})
    (deferred-watchers/register-module-installers!
     {:identity-restore draft-autosave/install-identity-restore-watcher!})
    (is (empty? @dispatches))
    (remove-watch store :hyperopen.portfolio.optimizer.infrastructure.draft-autosave/identity-restore)))

(deftest late-install-schedules-autosave-for-a-draft-seeded-before-the-module-test
  (let [scheduled (atom [])
        store (atom {:wallet {:address address}})]
    (draft-autosave/note-persisted! nil)
    ((deferred-watchers/installer :draft-autosave)
     {:store store
      :save-draft! (fn [_ _] (js/Promise.resolve true))
      :set-timeout-fn (fn [f _ms] (swap! scheduled conj f) ::timer)
      :clear-timeout-fn (fn [_id] nil)})
    (swap! store assoc-in [:portfolio :optimizer :draft] (touched-draft))
    (is (empty? @scheduled))
    (deferred-watchers/register-module-installers!
     {:draft-autosave draft-autosave/install-draft-autosave-watcher!})
    (is (= 1 (count @scheduled)) "the seeded draft is saved as if watched from boot")
    (remove-watch store :hyperopen.portfolio.optimizer.infrastructure.draft-autosave/draft-autosave)))

(defn- install-route-gated-watchers!
  [store dispatch!]
  ((deferred-watchers/installer :identity-restore) {:store store :dispatch! dispatch!})
  ((deferred-watchers/installer :holdings-preseed) {:store store :dispatch! dispatch!}))

(defn- register-route-gated-watchers!
  []
  (deferred-watchers/register-module-installers!
   {:identity-restore draft-autosave/install-identity-restore-watcher!
    :holdings-preseed draft-autosave/install-holdings-preseed-watcher!}))

(defn- remove-route-gated-watchers!
  [store]
  (remove-watch store :hyperopen.portfolio.optimizer.infrastructure.draft-autosave/identity-restore)
  (remove-watch store :hyperopen.portfolio.optimizer.infrastructure.draft-autosave/holdings-preseed))

(deftest late-install-ignores-transitions-before-entering-the-optimizer-route-test
  (let [dispatches (atom [])
        store (atom {:router {:path "/trade"}
                     :portfolio {:optimizer {:draft nil}}})
        dispatch! (fn [_store _event actions]
                    (swap! dispatches conj actions))]
    (install-route-gated-watchers! store dispatch!)
    (swap! store assoc-in [:wallet :address] address)
    (swap! store assoc-in [:router :path] optimize-new-path)
    (register-route-gated-watchers!)
    (is (empty? @dispatches)
        "the navigation's own restore covers changes made on another route")
    (remove-route-gated-watchers! store)))

(deftest late-install-replays-identity-arrival-after-entering-the-route-test
  (let [dispatches (atom [])
        store (atom {:router {:path "/trade"}
                     :portfolio {:optimizer {:draft nil}}})
        dispatch! (fn [_store _event actions]
                    (swap! dispatches conj actions))]
    (install-route-gated-watchers! store dispatch!)
    (swap! store assoc-in [:router :path] optimize-new-path)
    (swap! store assoc-in [:wallet :address] address)
    (register-route-gated-watchers!)
    (is (= [[[:actions/restore-or-preseed-portfolio-optimizer-draft optimize-new-path]]]
           @dispatches))
    (remove-route-gated-watchers! store)))

(deftest registration-stops-route-entry-tracking-test
  (let [store (atom {:router {:path "/trade"}})]
    ((deferred-watchers/installer :identity-restore) {:store store})
    (is (= 1 (count (.-watches store))))
    (deferred-watchers/register-module-installers! {})
    (is (empty? (.-watches store)))))
