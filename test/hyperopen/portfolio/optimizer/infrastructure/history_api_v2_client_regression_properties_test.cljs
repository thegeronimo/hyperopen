(ns hyperopen.portfolio.optimizer.infrastructure.history-api-v2-client-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [clojure.test.check.random :as random]
            [clojure.test.check.rose-tree :as rose]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2 :as api-v2]
            [hyperopen.portfolio.optimizer.application.pipeline-workflow :as pipeline-workflow]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.infrastructure.history-api-v2-client :as client]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-pipeline :as pipeline]))

(def ^:private chunk-limit 100)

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

(defn- blank-text?
  [value]
  (or (nil? value) (str/blank? value)))

(def ^:private blank-id-gen
  (gen/elements [nil "" "   "]))

(def ^:private proxy-gen
  (gen/hash-map
   :proxy-instrument-id (gen/elements ["external:tiingo:SPY" "external:yahoo_finance:QQQ" "external:tiingo:NOW" "" nil])
   :mapping-kind (gen/elements [:stitched-native-proxy "stitched-native-proxy" "stitched_native_proxy" :native-only nil])
   :provider (gen/elements [:tiingo "tiingo" "yahoo_finance" :yahoo-finance "coingecko" nil])
   :optimizer-proxy-policy (gen/elements [:default-allowed "default_allowed" "default-allowed" :approved-only nil])))

(defn- instrument-spec-gen
  [with-proxy?]
  (gen/hash-map
   :local (gen/frequency [[12 (gen/return :present)] [1 blank-id-gen]])
   :canonical (gen/frequency [[12 (gen/return :present)] [1 blank-id-gen]])
   :proxy (if with-proxy?
            (gen/frequency [[1 (gen/return nil)] [4 proxy-gen]])
            (gen/return nil))))

(defn- spec->instrument
  [index {:keys [local canonical proxy]}]
  (cond-> {:instrument-id (if (= :present local) (str "perp:xyz:I" index) local)
           :market-type :perp
           :coin (str "xyz:I" index)
           :optimizer-history/instrument-id (if (= :present canonical)
                                              (str "hl:hip3:xyz:I" index)
                                              canonical)}
    proxy (assoc :optimizer-history/proxy proxy)))

(defn- universe-gen
  [max-size with-proxy?]
  (let [spec-gen (instrument-spec-gen with-proxy?)]
    (gen/fmap #(vec (map-indexed spec->instrument %))
              (gen/frequency [[4 (gen/vector spec-gen 0 max-size)]
                              [1 (gen/vector spec-gen 0 2)]
                              [1 (gen/vector spec-gen 98 102)]
                              [1 (gen/vector spec-gen 198 202)]]))))

(def ^:private proxy-policy-gen
  (gen/elements [nil :approved-proxy-allowed "approved-proxy-allowed" :native-only "native_only"]))

(defn- expected-rows
  [universe]
  (vec (keep (fn [{:keys [instrument-id] :as instrument}]
               (let [canonical (:optimizer-history/instrument-id instrument)]
                 (when-not (or (blank-text? instrument-id) (blank-text? canonical))
                   {"client_instrument_id" instrument-id
                    "instrument_id" canonical})))
             universe)))

(defn- recording-fetch
  [calls respond]
  (fn [url init]
    (let [body (js->clj (js/JSON.parse (.-body init)))]
      (swap! calls conj {:url url :method (.-method init) :body body})
      (respond (dec (count @calls)) body))))

(defn- never-settling-response
  [_call-index _body]
  (js/Promise. (fn [_resolve _reject] nil)))

(defn- posted-requests
  [universe proxy-policy]
  (let [calls (atom [])]
    (client/request-history-bundle!
     {:fetch-fn (recording-fetch calls never-settling-response)
      :base-url "https://history.test"
      :proxy-policy proxy-policy
      :request-timeout-ms 0}
     {:universe universe :bars 90 :interval :1d})
    @calls))

(defn- expected-request-count
  [row-count]
  (max 1 (js/Math.ceil (/ row-count chunk-limit))))

(deftest history-bundle-requests-never-exceed-backend-instrument-limit-and-cover-rows-in-order-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [universe (universe-gen 350 false)]
                  (let [calls (posted-requests universe :approved-proxy-allowed)
                        chunks (mapv #(get-in % [:body "instruments"]) calls)
                        rows (expected-rows universe)
                        base-fields (set (map #(dissoc (:body %) "instruments") calls))]
                    (and (= (expected-request-count (count rows)) (count calls))
                         (every? #(<= (count %) chunk-limit) chunks)
                         (or (= 1 (count chunks)) (every? seq chunks))
                         (= rows (vec (apply concat chunks)))
                         (= 1 (count base-fields))
                         (every? #(and (= "POST" (:method %))
                                       (= "https://history.test/v1/optimizer/history-bundle" (:url %)))
                                 calls)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest history-bundle-rows-always-post-canonical-backend-id-never-proxy-id-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [universe (universe-gen 200 true)
                               proxy-policy proxy-policy-gen]
                  (let [calls (posted-requests universe proxy-policy)
                        posted (vec (mapcat #(get-in % [:body "instruments"]) calls))
                        proxy-ids (set (keep #(get-in % [:optimizer-history/proxy :proxy-instrument-id])
                                             universe))
                        canonical-ids (set (keep :optimizer-history/instrument-id universe))]
                    (and (= (expected-rows universe) posted)
                         (every? #(or (contains? canonical-ids (get % "instrument_id"))
                                      (not (contains? proxy-ids (get % "instrument_id"))))
                                 posted)
                         (not-any? #(str/starts-with? (get % "instrument_id") "external:")
                                   posted)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private shared-dates
  (mapv #(* 86400000 (+ 19000 %)) (range 12)))

(def ^:private calendar-gen
  (gen/fmap (fn [keep-flags]
              (vec (keep-indexed (fn [i keep?] (when keep? (nth shared-dates i))) keep-flags)))
            (gen/vector gen/boolean (count shared-dates))))

(defn- order-preserving-intersection
  [calendars]
  (if (empty? calendars)
    nil
    (filterv (fn [date] (every? #(some #{date} %) (rest calendars)))
             (first calendars))))

(def ^:private chunk-body-gen
  (gen/let [instrument-count (gen/choose 0 4)
            status (gen/elements [:ok :ok :partial :stale :error])
            common-calendar calendar-gen
            return-calendar calendar-gen
            warning-codes (gen/vector (gen/elements [:stale :proxy-used :short-history]) 0 3)
            error (gen/elements [nil "partial failure"])
            message (gen/elements [nil "chunk message"])]
    {:instrument-count instrument-count
     :status status
     :common-calendar common-calendar
     :return-calendar return-calendar
     :warnings (mapv (fn [code] {:code code}) warning-codes)
     :error error
     :message message}))

(defn- materialize-chunk-bodies
  [specs]
  (vec (map-indexed
        (fn [chunk-index {:keys [instrument-count] :as spec}]
          (let [ids (mapv #(str "perp:C" chunk-index "-" %) (range instrument-count))]
            (-> spec
                (dissoc :instrument-count)
                (assoc :contract-version api-v2/contract-version
                       :request-id (str "req-" chunk-index)
                       :series-by-instrument (into {} (map (fn [id] [id {:points [] :local-instrument-id id}])) ids)
                       :aligned-returns-by-instrument (into {} (map (fn [id] [id {:returns [0.01]}])) ids)))))
        specs)))

(defn- merged-status-reflects-chunks?
  [statuses merged-status]
  (let [non-ok (remove #{:ok} statuses)]
    (if (empty? non-ok)
      (= :ok merged-status)
      (contains? (set non-ok) merged-status))))

(deftest merged-history-chunks-keep-every-instrument-and-intersect-calendars-property-test
  (let [merge-bodies #'client/merge-history-bodies
        result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector chunk-body-gen 1 5)]
                  (let [bodies (materialize-chunk-bodies specs)
                        merged (merge-bodies bodies)]
                    (if (= 1 (count bodies))
                      (= (first bodies) merged)
                      (and (= (set (mapcat (comp keys :series-by-instrument) bodies))
                              (set (keys (:series-by-instrument merged))))
                           (= (set (mapcat (comp keys :aligned-returns-by-instrument) bodies))
                              (set (keys (:aligned-returns-by-instrument merged))))
                           (= (order-preserving-intersection (map :common-calendar bodies))
                              (:common-calendar merged))
                           (= (order-preserving-intersection (map :return-calendar bodies))
                              (:return-calendar merged))
                           (= (vec (mapcat :warnings bodies)) (:warnings merged))
                           (= (some :error bodies) (:error merged))
                           (= (some :message bodies) (:message merged))
                           (merged-status-reflects-chunks? (map :status bodies) (:status merged))
                           (= api-v2/contract-version (:contract-version merged)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- chunk-response
  [calendars warning-counts]
  (fn [call-index body]
    (let [calendar (nth calendars (mod call-index (count calendars)))
          warning-count (nth warning-counts (mod call-index (count warning-counts)))
          ids (map #(get % "client_instrument_id") (get body "instruments"))
          payload {"contract_version" api-v2/contract-version
                   "request_id" (str "req-" call-index)
                   "status" "ok"
                   "common_calendar" calendar
                   "return_calendar" calendar
                   "series_by_instrument" (into {} (map (fn [id] [id {"points" []}])) ids)
                   "aligned_returns_by_instrument" {}
                   "warnings" (vec (repeat warning-count {"code" "stale"}))}]
      (js/Promise.resolve
       #js {:ok true
            :status 200
            :json (fn [] (js/Promise.resolve (clj->js payload)))}))))

(def ^:private end-to-end-case-gen
  (gen/let [universe (universe-gen 350 false)
            calendars (gen/vector calendar-gen 4)
            warning-counts (gen/vector (gen/choose 0 2) 4)]
    {:universe universe
     :calendars calendars
     :warning-counts warning-counts}))

(defn- end-to-end-bundle-merges-all-chunks!
  [{:keys [universe calendars warning-counts]}]
  (let [calls (atom [])
        rows (expected-rows universe)
        request-count (expected-request-count (count rows))]
    (-> (client/request-history-bundle!
         {:fetch-fn (recording-fetch calls (chunk-response calendars warning-counts))
          :base-url "https://history.test"
          :request-timeout-ms 0}
         {:universe universe})
        (.then (fn [bundle]
                 (and (= request-count (count @calls))
                      (= (set (map #(get % "client_instrument_id") rows))
                         (set (keys (:series-by-instrument bundle))))
                      (= (order-preserving-intersection (take request-count calendars))
                         (:common-calendar bundle))
                      (= (reduce + (take request-count warning-counts))
                         (count (:warnings bundle)))))))))

(deftest history-bundle-resolves-to-one-merged-body-across-all-chunks-property-test
  (async done
    (-> (async-quick-check! 100 end-to-end-case-gen end-to-end-bundle-merges-all-chunks!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(defn- idle-opt-gen
  [[absent-weight nil-weight present-weight] present-gen]
  (gen/frequency [[absent-weight (gen/return ::absent)]
                  [nil-weight (gen/return nil)]
                  [present-weight present-gen]]))

(def ^:private idle-wait-case-gen
  (gen/hash-map :poll-ms (idle-opt-gen [1 1 14] (gen/choose 1 3))
                :timeout-ms (idle-opt-gen [2 4 2] (gen/choose 1000 5000))
                :settle-after-ms (gen/choose 2 4)))

(defn- loading-prefetch-state
  []
  (-> {}
      (assoc-in contracts/history-load-state-status-path :loading)
      (assoc-in contracts/history-prefetch-active-instrument-id-path "perp:BTC")))

(defn- settled-prefetch-state
  [state]
  (-> state
      (assoc-in contracts/history-load-state-status-path :succeeded)
      (assoc-in contracts/history-prefetch-active-instrument-id-path nil)))

(defn- idle-wait-resolves-once-prefetch-settles!
  [{:keys [settle-after-ms] :as wait-case}]
  (let [store (atom (loading-prefetch-state))
        opts (into {}
                   (remove (fn [[_ v]] (= ::absent v)))
                   (select-keys wait-case [:poll-ms :timeout-ms]))]
    (js/setTimeout #(swap! store settled-prefetch-state) settle-after-ms)
    (and (pipeline-workflow/selection-prefetch-loading? @store)
         (-> (#'pipeline/wait-for-history-load-idle! store opts)
             (.then (fn [value]
                      (and (true? value)
                           (not (pipeline-workflow/selection-prefetch-loading? @store)))))))))

(deftest history-idle-wait-with-nil-or-absent-options-never-times-out-early-property-test
  (async done
    (-> (async-quick-check! 30 idle-wait-case-gen idle-wait-resolves-once-prefetch-settles!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))
