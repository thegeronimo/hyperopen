(ns hyperopen.runtime.app-effects-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [hyperopen.runtime.app-effects :as app-effects]))

(def ^:private case-gen
  (gen/hash-map
   :coin (gen/elements ["BTC" "ETH" "xyz:NVDA" "@107"])
   :interval (gen/elements [nil :1m :1h :1d])
   :bars (gen/elements [nil 1 50 330])
   :historical? gen/boolean
   :start-active? gen/boolean
   :settle-active? gen/boolean
   :reject? gen/boolean
   :active-fn-kind (gen/elements [:scheduled :scheduled :scheduled :nil :truthy-non-false])))

(defn- scheduled-active-fn
  [{:keys [start-active? settle-active?]}]
  (let [remaining (atom [start-active? settle-active?])]
    (fn []
      (let [value (first @remaining)]
        (swap! remaining rest)
        (if (nil? value) true value)))))

(defn- run-case
  [{:keys [coin interval bars historical? reject? active-fn-kind] :as sample}]
  (let [store (atom {:active-asset "BTC"})
        initial @store
        requests (atom 0)
        forwarded-active-fns (atom [])
        successes (atom 0)
        errors (atom 0)
        active?-fn (case active-fn-kind
                     :scheduled (scheduled-active-fn sample)
                     :nil nil
                     :truthy-non-false (fn [] :yes))
        request-fn (fn [_coin & kvs]
                     (swap! requests inc)
                     (swap! forwarded-active-fns conj
                            (let [opts (apply hash-map kvs)]
                              (if (contains? opts :active?-fn)
                                {:forwarded? true
                                 :identical? (identical? active?-fn (:active?-fn opts))}
                                {:forwarded? false})))
                     (if reject?
                       (js/Promise.reject (js/Error. "boom"))
                       (js/Promise.resolve [:row])))]
    (-> (app-effects/fetch-candle-snapshot!
         {:store store
          :coin coin
          :interval interval
          :bars bars
          :end-time-ms (when historical? 1700000000000)
          :active?-fn active?-fn
          :log-fn (fn [& _])
          :request-candle-snapshot-fn request-fn
          :apply-candle-snapshot-success (fn [state _ _ _]
                                           (swap! successes inc)
                                           (assoc state :applied :success))
          :apply-candle-snapshot-error (fn [state _ _ _]
                                         (swap! errors inc)
                                         (assoc state :applied :error))})
        (.then (fn [_] :settled))
        (.catch (fn [_] :settled))
        (.then (fn [_]
                 (assoc sample
                        :requests @requests
                        :forwarded-active-fns @forwarded-active-fns
                        :successes @successes
                        :errors @errors
                        :applied (:applied @store)
                        :pending (get-in @store [:chart-options :history-backfill-pending-count] 0)
                        :unchanged-outside-chart-options?
                        (= (dissoc initial :chart-options)
                           (dissoc @store :chart-options :applied))))))))

(defn- sample-violations
  [{:keys [active-fn-kind start-active? settle-active? reject?
           requests forwarded-active-fns successes errors applied pending] :as result}]
  (let [scheduled? (= :scheduled active-fn-kind)
        starts? (or (not scheduled?) start-active?)
        applies? (and starts? (or (not scheduled?) settle-active?))]
    (cond-> []
      (not= (if starts? 1 0) requests) (conj :request-count)
      (not-every? #(and (:forwarded? %) (:identical? %)) forwarded-active-fns)
      (conj :active-fn-not-forwarded-to-request)
      (not= (if (and applies? (not reject?)) 1 0) successes) (conj :success-count)
      (not= (if (and applies? reject?) 1 0) errors) (conj :error-count)
      (and (not applies?) (some? applied)) (conj :store-touched-after-abandon)
      (not= 0 pending) (conj :backfill-pending-leaked)
      (not (:unchanged-outside-chart-options? result)) (conj :store-changed))))

(deftest fetch-candle-snapshot-honours-active-fn-at-start-and-settle-property-test
  (async done
    (let [samples (gen/sample case-gen 120)]
      (-> (js/Promise.all (clj->js (mapv run-case samples)))
          (.then (fn [results]
                   (let [bad (->> (array-seq results)
                                  (keep (fn [r]
                                          (let [v (sample-violations r)]
                                            (when (seq v)
                                              {:violations v
                                               :sample (select-keys r [:active-fn-kind :start-active?
                                                                       :settle-active? :reject?
                                                                       :historical?])}))))
                                  vec)]
                     (is (empty? bad) (pr-str (take 3 bad)))
                     (done))))
          (.catch (fn [e]
                    (is false (str e))
                    (done)))))))
