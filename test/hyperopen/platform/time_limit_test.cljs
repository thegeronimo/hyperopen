(ns hyperopen.platform.time-limit-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform :as platform]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.test-support.async :as async-support]))

(def ^:private minute-ms 60000)

(deftest the-computer-slept-when-a-step-took-too-long-test
  (is (false? (time-limit/interrupted? 1000 1000)))
  (is (false? (time-limit/interrupted? 1000 (+ 1000 (* 5 minute-ms)))))
  (is (true? (time-limit/interrupted? 1000 (+ 1001 (* 5 minute-ms)))))
  (is (false? (time-limit/interrupted? 1000 0)) "a clock that was set back proves nothing"))

(defn- sends-at!
  "What becomes of requests sent at `minutes` after the press."
  [minutes]
  (let [now-ms (atom 0)
        sent (atom [])
        send! (time-limit/in-one-go (fn [& args]
                                      (swap! sent conj args)
                                      (js/Promise.resolve :answer))
                                    #(deref now-ms))]
    (-> (reduce (fn [chain minute]
                  (.then chain
                         (fn [outcomes]
                           (reset! now-ms (* minute minute-ms))
                           (.then (send! :request minute)
                                  #(conj outcomes %)
                                  #(conj outcomes (select-keys (ex-data %) [:delivery :reason]))))))
                (js/Promise.resolve [])
                minutes)
        (.then (fn [outcomes] {:outcomes outcomes :sent @sent})))))

(deftest requests-of-one-press-follow-each-other-or-are-not-sent-test
  (async done
    (let [held-back {:delivery :not-sent :reason :interrupted}]
      (-> (sends-at! [1 5 9 14])
          (.then (fn [{:keys [outcomes sent]}]
                   (testing "each within five minutes of the one before, however long the whole takes"
                     (is (= [:answer :answer :answer :answer] outcomes))
                     (is (= [[:request 1] [:request 5] [:request 9] [:request 14]] sent)))
                   (sends-at! [1 7 8 9])))
          (.then (fn [{:keys [outcomes sent]}]
                   (testing "after a long pause none of the rest"
                     (is (= [:answer held-back held-back held-back] outcomes))
                     (is (= [[:request 1]] sent)))
                   (sends-at! [6])))
          (.then (fn [{:keys [outcomes]}]
                   (is (= [held-back] outcomes) "the first one must follow the press")
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(defn- with-timers!
  "Runs `f` with an atom of the timers that are set, a map from id to [callback ms], and puts
  the real ones back when its promise has settled."
  [f]
  (let [timers (atom {})
        set-timeout! platform/set-timeout!
        clear-timeout! platform/clear-timeout!]
    (set! platform/set-timeout! (fn [callback ms]
                                  (let [id (inc (count @timers))]
                                    (swap! timers assoc id [callback ms])
                                    id)))
    (set! platform/clear-timeout! (fn [id] (swap! timers dissoc id) nil))
    (.finally (f timers)
              (fn []
                (set! platform/set-timeout! set-timeout!)
                (set! platform/clear-timeout! clear-timeout!)))))

(deftest a-promise-has-until-its-limit-test
  (async done
    (let [outcome-of (fn [promise]
                       (.then (time-limit/within 1000 "too late" promise)
                              #(vector :value %)
                              #(vector :error (.-message %))))]
      (-> (with-timers!
           (fn [timers]
             (-> (outcome-of (js/Promise.resolve 5))
                 (.then (fn [outcome]
                          (is (= [:value 5] outcome))
                          (is (= {} @timers) "no timer is left behind")
                          (outcome-of (js/Promise.reject (js/Error. "refused")))))
                 (.then (fn [outcome]
                          (is (= [:error "refused"] outcome))
                          (is (= {} @timers))
                          (let [waiting (outcome-of (js/Promise. (fn [_ _] nil)))
                                [[ring! ms]] (vals @timers)]
                            (is (= 1000 ms))
                            (ring!)
                            waiting)))
                 (.then (fn [outcome]
                          (is (= [:error "too late"] outcome)))))))
          (.then (fn [_] (done)))
          (.catch (async-support/unexpected-error done))))))
