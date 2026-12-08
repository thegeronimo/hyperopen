(ns hyperopen.strategies.infrastructure.watcher
  "Wakes the Strategies runtime (HO-SPEC-015 section 10). It only dispatches
  `[:actions/strategies-tick]`; the tick action reads the Strategies clock
  and decides what is due.

  - every `tick-interval-ms`, visible or hidden (a hidden tab's timers are
    throttled by the browser, and the tick fires whenever it is allowed),
  - at once when the page becomes visible again,
  - once, through a coalesced microtask, when the persisted sleeves have
    loaded (`[:strategies :ui :persisted?]` turns true) or the dev clock
    `[:strategies :dev :clock-ms]` changes.

  A reinstall replaces the interval, the visibility listener and the store
  watch, so ticks never double."
  (:require [hyperopen.platform :as platform]
            [hyperopen.strategies.contracts :as contracts]))

(def tick-interval-ms 20000)
(def ^:private watch-key ::strategies-watcher)
(def ^:private watcher-path [:strategies :watcher])
(def ^:private persisted-path (conj contracts/ui-path :persisted?))
(def ^:private tick-action [[:actions/strategies-tick]])
(def ^:private load-action [[:actions/strategies-ensure-loaded]])

(defonce ^:private interval-id (atom nil))
(defonce ^:private visibility-listener (atom nil))
(defonce ^:private tick-scheduled? (atom false))

(defn- default-document [] (when (exists? js/document) js/document))

(defn- visible? [doc] (or (nil? doc) (not (.-hidden doc))))

(defn- tick! [{:keys [store dispatch!]}]
  (dispatch! store nil tick-action))

(defn- schedule-tick! [ctx]
  (when (compare-and-set! tick-scheduled? false true)
    (platform/queue-microtask!
     (fn []
       (reset! tick-scheduled? false)
       (tick! ctx)))))

(defn- held-run-ids [state]
  (into #{} (comp (filter :held-step) (map :id)) (vals (get-in state contracts/runs-path))))

(defn- wake-inputs-changed? [old-state new-state]
  (or (and (true? (get-in new-state persisted-path))
           (not (true? (get-in old-state persisted-path))))
      (not= (get-in old-state contracts/dev-clock-path)
            (get-in new-state contracts/dev-clock-path))
      (seq (remove (held-run-ids new-state) (held-run-ids old-state)))))

(defn- install-visibility-listener! [{:keys [document] :as ctx}]
  (when-let [{:keys [doc f]} @visibility-listener]
    (.removeEventListener doc "visibilitychange" f))
  (reset! visibility-listener nil)
  (when document
    (let [f (fn [] (when (visible? document) (tick! ctx)))]
      (.addEventListener document "visibilitychange" f)
      (reset! visibility-listener {:doc document :f f}))))

(defn install-strategies-watcher!
  "`now-ms-fn` and `document` are optional (tests); they default to the
  platform clock and the browser document."
  [{:keys [store dispatch! now-ms-fn document] :as deps}]
  (let [ctx {:store store
             :dispatch! dispatch!
             :now-ms-fn (or now-ms-fn platform/now-ms)
             :document (if (contains? deps :document) document (default-document))}]
    (swap! store update-in watcher-path merge {:installed? true :interval-ms tick-interval-ms})
    (reset! tick-scheduled? false)
    (remove-watch store watch-key)
    (add-watch store watch-key
               (fn [_ _ old-state new-state]
                 (when (wake-inputs-changed? old-state new-state)
                   (schedule-tick! ctx))))
    (install-visibility-listener! ctx)
    (when-let [id @interval-id] (platform/clear-interval! id))
    (reset! interval-id (platform/set-interval! #(tick! ctx) tick-interval-ms))
    (dispatch! store nil load-action)
    store))
