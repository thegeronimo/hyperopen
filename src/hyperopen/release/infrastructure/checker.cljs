(ns hyperopen.release.infrastructure.checker
  "Asks the site which release is live: some seconds after the start, every
  `check-interval-ms` while the page is visible, when it becomes visible again
  and when the release popover opens. It never reloads the page."
  (:require [hyperopen.platform :as platform]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.release.check :as check]
            [hyperopen.release.page-build :as page-build]))

(def site-metadata-url "/site-metadata.json")
(def first-check-delay-ms 15000)
(def check-interval-ms (* 10 60 1000))
(def answer-limit-ms 15000)

(defonce ^:private installed (atom nil))

(defn- fetch-site-metadata!
  []
  (-> (js/fetch site-metadata-url #js {:cache "no-store"})
      (.then (fn [^js response]
               (if (.-ok response)
                 (.json response)
                 (throw (js/Error. "No site metadata.")))))
      (.then #(js->clj % :keywordize-keys true))))

(defn check-release!
  "Resolves when `[:release :check]` holds the outcome. Does nothing for a
  development build or when the last check is recent."
  ([store] (check-release! store {}))
  ([store {:keys [fetch-metadata! now-ms-fn build]
           :or {fetch-metadata! fetch-site-metadata!
                now-ms-fn platform/now-ms}
           :as opts}]
   (let [running (if (contains? opts :build) build (page-build/current))
         now-ms (now-ms-fn)]
     (if-not (and (check/checkable? running)
                  (check/due? (get-in @store check/check-path) now-ms))
       (js/Promise.resolve nil)
       (do
         (swap! store update-in check/check-path check/started now-ms)
         (-> (js/Promise. (fn [resolve] (resolve (fetch-metadata!))))
             (->> (time-limit/within answer-limit-ms "The site did not answer."))
             (.then (fn [metadata]
                      (if-let [live (check/live-release metadata)]
                        (swap! store update-in check/check-path check/answered live (now-ms-fn))
                        (swap! store update-in check/check-path check/failed))
                      nil))
             (.catch (fn [_]
                       (swap! store update-in check/check-path check/failed)
                       nil))))))))

(defn uninstall-release-checks!
  []
  (when-let [{:keys [^js document listener interval-id timeout-id]} @installed]
    (.removeEventListener document "visibilitychange" listener)
    (platform/clear-interval! interval-id)
    (platform/clear-timeout! timeout-id)
    (reset! installed nil)))

(defn install-release-checks!
  "`document`, `check!` and `build` are optional (tests). A reinstall replaces
  the timers and the listener."
  [{:keys [store document check! build] :as deps}]
  (uninstall-release-checks!)
  (let [^js document* (or document (.-document js/globalThis))
        running (if (contains? deps :build) build (page-build/current))
        check-when-visible! (fn []
                              (when-not (.-hidden document*)
                                ((or check! check-release!) store)))]
    (when (check/checkable? running)
      (.addEventListener document* "visibilitychange" check-when-visible!)
      (reset! installed
              {:document document*
               :listener check-when-visible!
               :interval-id (platform/set-interval! check-when-visible! check-interval-ms)
               :timeout-id (platform/set-timeout! check-when-visible! first-check-delay-ms)}))
    nil))
