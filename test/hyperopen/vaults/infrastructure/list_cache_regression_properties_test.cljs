(ns hyperopen.vaults.infrastructure.list-cache-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [hyperopen.platform.indexed-db :as indexed-db]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.vaults.infrastructure.list-cache :as list-cache]))

(defn- fire-later!
  [target handler-key event]
  (js/setTimeout
   (fn []
     (when-let [handler (aget target handler-key)]
       (handler event)))
   0))

(defn- failing-request
  []
  (let [request #js {}]
    (fire-later! request "onerror" #js {})
    request))

(defn- idle-request
  []
  #js {})

(defn- fake-db
  [mode]
  (let [tx (fn []
             (let [tx #js {}]
               (when (= :tx-abort mode)
                 (fire-later! tx "onabort" #js {}))
               tx))
        store #js {:get (fn [_key]
                          (if (= :request-error mode)
                            (failing-request)
                            (idle-request)))
                   :put (fn [_value _key]
                          (if (= :request-error mode)
                            (failing-request)
                            (idle-request)))}]
    #js {:version 1
         :close (fn [] nil)
         :objectStoreNames #js {:contains (fn [_name] true)}
         :transaction (fn [_stores _mode]
                        (if (= :tx-throws mode)
                          (throw (js/Error. "transaction-unavailable"))
                          (let [tx* (tx)]
                            (aset tx* "objectStore" (fn [_name] store))
                            tx*)))}))

(defn- fake-indexed-db
  [mode]
  (case mode
    :sync-throw
    #js {:open (fn [& _args]
                 (throw (js/Error. "storage-unavailable")))}

    :open-error
    #js {:open (fn [& _args]
                 (let [request #js {}]
                   (fire-later! request "onerror" #js {})
                   request))}

    #js {:open (fn [& _args]
                 (let [request #js {}]
                   (js/setTimeout
                    (fn []
                      (when-let [handler (.-onsuccess request)]
                        (handler #js {:target #js {:result (fake-db mode)}})))
                    0)
                   request))}))

(def ^:private failure-mode-gen
  (gen/elements [:sync-throw :open-error :request-error :tx-abort :tx-throws]))

(def ^:private rows-gen
  (gen/vector
   (gen/hash-map :vault-address (gen/fmap #(str "0x" %) gen/string-alphanumeric)
                 :name gen/string-alphanumeric)
   0 4))

(def ^:private metadata-gen
  (gen/hash-map :etag gen/string-alphanumeric
                :last-modified gen/string-alphanumeric))

(def ^:private case-gen
  (gen/hash-map :mode failure-mode-gen
                :rows rows-gen
                :metadata metadata-gen))

(def ^:private all-modes-cases
  (mapv (fn [mode]
          {:mode mode :rows [{:vault-address "0xabc"}] :metadata {:etag "e"}})
        [:sync-throw :open-error :request-error :tx-abort :tx-throws]))

(defn- settle
  [thunk]
  (-> (js/Promise.resolve nil)
      (.then thunk)
      (.then (fn [value] {:resolved value})
             (fn [error] {:rejected (str error)}))))

(defn- run-case!
  [{:keys [mode rows metadata]}]
  (let [original (.-indexedDB js/globalThis)]
    (indexed-db/clear-open-db-cache!)
    (set! (.-indexedDB js/globalThis) (fake-indexed-db mode))
    (-> (js/Promise.all
         #js [(settle #(list-cache/load-vault-index-cache-record!))
              (settle #(list-cache/load-vault-index-cache-metadata!))
              (settle #(list-cache/persist-vault-index-cache-record! rows metadata))])
        (.then (fn [results]
                 (set! (.-indexedDB js/globalThis) original)
                 (indexed-db/clear-open-db-cache!)
                 (let [[record metadata-record persisted] (vec results)]
                   (when-not (and (= {:resolved nil} record)
                                  (= {:resolved nil} metadata-record)
                                  (= {:resolved false} persisted))
                     {:mode mode
                      :rows rows
                      :record record
                      :metadata-record metadata-record
                      :persisted persisted})))))))

(defn- run-cases!
  [cases]
  (reduce (fn [acc a-case]
            (.then acc
                   (fn [failures]
                     (.then (run-case! a-case)
                            (fn [failure]
                              (cond-> failures
                                failure (conj failure)))))))
          (js/Promise.resolve [])
          cases))

(deftest vault-index-cache-helpers-degrade-instead-of-rejecting-on-storage-failure-property-test
  (async done
    (->(run-cases! (into all-modes-cases (gen/sample case-gen 25)))
        (.then (fn [failures]
                 (is (empty? failures) (pr-str (take 2 failures)))
                 (done)))
        (.catch (async-support/unexpected-error done)))))
