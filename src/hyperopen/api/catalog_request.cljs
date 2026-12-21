(ns hyperopen.api.catalog-request)

(defonce ^:private token-by-promise (js/WeakMap.))
(defonce ^:private latest-full-token-by-store (js/WeakMap.))

(defn track-full!
  [store promise]
  (let [token (or (.get token-by-promise promise)
                  (let [token #js {}]
                    (.set token-by-promise promise token)
                    token))]
    (.set latest-full-token-by-store store token)
    token))

(defn current-full?
  [store token]
  (identical? token (.get latest-full-token-by-store store)))
