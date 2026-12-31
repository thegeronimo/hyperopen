(ns hyperopen.release.check
  "Is this tab running the release that is live? Pure transitions of
  `[:release :check]` and what to conclude from it."
  (:require [hyperopen.release.build :as build]))

(def check-path [:release :check])

(def minimum-gap-ms
  "Two checks are at least this far apart, unless the last one failed."
  60000)

(def default-check
  {:checking? false
   :started-at-ms nil
   :checked-at-ms nil
   :failed? false
   :latest nil})

(def default-release-state
  {:popover-open? false
   :copy-status nil
   :check default-check})

(defn checkable?
  "A development build has no live release to compare with."
  [build]
  (boolean (and build (not (build/development? build)))))

(defn due?
  [{:keys [started-at-ms failed?]} now-ms]
  (or (nil? started-at-ms)
      (true? failed?)
      (<= minimum-gap-ms (- now-ms started-at-ms))))

(defn started
  [check now-ms]
  (assoc check :checking? true :failed? false :started-at-ms now-ms))

(defn answered
  "Keeps the later of the releases seen, because parts of the site can answer
  with the previous one for a while."
  [check live now-ms]
  (assoc check
         :checking? false
         :failed? false
         :checked-at-ms now-ms
         :latest (if (build/later-release? live (:latest check))
                   (:latest check)
                   live)))

(defn failed
  "What an earlier check found out no longer counts, except for a later release."
  [check]
  (assoc check :checking? false :failed? true :checked-at-ms nil))

(defn live-release
  "The live release in the site's metadata, or nil when `metadata` is anything
  else, such as the home page the site answers an unknown address with."
  [metadata]
  (when (map? metadata)
    (let [{:keys [sha deployed-at] :as live} (build/normalize-build (:build metadata) nil)]
      (when (and sha
                 deployed-at
                 (re-matches #"(?i)[0-9a-f]{7,64}" sha))
        live))))

(defn verdict
  "`:development`, `:newer` (a later release is live), `:latest`, `:failed` or
  `:checking`. A later release that was seen once stays `:newer`."
  [build {:keys [latest checked-at-ms failed?]}]
  (cond
    (not (checkable? build)) :development
    (build/later-release? build latest) :newer
    (true? failed?) :failed
    (some? checked-at-ms) :latest
    :else :checking))
