(ns hyperopen.test-support.info-client
  (:require [hyperopen.api.default.state :as api-state]
            [hyperopen.api.info-client :as info-client]))

(defn fake-http-response
  ([status]
   (fake-http-response status {}))
  ([status payload]
   (doto (js-obj)
     (aset "status" status)
     (aset "ok" (= status 200))
     (aset "json" (fn [] (js/Promise.resolve (clj->js payload)))))))

(defn stepping-now-ms
  [values]
  (let [remaining (atom (vec values))
        last-value (atom (or (last values) 0))]
    (fn []
      (if-let [next-value (first @remaining)]
        (do
          (swap! remaining subvec 1)
          (reset! last-value next-value)
          next-value)
        @last-value))))

(defn with-answers!
  "Calls `f`, which returns a promise, while the app's own request client gets
  `(answer body)` for each request that it posts. Promise of [value posted-bodies]."
  [answer f]
  (let [service (api-state/active-api-service)
        posted (atom [])
        fetch! (fn [_url init]
                 (let [body (js->clj (js/JSON.parse (.-body ^js init)))]
                   (swap! posted conj body)
                   (js/Promise.resolve (fake-http-response 200 (answer body)))))]
    (api-state/configure-api-service!
     {:info-client-instance (info-client/make-info-client {:fetch-fn fetch! :log-fn (fn [& _])})})
    (-> (js/Promise.resolve nil)
        (.then f)
        (.then (fn [value] [value @posted]))
        (.finally #(api-state/install-api-service! service)))))
