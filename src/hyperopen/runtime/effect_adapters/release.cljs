(ns hyperopen.runtime.effect-adapters.release
  (:require [hyperopen.platform :as platform]
            [hyperopen.release.infrastructure.checker :as checker]))

(def ^:private copy-status-path [:release :copy-status])
(def ^:private copy-status-ms 2000)

(defn check-release
  [_ store]
  (checker/check-release! store))

(defn- show-copy-status!
  [store status]
  (let [shown {:kind status}]
    (swap! store assoc-in copy-status-path shown)
    (platform/set-timeout!
     (fn []
       (swap! store update-in copy-status-path
              #(when-not (identical? shown %) %)))
     copy-status-ms)
    nil))

(defn copy-build-info
  "Says that the text was copied only once the browser has confirmed it."
  ([ctx store text]
   (copy-build-info ctx store text (some-> js/globalThis .-navigator .-clipboard)))
  ([_ store text ^js clipboard]
   (-> (js/Promise. (fn [resolve]
                      (resolve (.writeText clipboard text))))
       (.then #(show-copy-status! store :copied))
       (.catch #(show-copy-status! store :failed)))))

(defn reload-page
  [_ _store]
  (platform/reload-page!))
