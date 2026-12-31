(ns hyperopen.release.infrastructure.checker-test
  (:require [cljs.test :refer-macros [async deftest is testing use-fixtures]]
            [hyperopen.platform :as platform]
            [hyperopen.release.check :as check]
            [hyperopen.release.infrastructure.checker :as checker]))

(def ^:private running
  {:sha "aaaaaaa1" :deployed-at "2026-12-31T10:00:00Z" :env "prod"})

(def ^:private live-metadata
  {:build {:sha "bbbbbbb2" :deployedAt "2026-12-31T11:00:00Z" :env "prod"}})

(def ^:private originals (atom nil))
(def ^:private timers (atom nil))

(use-fixtures :each
  {:before (fn []
             (reset! originals [platform/set-interval! platform/clear-interval!
                                platform/set-timeout! platform/clear-timeout!])
             (reset! timers {:intervals {} :timeouts {} :next-id 0}))
   :after (fn []
            (checker/uninstall-release-checks!)
            (let [[set-interval clear-interval set-timeout clear-timeout] @originals]
              (set! platform/set-interval! set-interval)
              (set! platform/clear-interval! clear-interval)
              (set! platform/set-timeout! set-timeout)
              (set! platform/clear-timeout! clear-timeout)))})

(defn- fake-timers! []
  (let [add! (fn [kind]
               (fn [f ms]
                 (let [id (:next-id (swap! timers update :next-id inc))]
                   (swap! timers assoc-in [kind id] {:f f :ms ms})
                   id)))
        remove! (fn [kind] (fn [id] (swap! timers update kind dissoc id)))]
    (set! platform/set-interval! (add! :intervals))
    (set! platform/clear-interval! (remove! :intervals))
    (set! platform/set-timeout! (add! :timeouts))
    (set! platform/clear-timeout! (remove! :timeouts))))

(defn- fake-document [hidden?]
  (let [listeners (atom [])
        doc #js {:hidden hidden?}]
    (set! (.-addEventListener doc) (fn [t f] (swap! listeners conj [t f])))
    (set! (.-removeEventListener doc) (fn [t f] (swap! listeners #(vec (remove #{[t f]} %)))))
    {:doc doc :listeners listeners}))

(defn- new-store []
  (atom {:release check/default-release-state}))

(defn- check-with [store answer]
  (checker/check-release! store {:build running
                                 :now-ms-fn (constantly 1000)
                                 :fetch-metadata! answer}))

(deftest a-later-live-release-is-found-test
  (async done
    (let [store (new-store)
          answer (check-with store #(js/Promise.resolve live-metadata))]
      (is (true? (get-in @store [:release :check :checking?])))
      (.then answer
             (fn [_]
               (let [state (get-in @store check/check-path)]
                 (is (= :newer (check/verdict running state)))
                 (is (false? (:checking? state)))
                 (is (= 1000 (:checked-at-ms state))))
               (done))))))

(deftest what-is-not-release-metadata-fails-the-check-test
  (async done
    (let [answers [#(js/Promise.resolve {:title "the home page"})
                   #(js/Promise.reject (js/Error. "offline"))
                   #(throw (js/Error. "no fetch here"))]]
      (-> (js/Promise.all
           (to-array
            (for [answer answers]
              (let [store (new-store)]
                (.then (check-with store answer)
                       #(check/verdict running (get-in @store check/check-path)))))))
          (.then (fn [verdicts]
                   (is (= [:failed :failed :failed] (vec verdicts)))
                   (done)))))))

(deftest a-site-that-never-answers-fails-the-check-test
  (async done
    (fake-timers!)
    (let [store (new-store)
          answer (check-with store #(js/Promise. (fn [_ _])))
          [{:keys [f ms]}] (vals (:timeouts @timers))]
      (is (= checker/answer-limit-ms ms))
      (f)
      (.then answer
             (fn [_]
               (is (= :failed (check/verdict running (get-in @store check/check-path))))
               (is (false? (get-in @store [:release :check :checking?])))
               (done))))))

(deftest nothing-is-asked-for-a-development-build-or-too-soon-test
  (let [asked (atom 0)
        store (new-store)
        ask! (fn [build now-ms]
               (checker/check-release! store {:build build
                                              :now-ms-fn (constantly now-ms)
                                              :fetch-metadata! #(do (swap! asked inc)
                                                                    (js/Promise. (fn [_ _])))}))]
    (fake-timers!)
    (ask! (assoc running :env "dev") 1000)
    (ask! nil 1000)
    (is (= 0 @asked))
    (ask! running 1000)
    (ask! running 2000)
    (is (= 1 @asked))
    (ask! running 61000)
    (is (= 2 @asked))))

(deftest checks-run-while-the-page-is-visible-test
  (fake-timers!)
  (let [asked (atom 0)
        {:keys [doc listeners]} (fake-document false)
        install! #(checker/install-release-checks! {:store (new-store) :document doc :build running
                                                    :check! (fn [_] (swap! asked inc))})
        run-all! (fn [kind] (doseq [{:keys [f]} (vals (get @timers kind))] (f)))]
    (install!)
    (is (= 0 @asked) "installing alone asks nothing")
    (is (= [checker/check-interval-ms] (map :ms (vals (:intervals @timers)))))
    (run-all! :timeouts)
    (run-all! :intervals)
    (doseq [[_ f] @listeners] (f))
    (is (= 3 @asked))
    (set! (.-hidden doc) true)
    (run-all! :intervals)
    (doseq [[_ f] @listeners] (f))
    (is (= 3 @asked) "a hidden page asks nothing")
    (testing "a reinstall replaces the timers and the listener"
      (install!)
      (is (= 1 (count @listeners) (count (:intervals @timers)) (count (:timeouts @timers)))))))

(deftest a-development-build-installs-nothing-test
  (fake-timers!)
  (let [{:keys [doc listeners]} (fake-document false)]
    (checker/install-release-checks! {:store (new-store) :document doc :build (assoc running :env "dev")})
    (is (empty? @listeners))
    (is (empty? (:intervals @timers)))))
