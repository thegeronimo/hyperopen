(ns hyperopen.portfolio.optimizer.infrastructure.persistence-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [clojure.test.check.random :as random]
            [clojure.test.check.rose-tree :as rose]
            [nexus.registry :as nxr]
            [hyperopen.core-bootstrap.test-support.browser-mocks :as browser-mocks]
            [hyperopen.platform.indexed-db :as indexed-db]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.infrastructure.persistence :as persistence]
            [hyperopen.runtime.action-adapters.wallet :as wallet-adapters]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-scenarios :as scenario-effects]
            [hyperopen.wallet.connection-runtime :as wallet-connection-runtime]))

(defn- shrink-async-failure!
  [check! tree budget]
  (let [children (vec (take 40 (rose/children tree)))]
    (letfn [(try-child [i]
              (if (or (>= i (count children)) (neg? budget))
                (js/Promise.resolve (rose/root tree))
                (let [child (nth children i)]
                  (-> (check! (rose/root child))
                      (.then (fn [ok?]
                               (if ok?
                                 (try-child (inc i))
                                 (shrink-async-failure! check! child (dec budget)))))))))]
      (try-child 0))))

(defn- async-quick-check!
  [num-tests generator check!]
  (let [seed (.now js/Date)
        rngs (vec (random/split-n (random/make-random seed) num-tests))
        check* (fn [value]
                 (-> (js/Promise.resolve nil)
                     (.then (fn [_] (check! value)))
                     (.then boolean)
                     (.catch (constantly false))))]
    (letfn [(trial [i]
              (if (>= i num-tests)
                (js/Promise.resolve {:pass? true :num-tests num-tests :seed seed})
                (let [tree (gen/call-gen generator (nth rngs i) (mod i 200))]
                  (-> (check* (rose/root tree))
                      (.then (fn [ok?]
                               (if ok?
                                 (trial (inc i))
                                 (-> (shrink-async-failure! check* tree 200)
                                     (.then (fn [smallest]
                                              {:pass? false
                                               :seed seed
                                               :fail [(rose/root tree)]
                                               :shrunk {:smallest [smallest]}}))))))))))]
      (trial 0))))

(def ^:private wallet-address
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private other-address
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private address-variant-gen
  (gen/elements [wallet-address
                 (str/upper-case wallet-address)
                 "0xAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAa"
                 other-address
                 (str/upper-case other-address)
                 nil]))

(def ^:private scenario-id-pool
  (mapv #(str "scn_" %) (range 10)))

(def ^:private scenario-record-gen
  (gen/hash-map :id (gen/elements scenario-id-pool)
                :address address-variant-gen
                :name (gen/elements ["Core" "Hedge" "Carry" "Momentum"])
                :status (gen/elements [:saved :executed :partially-executed])
                :updated-at-ms (gen/one-of [(gen/return nil) (gen/choose 0 10000)])))

(defn- scenario-record
  [{:keys [id address name status updated-at-ms]}]
  (cond-> {:schema-version 1
           :id id
           :name name
           :address address
           :status status
           :config {:objective {:kind :max-sharpe}
                    :return-model {:kind :historical-mean}
                    :risk-model {:kind :diagonal-shrink}}
           :saved-run {:result {:expected-return 0.1 :volatility 0.2}}}
    (some? updated-at-ms) (assoc :updated-at-ms updated-at-ms)))

(def ^:private stored-index-gen
  (gen/let [kind (gen/elements [:absent :empty-map :empty-index :dangling :valid])
            ids (gen/vector-distinct (gen/elements scenario-id-pool) {:min-elements 1 :max-elements 3})]
    (case kind
      :absent nil
      :empty-map {}
      :empty-index {:ordered-ids [] :by-id {}}
      :dangling {:ordered-ids ids
                 :by-id (into {} (map (fn [id] [id {:id id :name "Indexed"}])) (rest ids))}
      :valid {:ordered-ids ids
              :by-id (into {} (map (fn [id] [id {:id id :name "Indexed"}])) ids)})))

(def ^:private stored-scenarios-case-gen
  (gen/hash-map :records (gen/fmap #(mapv scenario-record %)
                                   (gen/vector-distinct-by :id scenario-record-gen {:max-elements 6}))
                :stored-index stored-index-gen
                :load-address (gen/elements [wallet-address (str/upper-case wallet-address)])
                :draft-without-id? gen/boolean
                :tracking-record? gen/boolean))

(defn- usable-index?
  [index]
  (and (seq (:ordered-ids index))
       (every? #(map? (get-in index [:by-id %])) (:ordered-ids index))))

(defn- wallet-record?
  [record]
  (= wallet-address (some-> (:address record) str/lower-case)))

(defn- updated-at
  [record-or-summary]
  (or (:updated-at-ms record-or-summary) 0))

(defn- recovered-from-records?
  [loaded records]
  (let [ids (mapv :id records)
        ordered-ids (:ordered-ids loaded)
        record-by-id (into {} (map (juxt :id identity)) records)]
    (and (= (count ids) (count ordered-ids))
         (= (set ids) (set ordered-ids))
         (= (set ids) (set (keys (:by-id loaded))))
         (apply >= (map #(updated-at (record-by-id %)) ordered-ids))
         (every? (fn [id]
                   (let [summary (get-in loaded [:by-id id])
                         record (record-by-id id)]
                     (and (= id (:id summary))
                          (= (:name record) (:name summary))
                          (= (:status record) (:status summary))
                          (= (:updated-at-ms record) (:updated-at-ms summary)))))
                 ids))))

(defn- expected-index-holds?
  [{:keys [records stored-index]} loaded]
  (let [wallet-records (filterv wallet-record? records)]
    (cond
      (usable-index? stored-index) (= stored-index loaded)
      (seq wallet-records) (recovered-from-records? loaded wallet-records)
      :else (= stored-index loaded))))

(defn- seed-store!
  [{:keys [records stored-index draft-without-id? tracking-record?]}]
  (js/Promise.all
   (to-array
    (cond-> (mapv #(persistence/save-scenario! (:id %) %) records)
      (some? stored-index) (conj (persistence/save-scenario-index! wallet-address stored-index))
      draft-without-id? (conj (persistence/save-draft! wallet-address {:address wallet-address :name "Draft"}))
      tracking-record? (conj (persistence/save-tracking! "scn_0" {:scenario-id "scn_0" :snapshots []}))))))

(defn- loaded-index-matches-model!
  [{:keys [load-address] :as stored-case}]
  (browser-mocks/with-test-indexed-db
    (fn []
      (-> (seed-store! stored-case)
          (.then (fn [_] (persistence/load-scenario-index! load-address)))
          (.then (fn [loaded] (expected-index-holds? stored-case loaded)))))))

(deftest load-scenario-index-recovers-every-saved-wallet-scenario-when-index-is-missing-or-corrupt-property-test
  (async done
    (-> (async-quick-check! 80 stored-scenarios-case-gen loaded-index-matches-model!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(def ^:private persisted-result-gen
  (gen/elements [true "scenario::scn_save" false nil]))

(def ^:private save-case-gen
  (gen/hash-map :record-persisted persisted-result-gen
                :index-persisted persisted-result-gen
                :initial-index (gen/elements [{:ordered-ids [] :by-id {}}
                                              {:ordered-ids ["scn_old"]
                                               :by-id {"scn_old" {:id "scn_old" :name "Old"}}}])))

(defn- save-store
  [initial-index]
  (atom {:wallet {:address wallet-address}
         :portfolio {:optimizer
                     {:draft {:name "Core Hedge"
                              :objective {:kind :max-sharpe}
                              :return-model {:kind :historical-mean}
                              :risk-model {:kind :diagonal-shrink}
                              :metadata {:dirty? true}}
                      :run-state {:status :succeeded
                                  :request-signature {:scenario-id "scn_save"
                                                      :input-signature "sig"}}
                      :scenario-index initial-index
                      :last-successful-run (fixtures/sample-last-successful-run
                                            {:request-signature {:scenario-id "scn_save"
                                                                 :input-signature "sig"}
                                             :computed-at-ms 2000})}}}))

(defn- save-reports-success-only-when-both-writes-persist!
  [{:keys [record-persisted index-persisted initial-index]}]
  (let [calls (atom [])
        store (save-store initial-index)
        env {:now-ms (constantly 3000)
             :next-scenario-id (constantly "scn_save")
             :load-scenario-index! (fn [_address] (js/Promise.resolve nil))
             :save-scenario! (fn [scenario-id _record]
                               (swap! calls conj [:save-scenario scenario-id])
                               (js/Promise.resolve record-persisted))
             :save-scenario-index! (fn [_address _index]
                                     (swap! calls conj [:save-index])
                                     (js/Promise.resolve index-persisted))
             :dispatch! (fn [& _] nil)}
        both-persisted? (boolean (and record-persisted index-persisted))]
    (-> (scenario-effects/save-portfolio-optimizer-scenario-effect env store nil)
        (.then (fn [result]
                 (let [save-status (get-in @store [:portfolio :optimizer :scenario-save-state :status])
                       index (get-in @store [:portfolio :optimizer :scenario-index])]
                   (and (= (if both-persisted? :saved :failed) save-status)
                        (or record-persisted
                            (not-any? #(= :save-index (first %)) @calls))
                        (if both-persisted?
                          (= "scn_save" (:id result))
                          (and (nil? result)
                               (= initial-index index))))))))))

(deftest scenario-save-never-reports-success-when-a-write-is-not-persisted-property-test
  (async done
    (-> (async-quick-check! 100 save-case-gen save-reports-success-only-when-both-writes-persist!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(defn- connection-recording-indexed-db
  [connections]
  #js {:open (fn [_db-name db-version]
               (let [request #js {}
                     closed? (atom false)
                     db #js {:close (fn [] (reset! closed? true))}]
                 (swap! connections conj {:version db-version :closed? closed? :db db})
                 (js/setTimeout
                  (fn []
                    (set! (.-result request) db)
                    (when-let [handler (.-onsuccess request)]
                      (handler #js {:target #js {:result db}})))
                  0)
                 request))})

(defn- with-connection-recording-indexed-db!
  [connections f]
  (let [original (.-indexedDB js/globalThis)
        restore! (fn []
                   (indexed-db/clear-open-db-cache!)
                   (set! (.-indexedDB js/globalThis) original))]
    (set! (.-indexedDB js/globalThis) (connection-recording-indexed-db connections))
    (indexed-db/clear-open-db-cache!)
    (.finally (f) restore!)))

(defn- only-latest-version-stays-open?
  [connections version]
  (let [open-connections (remove #(deref (:closed? %)) connections)]
    (and (= 1 (count open-connections))
         (= version (:version (first open-connections))))))

(defn- external-upgrade!
  [connections]
  (doseq [{:keys [db]} connections]
    (when-let [handler (.-onversionchange db)]
      (handler #js {})))
  (every? #(deref (:closed? %)) connections))

(defn- open-version!
  [connections version]
  (-> (indexed-db/open-db! {:db-name "regression-db"
                            :db-version version
                            :store-names []})
      (.then (fn [db]
               (and (some? db)
                    (only-latest-version-stays-open? @connections version))))))

(defn- connection-step!
  [connections [kind version]]
  (case kind
    :open (open-version! connections version)
    :external-upgrade (external-upgrade! @connections)))

(defn- every-step-leaves-at-most-the-requested-connection-open!
  [steps]
  (let [connections (atom [])]
    (with-connection-recording-indexed-db!
      connections
      (fn []
        (reduce (fn [chain step]
                  (.then chain
                         (fn [ok?]
                           (if ok?
                             (connection-step! connections step)
                             false))))
                (js/Promise.resolve true)
                steps)))))

(def ^:private connection-steps-gen
  (gen/vector (gen/frequency [[4 (gen/fmap (fn [version] [:open version]) (gen/choose 1 4))]
                              [1 (gen/return [:external-upgrade nil])]])
              1 6))

(deftest opening-a-new-db-version-closes-every-stale-cached-connection-property-test
  (async done
    (-> (async-quick-check! 100
                            connection-steps-gen
                            every-step-leaves-at-most-the-requested-connection-open!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(def ^:private optimizer-route-gen
  (gen/one-of [(gen/elements ["/portfolio/optimize" "/portfolio/optimize/new" "/portfolio/optimize/draft"])
               (gen/fmap #(str "/portfolio/optimize/scn_" %) (gen/choose 0 9999))]))

(def ^:private other-route-gen
  (gen/elements [nil "" "/" "/portfolio" "/trade" "/trade/BTC" "/vaults" "/staking" "/leaderboard"]))

(deftest wallet-connect-reloads-the-optimizer-route-exactly-when-it-is-active-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[optimizer-route? path] (gen/one-of [(gen/tuple (gen/return true) optimizer-route-gen)
                                                                    (gen/tuple (gen/return false) other-route-gen)])]
                  (let [dispatched (atom [])
                        store (atom {:router {:path path}})]
                    (with-redefs [wallet-connection-runtime/handle-wallet-connected! (constantly :handled)
                                  nxr/dispatch (fn [_store _ctx effects]
                                                 (swap! dispatched into effects))]
                      (wallet-adapters/handle-wallet-connected store wallet-address))
                    (let [optimizer-loads (filterv #(= :actions/load-portfolio-optimizer-route (first %))
                                                   @dispatched)]
                      (if optimizer-route?
                        (= [[:actions/load-portfolio-optimizer-route path]] optimizer-loads)
                        (empty? optimizer-loads))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
