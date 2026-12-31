(ns hyperopen.release.page-build
  "The release this page was loaded from."
  (:require [hyperopen.release.build :as build]))

(defn build-id
  []
  (some-> js/globalThis
          (aget "HYPEROPEN_BUILD_ID")
          str))

(defn current
  []
  (build/normalize-build (some-> js/globalThis (aget "HYPEROPEN_BUILD"))
                         (build-id)))
