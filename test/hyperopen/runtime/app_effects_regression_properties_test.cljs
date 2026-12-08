(ns hyperopen.runtime.app-effects-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.api.endpoints.market :as market-endpoints]
            [hyperopen.api.endpoints.orders :as order-endpoints]
            [hyperopen.runtime.app-effects :as app-effects]
            [hyperopen.runtime.effect-adapters.websocket :as websocket-adapters]
            [hyperopen.vaults.application.route-loading :as route-loading]
            [hyperopen.vaults.effects :as vault-effects]))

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

(def ^:private own-vault-address "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private other-vault-address "0x1111111111111111111111111111111111111111")

(def ^:private route-path-by-kind
  {:own-detail (str "/vaults/" own-vault-address)
   :other-detail (str "/vaults/" other-vault-address)
   :list "/vaults"
   :portfolio "/portfolio"
   :trade "/trade/BTC"
   :leaderboard "/leaderboard"})

(def ^:private route-kind-gen (gen/elements (vec (keys route-path-by-kind))))

(def ^:private requested-vault-address-gen
  (gen/elements [own-vault-address
                 (str "0x" (str/upper-case (subs own-vault-address 2)))
                 (str " " own-vault-address " ")]))

(def ^:private caller-activity-gen (gen/elements [:none :active :inactive]))

(defn- route-store
  [route-kind]
  (atom {:active-asset "BTC"
         :router {:path (route-path-by-kind route-kind)}}))

(defn- move-to-route!
  [store route-kind]
  (swap! store assoc-in [:router :path] (route-path-by-kind route-kind)))

(defn- caller-active-fn
  [caller-activity]
  (case caller-activity
    :none nil
    :active (constantly true)
    :inactive (constantly false)))

(defn- swallow-rejection
  [promise]
  (.catch promise (fn [_] nil)))

(defn- unchanged-state
  [state & _]
  state)

(defn- candle-effect-run
  [{:keys [start-route later-route requested-address caller-activity route-scoped?]}]
  (let [store (route-store start-route)
        forwarded (atom [])
        fetch! (websocket-adapters/make-fetch-candle-snapshot
                {:log-fn (fn [& _])
                 :request-candle-snapshot-fn (fn [_coin & kvs]
                                               (swap! forwarded conj
                                                      (:active?-fn (apply hash-map kvs)))
                                               (js/Promise.resolve [:row]))
                 :apply-candle-snapshot-success unchanged-state
                 :apply-candle-snapshot-error unchanged-state})
        args (cond-> [:coin "ETH" :interval :1h :bars 50]
               (not= :none caller-activity) (into [:active?-fn (caller-active-fn caller-activity)])
               route-scoped? (into [:detail-route-vault-address requested-address]))]
    (swallow-rejection (apply fetch! nil store args))
    (move-to-route! store later-route)
    {:request-count (count @forwarded)
     :active-after-route-change (when-let [active?-fn (first @forwarded)]
                                  (boolean (active?-fn)))
     :forwarded-active-fn? (fn? (first @forwarded))}))

(deftest candle-effect-for-vault-detail-goes-inactive-when-route-leaves-that-vault-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [sample (gen/hash-map
                                       :start-route route-kind-gen
                                       :later-route route-kind-gen
                                       :requested-address requested-vault-address-gen
                                       :caller-activity caller-activity-gen
                                       :route-scoped? gen/boolean)]
                  (let [{:keys [start-route later-route caller-activity route-scoped?]} sample
                        caller-allows? (not= :inactive caller-activity)
                        starts? (and caller-allows?
                                     (or (not route-scoped?) (= :own-detail start-route)))
                        gated? (or route-scoped? (not= :none caller-activity))
                        outcome (candle-effect-run sample)]
                    (and (= (if starts? 1 0) (:request-count outcome))
                         (or (not starts?)
                             (if gated?
                               (and (:forwarded-active-fn? outcome)
                                    (= (and caller-allows?
                                            (or (not route-scoped?) (= :own-detail later-route)))
                                       (:active-after-route-change outcome)))
                               (not (:forwarded-active-fn? outcome))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private plain-benchmark-coins ["BTC" "ETH" "SOL"])

(def ^:private detail-benchmark-coins-gen
  (gen/fmap (comp vec distinct)
            (gen/vector (gen/elements (conj plain-benchmark-coins
                                            (str "vault:" other-vault-address)))
                        0 4)))

(defn- candle-effect-opts
  [effect]
  (apply hash-map (rest effect)))

(deftest vault-detail-load-scopes-every-benchmark-candle-fetch-to-the-route-vault-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [coins detail-benchmark-coins-gen
                               requested-address requested-vault-address-gen
                               snapshot-range (gen/elements [nil :day :week :month :all-time])
                               current-route route-kind-gen]
                  (let [state {:router {:path (route-path-by-kind current-route)}
                               :vaults-ui (cond-> {:detail-returns-benchmark-coins coins}
                                            snapshot-range (assoc :snapshot-range snapshot-range))}
                        candle-opts (->> (route-loading/load-vault-detail state requested-address)
                                         (filter #(= :effects/fetch-candle-snapshot (first %)))
                                         (mapv candle-effect-opts))]
                    (and (= (filterv (set plain-benchmark-coins) coins)
                            (mapv :coin candle-opts))
                         (every? #(= own-vault-address (:detail-route-vault-address %))
                                 candle-opts)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- captured-request-opts
  [store later-route start-request!]
  (let [captured (atom [])]
    (swallow-rejection (start-request! (fn [opts]
                                         (swap! captured conj opts)
                                         (js/Promise.resolve {}))))
    (let [active?-fn (:active?-fn (first @captured))
          active-at-start (when (fn? active?-fn) (boolean (active?-fn)))]
      (move-to-route! store later-route)
      {:request-count (count @captured)
       :opts (first @captured)
       :active-at-start active-at-start
       :active-after-route-change (when (fn? active?-fn) (boolean (active?-fn)))})))

(defn- vault-details-run
  [{:keys [start-route later-route requested-address skip-route-gate?]}]
  (let [store (route-store start-route)]
    (captured-request-opts
     store
     later-route
     (fn [capture!]
       (vault-effects/api-fetch-vault-details!
        {:store store
         :vault-address requested-address
         :request-vault-details! (fn [_address opts] (capture! opts))
         :begin-vault-details-load unchanged-state
         :apply-vault-details-success unchanged-state
         :apply-vault-details-error unchanged-state
         :opts (when skip-route-gate? {:skip-route-gate? true})})))))

(defn- vault-index-run
  [{:keys [start-route later-route skip-route-gate?]}]
  (let [store (route-store start-route)]
    (captured-request-opts
     store
     later-route
     (fn [capture!]
       (vault-effects/api-fetch-vault-index!
        {:store store
         :request-vault-index-response! capture!
         :begin-vault-index-load unchanged-state
         :apply-vault-index-success unchanged-state
         :apply-vault-index-error unchanged-state
         :persist-vault-startup-preview-record! (fn [& _] nil)
         :persist-vault-index-cache-record! (fn [& _] nil)
         :opts (when skip-route-gate? {:skip-route-gate? true})})))))

(defn- route-gated-request-matches?
  [{:keys [skip-route-gate?]} starts? active-at-start? active-later? outcome]
  (and (= (if starts? 1 0) (:request-count outcome))
       (or (not starts?)
           (and (not (contains? (:opts outcome) :skip-route-gate?))
                (if skip-route-gate?
                  (not (contains? (:opts outcome) :active?-fn))
                  (and (= active-at-start? (:active-at-start outcome))
                       (= active-later? (:active-after-route-change outcome))))))))

(def ^:private route-gated-sample-gen
  (gen/hash-map
   :start-route route-kind-gen
   :later-route route-kind-gen
   :requested-address requested-vault-address-gen
   :skip-route-gate? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])))

(def ^:private detail-route-kinds #{:own-detail :other-detail})

(def ^:private list-data-route-kinds #{:own-detail :other-detail :list :portfolio})

(deftest vault-detail-request-carries-an-active-fn-bound-to-its-own-detail-route-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [sample route-gated-sample-gen]
                  (let [{:keys [start-route later-route skip-route-gate?]} sample]
                    (route-gated-request-matches?
                     sample
                     (or skip-route-gate? (contains? detail-route-kinds start-route))
                     (= :own-detail start-route)
                     (= :own-detail later-route)
                     (vault-details-run sample)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-list-request-carries-an-active-fn-bound-to-vault-data-routes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [sample route-gated-sample-gen]
                  (let [{:keys [start-route later-route skip-route-gate?]} sample]
                    (route-gated-request-matches?
                     sample
                     (or skip-route-gate? (contains? list-data-route-kinds start-route))
                     true
                     (contains? list-data-route-kinds later-route)
                     (vault-index-run sample)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- posted-info-opts
  [request!]
  (let [posted (atom nil)]
    (request! (fn [_body opts]
                (reset! posted opts)
                (js/Promise.resolve nil)))
    @posted))

(defn- short-lived-cache?
  [opts]
  (let [ttl-ms (:cache-ttl-ms opts)]
    (and (number? ttl-ms) (pos? ttl-ms))))

(def ^:private candle-request-gen
  (gen/hash-map
   :coin (gen/elements ["BTC" "ETH" "xyz:NVDA"])
   :interval (gen/elements [:1m :1h :1d])
   :bars (gen/elements [50 330])
   :now-ms (gen/choose 1700000000000 1700000900000)
   :priority (gen/elements [:high :low])
   :active?-fn (gen/elements [nil (constantly true)])))

(defn- candle-request-opts
  [{:keys [coin interval bars now-ms priority active?-fn]}]
  (posted-info-opts
   (fn [post-info!]
     (market-endpoints/request-candle-snapshot!
      post-info!
      (constantly now-ms)
      coin
      (cond-> {:interval interval :bars bars :priority priority}
        active?-fn (assoc :active?-fn active?-fn))))))

(deftest live-candle-snapshot-requests-dedupe-exactly-per-coin-interval-and-bars-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [left candle-request-gen
                               right candle-request-gen]
                  (let [left-opts (candle-request-opts left)
                        right-opts (candle-request-opts right)
                        same-window? (= (select-keys left [:coin :interval :bars])
                                        (select-keys right [:coin :interval :bars]))]
                    (and (every? short-lived-cache? [left-opts right-opts])
                         (every? #(and (some? (:dedupe-key %))
                                       (= (:dedupe-key %) (:cache-key %)))
                                 [left-opts right-opts])
                         (= same-window? (= (:dedupe-key left-opts) (:dedupe-key right-opts)))
                         (identical? (:active?-fn left) (:active?-fn left-opts))
                         (= (:priority left) (:priority left-opts))
                         (not-any? #(contains? left-opts %) [:interval :bars])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private account-identity-gen
  (gen/hash-map
   :account (gen/elements [:own :other])
   :address-form (gen/elements [:lower :upper :padded])
   :dex (gen/elements [nil "" "  " "xyz" " xyz " "abc"])))

(defn- account-address
  [{:keys [account address-form]}]
  (let [address (case account
                  :own own-vault-address
                  :other other-vault-address)]
    (case address-form
      :lower address
      :upper (str "0x" (str/upper-case (subs address 2)))
      :padded (str " " address " "))))

(defn- canonical-dex
  [dex]
  (get {"xyz" :xyz " xyz " :xyz "abc" :abc} dex :default-dex))

(deftest account-order-requests-dedupe-per-canonical-account-and-dex-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [left account-identity-gen
                               right account-identity-gen]
                  (let [open-orders-opts (fn [sample]
                                           (posted-info-opts
                                            #(order-endpoints/request-frontend-open-orders!
                                              % (account-address sample) (:dex sample) {})))
                        fills-opts (fn [sample]
                                     (posted-info-opts
                                      #(order-endpoints/request-user-fills!
                                        % (account-address sample) {})))
                        all-opts [(open-orders-opts left) (open-orders-opts right)
                                  (fills-opts left) (fills-opts right)]
                        same-account? (= (:account left) (:account right))]
                    (and (every? short-lived-cache? all-opts)
                         (every? #(some? (:dedupe-key %)) all-opts)
                         (= (and same-account?
                                 (= (canonical-dex (:dex left)) (canonical-dex (:dex right))))
                            (= (:dedupe-key (nth all-opts 0)) (:dedupe-key (nth all-opts 1))))
                         (= same-account?
                            (= (:dedupe-key (nth all-opts 2)) (:dedupe-key (nth all-opts 3))))
                         (not= (:dedupe-key (nth all-opts 0)) (:dedupe-key (nth all-opts 2)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
