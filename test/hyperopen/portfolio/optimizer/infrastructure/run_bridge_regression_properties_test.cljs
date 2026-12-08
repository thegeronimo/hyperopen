(ns hyperopen.portfolio.optimizer.infrastructure.run-bridge-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.infrastructure.run-bridge :as run-bridge]
            [hyperopen.portfolio.optimizer.infrastructure.worker-client :as worker-client]))

(defn- fake-worker
  [index]
  (let [posted (atom [])
        listeners (atom [])
        terminated? (atom false)
        worker #js {}]
    (set! (.-postMessage worker)
          (fn [message]
            (swap! posted conj (js->clj message :keywordize-keys true))))
    (set! (.-addEventListener worker)
          (fn [event-name handler]
            (swap! listeners conj [event-name handler])))
    (set! (.-terminate worker)
          (fn []
            (reset! terminated? true)))
    {:index index
     :worker worker
     :posted posted
     :listeners listeners
     :terminated? terminated?}))

(defn- emit!
  [{:keys [listeners]} event-name attrs]
  (doseq [[registered handler] @listeners
          :when (= event-name registered)]
    (handler (clj->js attrs))))

(def ^:private run-gen
  (gen/hash-map :mode (gen/elements [:ok :no-worker :error-event :messageerror-event])
                :stale-error? gen/boolean))

(def ^:private expected-error-code
  {:no-worker :optimizer-worker-unavailable
   :error-event :optimizer-worker-error
   :messageerror-event :optimizer-worker-message-error})

(defn- run-state
  [store]
  (get-in @store [:portfolio :optimizer :run-state]))

(defn- run-state-matches-mode?
  [state run-id mode]
  (and (= run-id (:run-id state))
       (if (= :ok mode)
         (and (= :running (:status state)) (nil? (:error state)))
         (and (= :failed (:status state))
              (= (expected-error-code mode) (get-in state [:error :code]))))))

(defn- start-run!
  [controller workers mode-ref index {:keys [mode]}]
  (reset! mode-ref mode)
  (let [run-id (str "run-" index)
        created-before (count @workers)]
    (run-bridge/request-run! {:controller controller
                              :request {:scenario-id "scenario-1"}
                              :request-signature {:seed index}
                              :run-id run-id
                              :computed-at-ms (* 100 (inc index))})
    {:run-id run-id
     :current (when (> (count @workers) created-before) (peek @workers))
     :previous (subvec @workers 0 created-before)}))

(defn- fire-own-failure!
  [current mode]
  (case mode
    :error-event (emit! current "error" {:message "Worker script failed."})
    :messageerror-event (emit! current "messageerror" {:message "Unclonable payload."})
    nil))

(defn- fire-stale-errors!
  [previous]
  (doseq [worker previous]
    (emit! worker "error" {:message "Stale worker failed."})
    (emit! worker "messageerror" {:message "Stale worker message failed."})))

(defn- run-sequence-holds?
  [runs]
  (let [workers (atom [])
        mode-ref (atom :ok)
        store (atom {:portfolio {:optimizer {:run-state {:status :idle}}}})
        controller (run-bridge/make-controller {:store store})]
    (with-redefs [worker-client/make-worker!
                  (fn
                    ([] nil)
                    ([_url]
                     (when-not (= :no-worker @mode-ref)
                       (let [worker (fake-worker (count @workers))]
                         (swap! workers conj worker)
                         (:worker worker)))))]
      (every?
       true?
       (map-indexed
        (fn [index {:keys [mode stale-error?] :as run}]
          (let [{:keys [run-id current previous]} (start-run! controller workers mode-ref index run)
                _ (fire-own-failure! current mode)
                settled (run-state store)
                _ (when stale-error? (fire-stale-errors! previous))]
            (and (run-state-matches-mode? settled run-id mode)
                 (= settled (run-state store))
                 (every? #(deref (:terminated? %)) previous)
                 (if (= :no-worker mode)
                   (nil? current)
                   (and (some? current)
                        (not @(:terminated? current))
                        (= [run-id] (mapv :id @(:posted current))))))))
        runs)))))

(deftest every-run-ends-on-a-fresh-worker-or-a-terminal-failure-never-stuck-running-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [runs (gen/vector run-gen 1 6)]
                  (run-sequence-holds? runs)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

