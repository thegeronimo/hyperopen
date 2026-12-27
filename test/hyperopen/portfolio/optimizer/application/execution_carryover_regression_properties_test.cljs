(ns hyperopen.portfolio.optimizer.application.execution-carryover-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.execution :as exec-actions]
            [hyperopen.portfolio.optimizer.application.execution-carryover :as carryover]
            [hyperopen.portfolio.optimizer.application.execution-cloid :as cloid]
            [hyperopen.portfolio.optimizer.application.execution-open-orders :as open-orders]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as execution-vm]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.runtime-catalog :as runtime-catalog]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as optimizer-adapters]
            [hyperopen.schema.contracts :as schema-contracts]
            [hyperopen.schema.runtime-registration.portfolio :as portfolio-registration]))

(def ^:private source-precedence
  [:ws :snapshot :by-dex :wd2])

(def ^:private coin-gen
  (gen/elements ["BTC" "ORCL" "ETH" "xyz:ORCL" "flx:GOLD"]))

(def ^:private dex-gen
  (gen/elements ["xyz" "flx" "vntl" ""]))

(def ^:private hex-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "0123456789abcdefABCDEF")) 24)))

(def ^:private cloid-gen
  (gen/one-of
   [(gen/return nil)
    (gen/fmap (fn [[hex upper? pad?]]
                (let [raw (str cloid/optimizer-cloid-prefix hex)
                      cased (if upper? (str/upper-case raw) raw)]
                  (if pad? (str "  " cased " ") cased)))
              (gen/tuple hex-gen gen/boolean gen/boolean))
    (gen/fmap #(str "0xdeadbeef" %) hex-gen)]))

(def ^:private sources-gen
  (gen/fmap (fn [picks]
              (vec (distinct picks)))
            (gen/vector (gen/elements source-precedence) 1 4)))

(defn- order-spec-gen
  [oid]
  (gen/hash-map :oid (gen/return oid)
                :oid-as-string? gen/boolean
                :coin coin-gen
                :cloid cloid-gen
                :nested? gen/boolean
                :sources sources-gen
                :dex dex-gen))

(def ^:private order-specs-gen
  (gen/bind (gen/set (gen/choose 1 99999) {:max-elements 8})
            (fn [oids]
              (apply gen/tuple (map order-spec-gen oids)))))

(def ^:private container-gen
  (gen/elements [:vector :ws-payload :open-orders-key :data-key :lone-order]))

(defn- wrap-rows
  [container rows]
  (case container
    :vector (vec rows)
    :lone-order (if (and (= 1 (count rows)) (map? (:order (first rows))))
                  (first rows)
                  (vec rows))
    :ws-payload {:dex "" :user "0xabc" :orders (vec rows)}
    :open-orders-key {:openOrders (vec rows)}
    :data-key {:data (vec rows)}))

(defn- spec-row
  [{:keys [oid oid-as-string? coin cloid nested?]}]
  (let [base (cond-> {:oid (if oid-as-string? (str oid) oid)
                      :coin coin
                      :side "B"
                      :sz "1"
                      :limitPx "10"}
               (some? cloid) (assoc :cloid cloid))]
    (if nested? {:order base} base)))

(defn- rows-for-source
  [specs source]
  (map spec-row (filter #(some #{source} (:sources %)) specs)))

(defn- by-dex-value
  [specs containers]
  (let [by-dex-specs (filter #(some #{:by-dex} (:sources %)) specs)]
    (into {}
          (map (fn [[dex dex-specs]]
                 [dex (wrap-rows (get containers dex :vector) (map spec-row dex-specs))]))
          (group-by :dex by-dex-specs))))

(defn- build-orders-state
  [{:keys [specs hydrated? containers noise?]}]
  (let [ws-rows (cond-> (vec (rows-for-source specs :ws))
                  noise? (conj {:coin "NOISE" :side "A"}))]
    {:orders {:open-orders-hydrated? hydrated?
              :open-orders (wrap-rows (:ws containers) ws-rows)
              :open-orders-snapshot (wrap-rows (:snapshot containers)
                                               (rows-for-source specs :snapshot))
              :open-orders-snapshot-by-dex (by-dex-value specs containers)}
     :webdata2 {:openOrders (wrap-rows (:wd2 containers)
                                       (rows-for-source specs :wd2))}}))

(def ^:private containers-gen
  (gen/hash-map :ws container-gen
                :snapshot container-gen
                :wd2 container-gen
                "xyz" container-gen
                "flx" container-gen
                "vntl" container-gen
                "" container-gen))

(def ^:private scenario-gen
  (gen/hash-map :specs order-specs-gen
                :hydrated? gen/boolean
                :containers containers-gen
                :noise? gen/boolean))

(defn- winning-source
  [{:keys [sources]}]
  (first (filter (set sources) source-precedence)))

(defn- expected-coin
  [{:keys [coin dex] :as spec}]
  (if (and (= :by-dex (winning-source spec))
           (seq dex)
           (not (str/includes? coin ":")))
    (str dex ":" coin)
    coin))

(defn- expected-coin-by-oid
  [specs]
  (into {} (map (fn [spec] [(str (:oid spec)) (expected-coin spec)])) specs))

(defn- row-oid-text
  [row]
  (str (or (:oid row) (get-in row [:order :oid]))))

(defn- row-coin-text
  [row]
  (or (:coin row) (get-in row [:order :coin])))

(defn- book-known?
  [{:keys [specs hydrated?]}]
  (or hydrated? (seq specs)))

(defn- quick-check-passes?
  [property]
  (let [result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-order-rows-yields-one-row-per-oid-across-every-source-and-shape-property-test
  (quick-check-passes?
   (prop/for-all [scenario scenario-gen]
     (let [rows (carryover/open-order-rows (build-orders-state scenario))]
       (and (= (count rows) (count (:specs scenario)))
            (= (expected-coin-by-oid (:specs scenario))
               (into {} (map (juxt row-oid-text row-coin-text)) rows)))))))

(def ^:private perp-dexs-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap vec (gen/set (gen/elements ["xyz" "flx" "vntl"])))]))

(defn- every-named-dex-snapshotted?
  [{:keys [specs containers]} perp-dexs]
  (and (sequential? perp-dexs)
       (every? #(contains? (by-dex-value specs containers) %) perp-dexs)))

(deftest open-oids-is-the-union-of-every-source-once-the-whole-book-is-known-property-test
  (quick-check-passes?
   (prop/for-all [scenario scenario-gen
                  perp-dexs perp-dexs-gen]
     (let [oids (carryover/open-oids (cond-> (build-orders-state scenario)
                                       (some? perp-dexs) (assoc :perp-dexs perp-dexs)))]
       (if (and (book-known? scenario)
                (every-named-dex-snapshotted? scenario perp-dexs))
         (= (into #{} (map (comp str :oid)) (:specs scenario)) oids)
         (nil? oids))))))

(def ^:private carryover-scenario-gen
  (gen/bind scenario-gen
            (fn [scenario]
              (let [present (mapv :oid (:specs scenario))]
                (gen/fmap (fn [[kept absent with-blank? as-string?]]
                            (assoc scenario
                                   :carryover
                                   (vec (concat (map (fn [oid]
                                                       {:oid (if as-string? (str oid) oid)
                                                        :asset-id 7})
                                                     (concat kept absent))
                                                (when with-blank? [{:oid nil :asset-id 1}])))))
                          (gen/tuple (if (seq present)
                                       (gen/fmap distinct (gen/vector (gen/elements present) 0 4))
                                       (gen/return []))
                                     (gen/set (gen/choose 100000 100100) {:max-elements 3})
                                     gen/boolean
                                     gen/boolean))))))

(defn- expected-live-carryover
  [{:keys [specs carryover] :as scenario}]
  (let [present (into #{} (map (comp str :oid)) specs)
        usable (filterv #(some? (:oid %)) carryover)]
    (if (book-known? scenario)
      (filterv #(contains? present (str (:oid %))) usable)
      usable)))

(deftest live-resting-carryover-keeps-exactly-the-entries-still-on-any-book-source-property-test
  (quick-check-passes?
   (prop/for-all [scenario carryover-scenario-gen]
     (= (expected-live-carryover scenario)
        (carryover/live-resting-carryover (build-orders-state scenario)
                                          (:carryover scenario))))))

(defn- normalized-cloid
  [cloid]
  (when (some? cloid)
    (let [text (str/lower-case (str/trim cloid))]
      (when (seq text) text))))

(deftest live-open-orders-normalizes-every-row-from-every-source-property-test
  (quick-check-passes?
   (prop/for-all [scenario scenario-gen]
     (let [rows (cloid/live-open-orders (build-orders-state scenario))
           expected (into {}
                          (map (fn [spec]
                                 [(str (:oid spec))
                                  {:coin (expected-coin spec)
                                   :cloid (normalized-cloid (:cloid spec))
                                   :side "B"
                                   :sz "1"
                                   :limit-px "10"}]))
                          (:specs scenario))]
       (and (= (count rows) (count (:specs scenario)))
            (= expected
               (into {}
                     (map (fn [row]
                            [(str (:oid row)) (select-keys row [:coin :cloid :side :sz :limit-px])]))
                     rows)))))))

(defn- optimizer-owned-oids
  [specs]
  (into #{}
        (comp (filter #(cloid/optimizer-cloid? (:cloid %)))
              (map (comp str :oid)))
        specs))

(defn- expected-auto-cancel-oids
  [scenario]
  (into (optimizer-owned-oids (:specs scenario))
        (map (comp str :oid))
        (expected-live-carryover scenario)))

(defn- state-with-carryover
  [scenario]
  (assoc-in (build-orders-state scenario)
            contracts/execution-resting-carryover-path
            (:carryover scenario)))

(deftest confirm-cancels-every-live-carryover-and-optimizer-tagged-order-from-any-source-property-test
  (quick-check-passes?
   (prop/for-all [scenario carryover-scenario-gen]
     (let [plan (open-orders/with-cancels (state-with-carryover scenario) {:rows []} nil)
           expected (expected-auto-cancel-oids scenario)
           cancels (:cancel-orders plan)]
       (if (empty? expected)
         (nil? cancels)
         (and (= expected (into #{} (map (comp str :oid)) cancels))
              (= (count expected) (count cancels))))))))

(deftest execution-tab-counts-every-live-carryover-and-optimizer-tagged-order-property-test
  (quick-check-passes?
   (prop/for-all [scenario carryover-scenario-gen]
     (let [state (assoc-in (state-with-carryover scenario)
                           contracts/execution-modal-path
                           {:plan {:rows []}})]
       (= (count (expected-auto-cancel-oids scenario))
          (:carryover-count (execution-vm/execution-tab-model state)))))))

(deftest staging-execution-always-refreshes-open-order-snapshots-property-test
  (quick-check-passes?
   (prop/for-all [scenario scenario-gen
                  with-draft? gen/boolean]
     (let [state (cond-> (build-orders-state scenario)
                   with-draft? (assoc-in [:portfolio :optimizer :draft] {:id "draft-1"}))
           effects (exec-actions/open-portfolio-optimizer-execution state)]
       (and (some #(= [:effects/refresh-portfolio-optimizer-open-orders] %) effects)
            (= effects (schema-contracts/assert-emitted-effects!
                        effects
                        {:phase :action-emission
                         :action-id :actions/open-portfolio-optimizer-execution})))))))

(def ^:private wallet-address-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(str "0x" (apply str %))
                         (gen/vector (gen/elements (seq "0123456789abcdef")) 40))]))

(def ^:private refresh-open-orders-effect-id
  :effects/refresh-portfolio-optimizer-open-orders)

(defn- registered-effect-handler
  [effect-id]
  (when-let [handler-key (some (fn [[registered-id handler-key]]
                                 (when (= effect-id registered-id) handler-key))
                               portfolio-registration/effect-binding-rows)]
    (get-in (runtime-catalog/effect-deps nil) [:portfolio-optimizer handler-key])))

(defn- dispatch-staged-refresh!
  [store]
  (let [emitted (exec-actions/open-portfolio-optimizer-execution @store)
        refresh-effects (filter #(= refresh-open-orders-effect-id (first %)) emitted)]
    (doseq [[effect-id & args] refresh-effects]
      (if-let [handler (registered-effect-handler effect-id)]
        (apply handler nil store args)
        (throw (js/Error. (str "no registered handler for " effect-id)))))
    (count refresh-effects)))

(deftest staged-open-order-refresh-reaches-the-connected-wallet-through-the-registered-runtime-property-test
  (quick-check-passes?
   (prop/for-all [address wallet-address-gen
                  scenario scenario-gen]
     (let [calls (atom [])
           store (atom (cond-> (build-orders-state scenario)
                         address (assoc :wallet {:address address})))
           dispatched (with-redefs [order-effects/refresh-account-surfaces-after-order-mutation!
                                    (fn [_store refreshed-address]
                                      (swap! calls conj refreshed-address))
                                    optimizer-adapters/*request-twap-history!*
                                    (fn [& _] (js/Promise.resolve []))]
                        (try
                          (dispatch-staged-refresh! store)
                          (catch :default _ :unhandled)))]
       (and (= 1 dispatched)
            (= (if address [address] []) @calls))))))
