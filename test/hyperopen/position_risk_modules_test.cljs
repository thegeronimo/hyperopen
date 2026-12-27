(ns hyperopen.position-risk-modules-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [goog.object :as gobj]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk-modules :as modules]
            [shadow.loader :as loader]))

(defn- export-start!
  [start!]
  (if start!
    (js/goog.exportSymbol "hyperopen.position_risk.module.start" start!)
    (some-> (gobj/getValueByKeys js/globalThis "hyperopen" "position_risk")
            (gobj/remove "module"))))

(defn- with-fake-loader
  "Runs `f` with a hand-driven idle callback, timers and loader. `outcomes`
  are the results of successive loads, `:ok` or `:fail`."
  [outcomes f done]
  (let [idle* (atom [])
        timers* (atom [])
        loads* (atom [])
        started* (atom [])
        outcomes* (atom outcomes)
        orig-idle platform/schedule-idle-or-timeout!
        orig-timeout platform/set-timeout!
        orig-load loader/load]
    (modules/reset-position-risk-module-state!)
    (export-start! nil)
    (set! platform/schedule-idle-or-timeout! (fn [g ms] (swap! idle* conj [g ms])))
    (set! platform/set-timeout! (fn [g ms] (swap! timers* conj [g ms])))
    (set! loader/load (fn [module-name]
                        (swap! loads* conj module-name)
                        (let [[outcome] @outcomes*]
                          (swap! outcomes* rest)
                          (if (= :ok outcome)
                            (do (export-start! #(swap! started* conj %))
                                (js/Promise.resolve nil))
                            (js/Promise.reject (js/Error. "offline"))))))
    (-> (f {:idle* idle* :timers* timers* :loads* loads* :started* started*})
        (.catch (fn [error] (is (nil? error))))
        (.finally (fn []
                    (set! platform/schedule-idle-or-timeout! orig-idle)
                    (set! platform/set-timeout! orig-timeout)
                    (set! loader/load orig-load)
                    (modules/reset-position-risk-module-state!)
                    (export-start! nil)
                    (done))))))

(defn- run-first! [calls*]
  (let [[[g] & _] @calls*]
    (swap! calls* (comp vec rest))
    (g)))

(deftest the-runtime-loads-when-idle-and-starts-once-test
  (async done
    (with-fake-loader
      [:ok]
      (fn [{:keys [idle* timers* loads* started*]}]
        (modules/start-when-idle! :store)
        (is (= [modules/idle-timeout-ms] (map second @idle*)))
        (is (empty? @loads*))
        (-> (run-first! idle*)
            (.then (fn [_]
                     (is (= ["position_risk"] @loads*))
                     (is (= [:store] @started*))
                     (modules/start-when-idle! :store)
                     (run-first! idle*)))
            (.then (fn [_]
                     (is (= ["position_risk"] @loads*))
                     (is (= [:store] @started*))
                     (is (empty? @timers*))))))
      done)))

(deftest a-failed-load-is-tried-again-five-minutes-later-test
  (async done
    (with-fake-loader
      [:fail :fail :ok]
      (fn [{:keys [idle* timers* loads* started*]}]
        (modules/start-when-idle! :store)
        (-> (run-first! idle*)
            (.then (fn [_]
                     (is (= [300000] (map second @timers*)))
                     (is (empty? @started*))
                     (run-first! timers*)))
            (.then (fn [_]
                     (is (= [300000] (map second @timers*)))
                     (run-first! timers*)))
            (.then (fn [_]
                     (is (= 3 (count @loads*)))
                     (is (= [:store] @started*))
                     (is (empty? @timers*))))))
      done)))
