(ns hyperopen.portfolio.optimizer.infrastructure.working-order-refresh-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.infrastructure.working-order-refresh
             :as working-order-refresh]))

(def ^:private still-working-fates
  #{:on-book :on-book-by-dex :filled-on-book :no-evidence})

(def ^:private resting-fates
  (conj still-working-fates :filled-off-book))

(def ^:private fate-gen
  (gen/elements [:on-book :on-book-by-dex :filled-on-book :no-evidence
                 :filled-off-book :submitted :error]))

(def ^:private attempts-gen
  (gen/vector (gen/vector fate-gen 0 4) 0 3))

(def ^:private own-wallet
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private optimizer-route-gen
  (gen/elements ["/portfolio/optimize" "/portfolio/optimize/draft"
                 "/portfolio/optimize/scenario/s1"]))

(def ^:private route-gen
  (gen/frequency [[3 optimizer-route-gen]
                  [1 (gen/elements ["/trade" "/portfolio" "" nil])]]))

(def ^:private wallet-gen
  (gen/frequency [[3 (gen/return own-wallet)]
                  [1 (gen/elements [nil "" "   "])]]))

(def ^:private op-gen
  (gen/frequency
   [[2 (gen/fmap (fn [r] [:route r]) route-gen)]
    [2 (gen/fmap (fn [w] [:wallet w]) wallet-gen)]
    [2 (gen/fmap (fn [a] [:attempts a]) attempts-gen)]
    [3 (gen/fmap (fn [[i f]] [:refate i f]) (gen/tuple gen/nat fate-gen))]
    [2 (gen/return [:noise])]
    [5 (gen/return [:tick])]]))

(def ^:private interval-ms-gen
  (gen/elements [nil 20000 5000 1234]))

(def ^:private scenario-gen
  (gen/tuple (gen/hash-map :route route-gen
                           :wallet wallet-gen
                           :attempts attempts-gen)
             (gen/vector op-gen 0 30)
             interval-ms-gen))

(defn- row-oid
  [attempt-index row-index]
  (+ 1000 (* 10 attempt-index) row-index))

(defn- ledger-row
  [oid fate]
  (if (contains? resting-fates fate)
    {:row-id (str "perp:R" oid)
     :instrument-id (str "perp:R" oid)
     :status :resting
     :response {:status "ok"
                :response {:data {:statuses [{:resting {:oid oid}}]}}}}
    {:row-id (str "perp:R" oid)
     :instrument-id (str "perp:R" oid)
     :status fate
     :response {:status "ok"
                :response {:data {:statuses [{:filled {:oid oid}}]}}}}))

(defn- feeds-for
  [oid fate]
  (case fate
    :on-book {:open [{:oid oid :coin "BTC" :sz "1"}]}
    :on-book-by-dex {:by-dex [{:oid oid :coin "TSM" :sz "1"}]}
    :filled-on-book {:open [{:oid oid :coin "BTC" :sz "0.5"}]
                     :fills [{:oid oid :coin "BTC" :px "100" :sz "0.5"}]}
    :filled-off-book {:fills [{:oid oid :coin "BTC" :px "100" :sz "1"}]}
    {}))

(defn- indexed-rows
  [attempts]
  (for [[a fates] (map-indexed vector attempts)
        [r fate] (map-indexed vector fates)]
    [a (row-oid a r) fate]))

(defn- model->state
  [{:keys [route wallet attempts noise]}]
  (let [rows (indexed-rows attempts)
        feeds (map (fn [[_ oid fate]] (feeds-for oid fate)) rows)]
    (-> {:router {:path route}
         :wallet {:address wallet}
         :noise (or noise 0)
         :orders {:open-orders-hydrated? true
                  :open-orders (vec (mapcat :open feeds))
                  :open-orders-snapshot-by-dex {"xyz" (vec (mapcat :by-dex feeds))}
                  :fills (vec (mapcat :fills feeds))}}
        (assoc-in contracts/execution-history-path
                  (vec (map-indexed
                        (fn [a fates]
                          {:attempt-id (str "exec_" a)
                           :rows (vec (map-indexed
                                       (fn [r fate] (ledger-row (row-oid a r) fate))
                                       fates))})
                        attempts))))))

(defn- latest-fates
  [model]
  (last (:attempts model)))

(defn- expected-gate?
  [{:keys [route wallet] :as model}]
  (boolean
   (and (str/starts-with? (str route) "/portfolio/optimize")
        (seq (str/trim (str wallet)))
        (some resting-fates (latest-fates model)))))

(defn- expected-working?
  [model]
  (boolean (some still-working-fates (latest-fates model))))

(defn- apply-op
  [model [kind a b]]
  (case kind
    :route (assoc model :route a)
    :wallet (assoc model :wallet a)
    :attempts (assoc model :attempts a)
    :refate (let [attempts (:attempts model)
                  last-index (dec (count attempts))
                  fates (last attempts)]
              (if (seq fates)
                (assoc-in model [:attempts last-index (mod a (count fates))] b)
                model))
    :noise (update model :noise (fnil inc 0))
    model))

(defn- fake-timers
  []
  (let [live (atom {})
        next-id (atom 0)
        dead-clears (atom 0)
        cadences (atom [])]
    {:live live
     :dead-clears dead-clears
     :cadences cadences
     :set-interval-fn (fn [f ms]
                        (let [id (swap! next-id inc)]
                          (swap! cadences conj ms)
                          (swap! live assoc id f)
                          id))
     :clear-interval-fn (fn [id]
                          (if (contains? @live id)
                            (swap! live dissoc id)
                            (swap! dead-clears inc)))
     :fire! (fn []
              (doseq [[id f] @live]
                (when (contains? @live id)
                  (f))))}))

(defn- next-poll-state
  [poll old-model new-model live-count]
  (let [was? (expected-gate? old-model)
        now? (expected-gate? new-model)]
    (cond
      (and was? now? (= :spent poll)
           (not= (:attempts old-model) (:attempts new-model)))
      (if (= 1 live-count) :armed :spent)

      (= was? now?) poll
      now? :armed
      :else :idle)))

(defn- cadence-ok?
  [cadences interval-ms]
  (every? #(= (or interval-ms 20000) %) cadences))

(defn- run-scenario
  [[initial ops interval-ms]]
  (let [{:keys [live dead-clears cadences set-interval-fn clear-interval-fn fire!]} (fake-timers)
        store (atom (model->state initial))
        refreshes (atom 0)
        _ (working-order-refresh/install-working-order-refresh!
           (cond-> {:store store
                    :refresh-open-orders! (fn [_] (swap! refreshes inc))
                    :set-interval-fn set-interval-fn
                    :clear-interval-fn clear-interval-fn}
             interval-ms (assoc :interval-ms interval-ms)))
        check (fn [step model poll expected-refreshes]
                (let [live-count (count @live)]
                  (when-not (and (<= live-count 1)
                                 (= (= :armed poll) (= 1 live-count))
                                 (= expected-refreshes @refreshes)
                                 (zero? @dead-clears)
                                 (cadence-ok? @cadences interval-ms))
                    {:step step
                     :model model
                     :expected-poll poll
                     :live-intervals live-count
                     :expected-refreshes expected-refreshes
                     :refreshes @refreshes
                     :dead-clears @dead-clears
                     :cadences @cadences})))
        initial-poll (if (expected-gate? initial) :armed :idle)]
    (loop [model initial
           poll initial-poll
           expected-refreshes 0
           remaining ops
           step 0]
      (if-let [failure (check step model poll expected-refreshes)]
        failure
        (if-let [op (first remaining)]
          (if (= :tick (first op))
            (let [working? (expected-working? model)
                  firing? (= :armed poll)]
              (fire!)
              (recur model
                     (if (and firing? (not working?)) :spent poll)
                     (if (and firing? working?) (inc expected-refreshes) expected-refreshes)
                     (rest remaining)
                     (inc step)))
            (let [model* (apply-op model op)]
              (reset! store (model->state model*))
              (recur model*
                     (next-poll-state poll model model* (count @live))
                     expected-refreshes
                     (rest remaining)
                     (inc step))))
          nil)))))

(deftest working-order-poll-follows-gate-and-self-stops-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (nil? (run-scenario scenario))))]
    (is (true? (:pass? result))
        (pr-str (some-> result :shrunk :smallest first run-scenario)
                (:shrunk result)))))

(deftest resting-run-on-optimizer-route-is-polled-on-its-first-tick-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [route (gen/elements ["/portfolio/optimize"
                                                    "/portfolio/optimize/draft"])
                               earlier attempts-gen
                               fates (gen/fmap (fn [[f more]] (into [f] more))
                                               (gen/tuple (gen/elements (vec still-working-fates))
                                                          (gen/vector fate-gen 0 3)))]
                  (let [{:keys [live cadences set-interval-fn clear-interval-fn fire!]} (fake-timers)
                        refreshes (atom 0)
                        store (atom (model->state
                                     {:route route
                                      :wallet "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                      :attempts (conj earlier fates)}))]
                    (working-order-refresh/install-working-order-refresh!
                     {:store store
                      :refresh-open-orders! (fn [_] (swap! refreshes inc))
                      :set-interval-fn set-interval-fn
                      :clear-interval-fn clear-interval-fn})
                    (let [armed-at-install (count @live)]
                      (fire!)
                      (and (= 1 armed-at-install)
                           (= [20000] @cadences)
                           (= 1 @refreshes)
                           (= 1 (count @live)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private settled-fates-gen
  (gen/fmap (fn [[more position]]
              (let [v (vec more)
                    i (mod position (inc (count v)))]
                (vec (concat (subvec v 0 i) [:filled-off-book] (subvec v i)))))
            (gen/tuple (gen/vector (gen/elements [:filled-off-book :submitted :error]) 0 3)
                       gen/nat)))

(def ^:private gate-preserving-op-gen
  (gen/one-of [(gen/fmap (fn [r] [:route r]) optimizer-route-gen)
               (gen/return [:noise])
               (gen/fmap (fn [[i f]] [:refate i f])
                         (gen/tuple gen/nat (gen/elements [:submitted :error])))
               (gen/return [:tick])]))

(deftest settled-run-stops-polling-and-stays-stopped-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [route optimizer-route-gen
                               earlier attempts-gen
                               fates settled-fates-gen
                               ops (gen/vector gate-preserving-op-gen 0 8)]
                  (let [{:keys [live set-interval-fn clear-interval-fn fire!]} (fake-timers)
                        refreshes (atom 0)
                        initial {:route route
                                 :wallet own-wallet
                                 :attempts (conj earlier fates)}
                        store (atom (model->state initial))]
                    (working-order-refresh/install-working-order-refresh!
                     {:store store
                      :refresh-open-orders! (fn [_] (swap! refreshes inc))
                      :set-interval-fn set-interval-fn
                      :clear-interval-fn clear-interval-fn})
                    (fire!)
                    (let [stopped-after-first-tick? (empty? @live)]
                      (reduce (fn [model op]
                                (if (= :tick (first op))
                                  (do (fire!) model)
                                  (let [model* (apply-op model op)]
                                    (reset! store (model->state model*))
                                    model*)))
                              initial
                              ops)
                      (and stopped-after-first-tick?
                           (empty? @live)
                           (zero? @refreshes))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
