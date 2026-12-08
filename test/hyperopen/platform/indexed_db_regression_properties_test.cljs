(ns hyperopen.platform.indexed-db-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform.indexed-db :as indexed-db]
            [hyperopen.runtime.effect-adapters.vol-range-execution :as vre]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.trade.vol-range.review :as review]
            [hyperopen.vol-range.application.dock-model :as dm]))

(def ^:private store-pool ["alpha" "beta" "gamma" "delta" "journal"])

(def ^:private case-gen
  (gen/hash-map
   :existing-version (gen/choose 1 12)
   :existing-stores (gen/set (gen/elements store-pool))
   :requested-version (gen/choose 1 12)
   :requested-stores (gen/not-empty (gen/set (gen/elements store-pool)))))

(defn- versioned-indexed-db
  [db-state]
  (letfn [(make-db []
            (let [db #js {}]
              (aset db "version" (:version @db-state))
              (aset db "close" (fn [] nil))
              (aset db "objectStoreNames"
                    #js {:contains (fn [n] (contains? (:stores @db-state) n))})
              (aset db "createObjectStore"
                    (fn [n] (swap! db-state update :stores conj n) #js {}))
              db))]
    #js {:open (fn [_db-name & [version]]
                 (let [request #js {}]
                   (js/setTimeout
                    (fn []
                      (let [current (:version @db-state)]
                        (if (and version (< version current))
                          (do (set! (.-error request) #js {:name "VersionError"})
                              ((.-onerror request) #js {}))
                          (do (when (and version (> version current))
                                (swap! db-state assoc :version version)
                                ((.-onupgradeneeded request)
                                 #js {:target #js {:result (make-db)}}))
                              ((.-onsuccess request)
                               #js {:target #js {:result (make-db)}})))))
                    0)
                   request))}))

(defn- expected-version
  [{:keys [existing-version existing-stores requested-version requested-stores]}]
  (cond
    (< existing-version requested-version) requested-version
    (every? existing-stores requested-stores) existing-version
    :else (inc existing-version)))

(defn- run-case!
  [{:keys [existing-version existing-stores requested-version requested-stores] :as input}]
  (let [db-state (atom {:version existing-version :stores existing-stores})
        original (.-indexedDB js/globalThis)]
    (set! (.-indexedDB js/globalThis) (versioned-indexed-db db-state))
    (indexed-db/clear-open-db-cache!)
    (-> (indexed-db/open-db! {:db-name "shared-db"
                              :db-version requested-version
                              :store-names (vec requested-stores)})
        (.then (fn [db]
                 (let [final-stores (:stores @db-state)
                       ok? (and (every? final-stores requested-stores)
                                (every? final-stores existing-stores)
                                (= (expected-version input) (.-version db))
                                (every? #(.contains (.-objectStoreNames db) %)
                                        requested-stores))]
                   (when-not ok?
                     {:input input
                      :version (.-version db)
                      :stores final-stores}))))
        (.catch (fn [error]
                  {:input input :rejected (str error)}))
        (.finally (fn []
                    (indexed-db/clear-open-db-cache!)
                    (set! (.-indexedDB js/globalThis) original))))))

(defn- run-cases!
  [inputs]
  (reduce (fn [acc input]
            (.then acc
                   (fn [failures]
                     (if (seq failures)
                       failures
                       (.then (run-case! input)
                              (fn [failure]
                                (if failure [failure] [])))))))
          (js/Promise.resolve [])
          inputs))

(defn- assert-no-failures!
  [done input-gen]
  (let [fail! (async-support/unexpected-error done)]
    (-> (run-cases! (gen/sample input-gen 120))
        (.then (fn [failures]
                 (is (empty? failures) (pr-str (first failures)))
                 (done)))
        (.catch fail!))))

(deftest open-db-contains-every-requested-store-and-never-rejects-property-test
  (async done
    (assert-no-failures! done case-gen)))

(deftest open-db-same-version-with-missing-store-upgrades-property-test
  (async done
    (assert-no-failures!
     done
     (gen/fmap (fn [{:keys [existing-version] :as c}]
                 (assoc c :requested-version existing-version))
               case-gen))))

(deftest open-db-below-existing-version-never-version-errors-property-test
  (async done
    (assert-no-failures!
     done
     (gen/fmap (fn [{:keys [existing-version] :as c}]
                 (assoc c :requested-version (max 1 (dec existing-version))))
               case-gen))))

(def ^:private plan-id-gen (gen/elements [nil "plan-a" "plan-b" "plan-c"]))

(def ^:private place-status-gen
  (gen/elements [:busy :blocked :refused :admission-failed :journal-unavailable
                 :coordination-unavailable :reconciliation-required :error]))

(def ^:private ready-plan-legs
  [{:price "60" :size "1" :notional "60"} {:price "60" :size "1" :notional "60"}])

(defn- review-state
  [{:keys [plan-id last-plan-id op status placing? error]}]
  {:vol-range {:frozen-review {:plan-id plan-id :status :ready :legs ready-plan-legs}
               :execution {:enabled? true
                           :busy (if placing? {[:place] true} {})
                           :last (cond-> {:op op :status status}
                                   error (assoc :error error)
                                   last-plan-id (assoc :plan-id last-plan-id))}}})

(defn- refusal-shown-for-own-plan?
  [{:keys [plan-id last-plan-id op placing?]}]
  (and (not placing?) (= :place op) (some? plan-id) (= plan-id last-plan-id)))

(deftest review-commit-error-shows-only-the-refusal-of-its-own-plan-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c (gen/hash-map :plan-id plan-id-gen
                                               :last-plan-id plan-id-gen
                                               :op (gen/elements [:place :cancel :refresh])
                                               :status place-status-gen
                                               :placing? gen/boolean
                                               :error (gen/elements [nil "boom"]))]
                  (let [state (review-state c)
                        error (:error (dm/review-commit state))]
                    (if (refusal-shown-for-own-plan? c)
                      (and (string? error)
                           (not (str/blank? error))
                           (= (dm/status-message state) error))
                      (nil? error)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest finished-placement-stamps-frozen-plan-id-so-review-shows-its-refusal-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [plan-id plan-id-gen
                               op (gen/elements [:place :cancel :refresh :repair])
                               status place-status-gen]
                  (let [store (atom {:vol-range {:frozen-review {:plan-id plan-id :status :ready
                                                                 :legs ready-plan-legs}
                                                 :execution {:busy {[op] true}}}})
                        _ (#'vre/finish! store [op] {:status status} op)
                        state @store
                        last-op (get-in state [:vol-range :execution :last])
                        error (:error (dm/review-commit state))]
                    (if (= :place op)
                      (and (= plan-id (:plan-id last-op))
                           (if plan-id
                             (and (string? error) (= (dm/status-message state) error))
                             (nil? error)))
                      (and (not (contains? last-op :plan-id))
                           (nil? error))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- review-model
  [commit]
  {:open? true :title "Review" :identity-line "SYN" :plan-as-of "now" :base-symbol "SYN"
   :tiles [] :legs [] :cash [] :inventory [] :details []
   :footer {:hint "" :back-label "Back" :text "Unavailable"}
   :commit commit})

(deftest review-dialog-renders-commit-error-as-alert-exactly-when-set-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [error (gen/one-of [(gen/return nil)
                                                  (gen/not-empty gen/string-alphanumeric)])
                               enabled? gen/boolean
                               placing? gen/boolean
                               note (gen/elements [nil "Post-only orders."])]
                  (let [html (review/review-dialog
                              (review-model {:visible? true :label "Place 2 orders" :enabled? enabled?
                                             :placing? placing? :note note :error error}))
                        alert (hiccup/find-by-data-role html "vol-range-submit-error")]
                    (if error
                      (and (some? alert)
                           (= "alert" (get-in alert [1 :role]))
                           (= error (str/join "" (hiccup/collect-strings alert)))
                           (some? (hiccup/find-by-data-role html "vol-range-submit")))
                      (nil? alert)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
