(ns hyperopen.vaults.screener.model-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is use-fixtures]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform.indexed-db :as indexed-db]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.vaults.application.screener-vm :as screener-vm]
            [hyperopen.vaults.infrastructure.screener-cache :as screener-cache]
            [hyperopen.vaults.screener.model :as model]
            [hyperopen.vaults.screener.runner :as runner]
            [hyperopen.views.vaults.screener-view.results :as results-view]))

(use-fixtures :each {:before runner/reset-runner-state!
                     :after runner/reset-runner-state!})

(def ^:private metric-gen
  (gen/elements model/metric-keys))

(def ^:private threshold-gen
  (gen/one-of [(gen/fmap str (gen/choose -50 100))
               (gen/elements ["" "abc" "0.5" "25"])]))

(def ^:private criteria-gen
  (gen/vector (gen/hash-map :metric metric-gen :value threshold-gen) 0 4))

(def ^:private config-gen
  (gen/hash-map :criteria criteria-gen
                :min-history-points (gen/choose 0 60)))

(def ^:private values-gen
  (gen/map metric-gen
           (gen/one-of [(gen/return nil)
                        (gen/double* {:infinite? false :NaN? false :min -100 :max 100})])))

(def ^:private result-gen
  (gen/hash-map :values values-gen
                :point-count (gen/choose 0 200)
                :error (gen/one-of [(gen/return nil) gen/string-alphanumeric])))

(deftest closed-deposits-dominate-every-other-evaluation-outcome-property-test
  (let [property (prop/for-all [config config-gen
                                result result-gen]
                   (= :closed
                      (:status (model/evaluate config (assoc result :deposits-closed? true)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-deposits-never-classify-as-closed-property-test
  (let [property (prop/for-all [config config-gen
                                result result-gen
                                flag (gen/elements [nil false])]
                   (let [without-flag (model/evaluate config result)
                         with-flag (model/evaluate config (assoc result :deposits-closed? flag))]
                     (and (not= :closed (:status without-flag))
                          (= without-flag with-flag))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private addresses
  ["0xa" "0xb" "0xc" "0xd" "0xe" "0xf"])

(defn- screener-state
  [closed-flags]
  (let [config (model/normalize-config {:criteria [{:metric :sharpe :value "1"}]
                                        :min-history-points 0})
        addrs (vec (take (count closed-flags) addresses))]
    {:vaults-ui {:screener config}
     :vaults {:screener {:run {:id 1
                               :status :done
                               :config config
                               :addresses addrs
                               :total (count addrs)
                               :done (count addrs)}
                         :results (into {}
                                        (map (fn [address closed?]
                                               [address (cond-> {:point-count 30
                                                                 :values {:sharpe 2}}
                                                          closed? (assoc :deposits-closed? true))])
                                             addrs
                                             closed-flags))}}}))

(deftest screener-view-model-leaves-closed-vaults-out-of-every-tab-property-test
  (let [property (prop/for-all [closed-flags (gen/vector gen/boolean 0 6)]
                   (let [vm (screener-vm/screener-vm (screener-state closed-flags) 1000000)
                         closed (count (filter true? closed-flags))
                         open (- (count closed-flags) closed)]
                     (and (= closed (:closed-count vm))
                          (= open (:evaluated-count vm))
                          (= open (reduce + (vals (:tab-counts vm))))
                          (every? #(not= :closed (:status %)) (:result-rows vm)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cache-state-gen
  (gen/elements [:none :fresh-open :fresh-closed :fresh-legacy :stale-open]))

(def ^:private fetch-allow-gen
  (gen/elements [true false nil]))

(def ^:private run-case-gen
  (gen/vector (gen/tuple cache-state-gen fetch-allow-gen) 1 6))

(def ^:private portfolio
  {:all-time {:accountValueHistory [[1 "1"]] :pnlHistory [[1 "0"]]}})

(defn- cache-record
  [cache-state]
  (case cache-state
    :none nil
    :fresh-open {:saved-at-ms 999000 :portfolio portfolio :deposits-closed? false}
    :fresh-closed {:saved-at-ms 999000 :portfolio portfolio :deposits-closed? true}
    :fresh-legacy {:saved-at-ms 999000 :portfolio portfolio}
    :stale-open {:saved-at-ms (- 1000000 model/cache-ttl-ms 1) :portfolio portfolio :deposits-closed? false}))

(defn- expected-outcome
  [cache-state allow-deposits?]
  (case cache-state
    :fresh-open {:fetched? false :closed? false}
    :fresh-closed {:fetched? false :closed? true}
    {:fetched? true :closed? (false? allow-deposits?)}))

(defn- run-store
  [addrs]
  (atom {:vaults-ui {:screener (model/normalize-config {:criteria [{:metric :sharpe :value "1"}]
                                                         :min-history-points 0})}
         :vaults {:screener {:run {:id 1
                                   :status :running
                                   :config (model/normalize-config {})
                                   :addresses addrs
                                   :total (count addrs)
                                   :done 0 :cached 0 :fetched 0 :failed 0
                                   :interval-ms model/request-interval-ms}
                             :results {}}}}))

(defn- run-deps
  [store clock requests records allow-by-address]
  {:store store
   :now-ms (fn [] @clock)
   :sleep-ms! (fn [ms]
                (swap! clock + ms)
                (js/Promise.resolve nil))
   :request-vault-details! (fn [address _opts]
                             (swap! requests conj address)
                             (js/Promise.resolve
                              (cond-> {:portfolio portfolio}
                                (some? (get allow-by-address address))
                                (assoc :allow-deposits? (get allow-by-address address)))))
   :load-record! (fn [address]
                   (js/Promise.resolve (get @records address)))
   :persist-record! (fn [address entry]
                      (swap! records assoc address entry))
   :persist-index! (fn [_index _now] nil)
   :compute-metrics (fn [_details window]
                      {:point-count 30 :values {:sharpe 2} :window window})
   :show-toast! (fn [_store _kind _message] nil)})

(defn- run-case!
  [case-spec]
  (runner/reset-runner-state!)
  (let [addrs (vec (take (count case-spec) addresses))
        by-address (zipmap addrs case-spec)
        store (run-store addrs)
        clock (atom 1000000)
        requests (atom [])
        records (atom (into {}
                            (keep (fn [[address [cache-state _]]]
                                    (when-let [record (cache-record cache-state)]
                                      [address record])))
                            by-address))
        allow-by-address (into {} (map (fn [[address [_ allow]]] [address allow])) by-address)]
    (-> (runner/start-run! (run-deps store clock requests records allow-by-address) 1)
        (.then (fn [_]
                 (let [results (get-in @store [:vaults :screener :results])]
                   (into []
                         (keep (fn [[address [cache-state allow]]]
                                 (let [{:keys [fetched? closed?]} (expected-outcome cache-state allow)
                                       actual {:fetched? (boolean (some #{address} @requests))
                                               :closed? (true? (get-in results [address :deposits-closed?]))}]
                                   (when-not (= {:fetched? fetched? :closed? closed?} actual)
                                     {:address address
                                      :cache-state cache-state
                                      :allow-deposits? allow
                                      :expected {:fetched? fetched? :closed? closed?}
                                      :actual actual}))))
                         by-address)))))))

(deftest runner-flags-closed-vaults-and-refetches-untracked-cache-records-property-test
  (async done
    (let [cases (gen/sample run-case-gen 30)]
      (-> (reduce (fn [acc case-spec]
                    (.then acc
                           (fn [failures]
                             (.then (run-case! case-spec)
                                    (fn [case-failures]
                                      (into failures case-failures))))))
                  (js/Promise.resolve [])
                  cases)
          (.then (fn [failures]
                   (is (empty? failures) (pr-str (take 3 failures)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(defn- closed-flags-after-run!
  [deps store addrs]
  (.then (runner/start-run! (assoc deps :store store) 1)
         (fn [_]
           (let [results (get-in @store [:vaults :screener :results])]
             (mapv #(true? (get-in results [% :deposits-closed?])) addrs)))))

(defn- memo-rerun-case!
  [allow-flags]
  (runner/reset-runner-state!)
  (let [addrs (vec (take (count allow-flags) addresses))
        clock (atom 1000000)
        requests (atom [])
        records (atom {})
        deps (run-deps nil clock requests records (zipmap addrs allow-flags))
        expected (mapv false? allow-flags)]
    (-> (closed-flags-after-run! deps (run-store addrs) addrs)
        (.then (fn [first-flags]
                 (reset! records {})
                 (reset! requests [])
                 (.then (closed-flags-after-run! deps (run-store addrs) addrs)
                        (fn [second-flags]
                          (when-not (and (= expected first-flags)
                                         (= expected second-flags)
                                         (empty? @requests))
                            {:allow-flags allow-flags
                             :first-run first-flags
                             :second-run second-flags
                             :second-run-requests @requests}))))))))

(deftest runner-session-memo-keeps-the-deposits-closed-flag-without-refetching-property-test
  (async done
    (let [cases (gen/sample (gen/vector fetch-allow-gen 1 6) 30)]
      (-> (reduce (fn [acc allow-flags]
                    (.then acc
                           (fn [failures]
                             (.then (memo-rerun-case! allow-flags)
                                    (fn [failure]
                                      (cond-> failures failure (conj failure)))))))
                  (js/Promise.resolve [])
                  cases)
          (.then (fn [failures]
                   (is (empty? failures) (pr-str (take 3 failures)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(defn- graded-screener-state
  [vault-specs]
  (let [state (screener-state (mapv :closed? vault-specs))
        addrs (vec (take (count vault-specs) addresses))]
    (update-in state [:vaults :screener :results]
               (fn [results]
                 (reduce (fn [acc [address {:keys [sharpe]}]]
                           (assoc-in acc [address :values :sharpe] sharpe))
                         results
                         (map vector addrs vault-specs))))))

(defn- squashed-text
  [node]
  (some-> node hiccup/node-text (str/replace #"\s+" " ") str/trim))

(deftest screener-results-headline-counts-only-vaults-open-to-deposits-property-test
  (let [property (prop/for-all [vault-specs (gen/vector (gen/hash-map :closed? gen/boolean
                                                                      :sharpe (gen/elements [2 3 0.2 -1]))
                                                        0 6)]
                   (let [state (graded-screener-state vault-specs)
                         view (results-view/run-view state (screener-vm/screener-vm state 1000000))
                         closed (count (filter :closed? vault-specs))
                         open-specs (remove :closed? vault-specs)
                         passing (count (filter #(>= (:sharpe %) 1) open-specs))
                         note (squashed-text (hiccup/find-by-data-role view "vault-screener-closed-note"))]
                     (and (= (str passing " of " (count open-specs) " vaults pass")
                             (squashed-text (hiccup/find-by-data-role view "vault-screener-headline")))
                          (if (pos? closed)
                            (= (str closed (if (= 1 closed) " vault" " vaults")
                                    " left out: closed to new deposits by the leader.")
                               note)
                            (nil? note)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- in-memory-indexed-db
  [storage]
  (let [read-record (fn [key]
                      (js/Promise.resolve
                       (some-> (get @storage key) (js->clj :keywordize-keys true))))
        write-record (fn [key value]
                       (swap! storage assoc key (clj->js value))
                       (js/Promise.resolve true))]
    {:get (fn
            ([_store-name key] (read-record key))
            ([_store-name key _opts] (read-record key)))
     :put (fn
            ([_store-name key value] (write-record key value))
            ([_store-name key value _opts] (write-record key value)))}))

(def ^:private cached-portfolio-gen
  (gen/let [points (gen/vector (gen/tuple (gen/choose 1 100000) (gen/choose -1000 1000)) 1 5)]
    {:all-time {:accountValueHistory (mapv (fn [[t v]] [t (str v)]) points)
                :pnlHistory (mapv (fn [[t v]] [t (str (- v))]) points)}}))

(def ^:private cache-case-gen
  (gen/hash-map :address (gen/elements addresses)
                :saved-at-ms (gen/large-integer* {:min 1 :max 2000000000000})
                :portfolio cached-portfolio-gen
                :written-flag (gen/elements [true false nil])
                :legacy-flag (gen/elements [::absent nil "true" "false" 1 0])))

(defn- cache-round-trip!
  [{:keys [address saved-at-ms portfolio written-flag legacy-flag]}]
  (let [storage (atom {})
        {:keys [get put]} (in-memory-indexed-db storage)
        legacy-address (str address "-legacy")]
    (swap! storage assoc
           (screener-cache/record-key legacy-address)
           (clj->js (cond-> {:version screener-cache/cache-version
                             :saved-at-ms saved-at-ms
                             :portfolio portfolio}
                      (not= ::absent legacy-flag) (assoc :deposits-closed? legacy-flag))))
    (let [[written legacy]
          (with-redefs [indexed-db/get-json! get
                        indexed-db/put-json! put]
            (screener-cache/persist-record! address {:saved-at-ms saved-at-ms
                                                     :portfolio portfolio
                                                     :deposits-closed? written-flag})
            [(screener-cache/load-record! address)
             (screener-cache/load-record! legacy-address)])]
      (-> (js/Promise.all #js [written legacy])
          (.then (fn [loaded]
                   (let [[written-record legacy-record] (vec loaded)
                         expected {:saved-at-ms saved-at-ms
                                   :portfolio portfolio}]
                     (when-not (and (= (assoc expected :deposits-closed? (true? written-flag))
                                       written-record)
                                    (= expected legacy-record))
                       {:written-flag written-flag
                        :legacy-flag legacy-flag
                        :written-record written-record
                        :legacy-record legacy-record}))))))))

(deftest screener-cache-round-trips-the-deposits-closed-flag-and-drops-untracked-ones-property-test
  (async done
    (let [cases (gen/sample cache-case-gen 100)]
      (-> (reduce (fn [acc case-spec]
                    (.then acc
                           (fn [failures]
                             (.then (cache-round-trip! case-spec)
                                    (fn [failure]
                                      (cond-> failures failure (conj failure)))))))
                  (js/Promise.resolve [])
                  cases)
          (.then (fn [failures]
                   (is (empty? failures) (pr-str (take 3 failures)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))
