(ns hyperopen.views.portfolio.optimize.execution-order-table-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.portfolio.optimize.execution-order-table :as order-table]
            [replicant.core :as replicant-core]
            [replicant.mutation-log :as mlog]))

(def ^:private statuses
  [:ready :working :resting :submitted :skipped :failed :blocked])

(def ^:private phases
  [:staged :armed :running :done :partial :halted])

(def ^:private filters
  [:all :working :filled])

(def ^:private order-list-body-role
  "portfolio-optimizer-execution-order-list-body")

(def ^:private auto-exit-slot-role
  "portfolio-optimizer-execution-auto-exit-slot")

(def ^:private row-gen
  (gen/let [status (gen/elements statuses)
            side (gen/elements [:buy :sell])
            instrument-type (gen/elements [:perp :spot])
            exitable? gen/boolean
            exit? gen/boolean
            notional (gen/choose 1 5000)]
    {:status status
     :side side
     :instrument-type instrument-type
     :exitable? exitable?
     :exit? exit?
     :reason (when (= :skipped status) :already-resting)
     :quantity 1
     :order-type :limit
     :delta-notional-usd (if (= :buy side) notional (- notional))}))

(defn- number-rows
  [rows]
  (vec (map-indexed (fn [index row]
                      (let [id (str "perp:ASSET" index)]
                        (assoc row
                               :row-id id
                               :instrument-id id
                               :instrument-label id
                               :order-no (inc index))))
                    rows)))

(def ^:private rows-gen
  (gen/fmap number-rows (gen/vector row-gen 0 6)))

(def ^:private model-gen
  (gen/let [phase (gen/elements phases)
            order-filter (gen/elements filters)
            auto-exit? gen/boolean]
    {:phase phase
     :order-filter order-filter
     :auto-exit-excluded? auto-exit?
     :labels-by-instrument {}}))

(defn- demote-to-skipped
  [rows mask]
  (vec (map-indexed (fn [index row]
                      (if (nth mask index false)
                        (assoc row :status :skipped :reason :already-resting)
                        row))
                    rows)))

(def ^:private render-pair-gen
  (gen/let [model model-gen
            before rows-gen
            independent-after rows-gen
            mask (gen/vector gen/boolean 6)
            resume-style? gen/boolean]
    {:model model
     :before before
     :after (if resume-style?
              (demote-to-skipped before mask)
              independent-after)}))

(defn- reconcile-frames
  [frames]
  (loop [[hiccup & more] frames
         element nil
         vdom nil
         step 0]
    (if (nil? hiccup)
      {:ok? true}
      (let [result (try
                     (binding [replicant-core/*dispatch* (fn [& _] nil)]
                       (mlog/render element hiccup vdom))
                     (catch :default e {::error e}))]
        (if-let [error (::error result)]
          {:ok? false :step step :message (some-> error .-message)}
          (recur more (:element (:el result)) (:vdom result) (inc step)))))))

(defn- root-children
  [view]
  (vec (drop 2 view)))

(deftest order-list-reconciles-across-any-model-and-row-transition-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [model before after]} render-pair-gen]
                  (:ok? (reconcile-frames
                         [(order-table/order-table model before)
                          (order-table/order-table model after)
                          (order-table/order-table model before)]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest order-list-reconciles-when-filter-or-phase-changes-with-same-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [model-a model-gen
                               model-b model-gen
                               rows rows-gen]
                  (:ok? (reconcile-frames
                         [(order-table/order-table model-a rows)
                          (order-table/order-table model-b rows)]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest order-list-root-keeps-stable-div-slots-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [model model-gen
                               rows rows-gen]
                  (let [children (root-children (order-table/order-table model rows))
                        [_ body auto-exit-slot skipped & more] children]
                    (and (= 4 (count children))
                         (empty? more)
                         (every? #(= :div (first %)) (take 3 children))
                         (= order-list-body-role (get-in body [1 :data-role]))
                         (= auto-exit-slot-role (get-in auto-exit-slot [1 :data-role]))
                         (or (nil? skipped)
                             (= :details (first skipped)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
