(ns hyperopen.portfolio.optimizer.application.execution-regression-properties-surfaces-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.execution :as exec-actions]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as execution-vm]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution :as execution-adapter]
            [hyperopen.schema.contracts :as schema-contracts]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-order-table :as order-table]
            [hyperopen.views.portfolio.optimize.execution-run-text :as run-text]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]
            [hyperopen.views.portfolio.optimize.format :as opt-format]))

(defn- passes?
  [property]
  (let [result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-generated-async-cases
  [done cases run-case]
  (-> (reduce (fn [promise case]
                (.then promise
                       (fn [failures]
                         (.then (run-case case)
                                (fn [ok?] (if ok? failures (conj failures case)))))))
              (js/Promise.resolve [])
              cases)
      (.then (fn [failures]
               (is (empty? failures) (pr-str (first failures)))
               (done)))
      (.catch (async-support/unexpected-error done))))

(def ^:private agent-status-gen
  (gen/elements [:ready :locked :unlocking :not-ready :approving :error nil]))

(defn- confirm-state
  [agent-status ready-count order-type]
  (let [rows (mapv (fn [i]
                     {:row-id (str "perp:A" i)
                      :status :ready
                      :side (if (even? i) :buy :sell)
                      :instrument-type :perp
                      :delta-notional-usd 1000
                      :intent {:kind :perp-order :side :buy :quantity 1 :order-type order-type}})
                   (range ready-count))]
    {:wallet {:agent {:status agent-status}}
     :portfolio {:optimizer {:execution-modal
                             {:open? true
                              :phase :armed
                              :plan {:scenario-id "draft-1"
                                     :status :ready
                                     :execution-disabled? false
                                     :summary {:ready-count ready-count}
                                     :rows rows}
                              :default-order-type order-type
                              :overrides {}
                              :params {}}}}}))

(deftest confirm-execution-submits-only-when-agent-trading-is-ready-property-test
  (passes?
   (prop/for-all [agent-status agent-status-gen
                  ready-count (gen/choose 1 4)
                  order-type (gen/elements [:market :limit :passive :twap])]
     (let [effects (exec-actions/confirm-portfolio-optimizer-execution
                    (confirm-state agent-status ready-count order-type))
           effect-ids (set (map first effects))
           unlock (some #(when (= :effects/unlock-agent-trading (first %)) %) effects)]
       (and (= effects (schema-contracts/assert-emitted-effects!
                        effects {:phase :action-emission
                                 :action-id :actions/confirm-portfolio-optimizer-execution}))
            (= (= :ready agent-status)
               (contains? effect-ids :effects/execute-portfolio-optimizer-plan))
            (= (= :locked agent-status) (some? unlock))
            (= (not (contains? #{:ready :locked :unlocking} agent-status))
               (boolean (some #{[:effects/save [:wallet :agent :recovery-modal-open?] true]}
                              effects)))
            (if unlock
              (= [[:actions/confirm-portfolio-optimizer-execution]]
                 (:after-success-actions (second unlock)))
              true)
            (if (= :ready agent-status)
              true
              (seq effects)))))))

(deftest sub-lot-blocked-rows-label-in-plain-language-property-test
  (passes?
   (prop/for-all [sz-decimals (gen/choose 0 6)
                  fraction (gen/double* {:min 0.01 :max 0.99 :infinite? false :NaN? false})]
     (let [quantity (* fraction (js/Math.pow 10 (- sz-decimals)))
           plan (execution/build-execution-plan
                 {:scenario-id "scn"
                  :rebalance-preview {:rows [{:instrument-id "perp:X" :instrument-type :perp
                                              :coin "X" :status :ready :side :buy :price 10
                                              :quantity quantity
                                              :delta-notional-usd (* 10 quantity)}]}
                  :execution-assumptions {:default-order-type :market}})
           row (first (:rows (execution/build-execution-attempt
                              {:plan plan
                               :market-by-key {"perp:X" {:coin "X" :market-type :perp
                                                         :asset-id 1 :szDecimals sz-decimals}}})))
           label (opt-format/keyword-label (:reason row))]
       (and (= :blocked (:status row))
            (not (str/includes? label "-")))))))

(def ^:private run-status-gen
  (gen/elements [nil :executed :resting :partially-executed :failed :blocked :no-op]))

(deftest resting-run-reads-as-resting-phase-never-done-or-staged-property-test
  (passes?
   (prop/for-all [status run-status-gen
                  ui-phase (gen/elements [:staged :armed nil])
                  live-resting? gen/boolean]
     (let [phase (#'execution-vm/derive-phase {:submitting? false :ui-phase ui-phase
                                                :status status :live-resting? live-resting?})]
       (case status
         :resting (= :resting phase)
         :executed (= :done phase)
         true)))))

(def ^:private row-status-gen
  (gen/elements [:ready :working :submitted :resting :failed :blocked :skipped]))

(deftest execution-tab-counts-never-report-resting-orders-as-filled-property-test
  (passes?
   (prop/for-all [statuses (gen/vector row-status-gen 0 20)
                  phase (gen/elements [:staged :armed :running :done :resting :halted])]
     (let [rows (mapv (fn [s] {:status s}) statuses)
           by (frequencies statuses)
           counts (run-text/fill-counts rows)
           display (map #(#'order-table/row-display-state {:phase phase} %) rows)]
       (and (= (get by :submitted 0) (:filled counts))
            (= (get by :resting 0) (:resting counts))
            (= (+ (get by :ready 0) (get by :working 0) (get by :submitted 0)
                  (get by :resting 0) (get by :failed 0))
               (:total counts))
            (every? (fn [[status shown]]
                      (case status
                        :resting (and (= :resting shown)
                                      (#'order-table/row-visible? :working shown)
                                      (not (#'order-table/row-visible? :filled shown)))
                        :submitted (= :filled shown)
                        true))
                    (map vector statuses display)))))))

(deftest refresh-after-execution-fires-for-any-live-order-property-test
  (passes?
   (prop/for-all [statuses (gen/vector row-status-gen 0 10)
                  address (gen/elements [nil "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"])
                  cancellations (gen/elements [nil {:status :ok} {:status :failed}])]
     (let [dispatched (atom [])
           open-orders (atom 0)
           ledger (cond-> {:rows (mapv (fn [s] {:status s}) statuses)}
                    cancellations (assoc :cancellations cancellations))
           live? (some #{:submitted :resting} statuses)]
       (#'execution-adapter/refresh-after-execution!
        {:dispatch! (fn [_ _ effects] (swap! dispatched conj effects))
         :refresh-open-orders! (fn [_] (swap! open-orders inc))}
        (atom {}) address ledger)
       (and (= (boolean (and address (or live? (= {:status :ok} cancellations))))
               (= 1 (count @dispatched)))
            (= (boolean (and address (some #{:resting} statuses)))
               (= 1 @open-orders)))))))

(def ^:private ok-status-entry-gen
  (gen/one-of [(gen/fmap (fn [[sz px]] {:filled {:totalSz (str sz) :avgPx (str px) :oid 7}})
                         (gen/tuple (gen/choose 1 100) (gen/choose 1 100)))
               (gen/fmap (fn [oid] {:resting {:oid oid}}) gen/nat)
               (gen/return "success")]))

(def ^:private target {:owner-address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})

(defn- ready-row-with-action
  [action]
  {:row-id "perp:X" :status :ready :side :buy :price 50 :quantity 1
   :delta-notional-usd 50
   :request {:action action}})

(deftest submitted-row-status-follows-exchange-acknowledgement-property-test
  (async done
    (run-generated-async-cases
     done
     (gen/sample (gen/vector ok-status-entry-gen 1 3) 80)
     (fn [statuses]
       (let [resp {:status "ok" :response {:type "order" :data {:statuses statuses}}}
             filled? (some #(and (map? %) (contains? % :filled)) statuses)
             resting? (some #(and (map? %) (contains? % :resting)) statuses)]
         (.then (#'execution-adapter/submit-execution-row!
                 (fn [& _] (js/Promise.resolve resp))
                 (atom {})
                 target
                 (ready-row-with-action {:type "order"
                                         :orders [{:a 1 :b true :p "50" :s "1" :r false
                                                   :t {:limit {:tif "Ioc"}}}]}))
                (fn [row]
                  (= (cond filled? :submitted resting? :resting :else :submitted)
                     (:status row)))))))))

(def ^:private price-text-gen
  (gen/fmap (fn [[whole fraction]] (str whole "." fraction))
            (gen/tuple (gen/choose 0 999) (gen/choose 1 99999))))

(def ^:private resting-reply
  {:status "ok" :response {:type "order" :data {:statuses [{:resting {:oid 99}}]}}})

(defn- crossing-rejection
  [[bid ask asset]]
  {:status "ok"
   :response {:type "order"
              :data {:statuses
                     [{:error (str "Post only order would have immediately matched, bbo was "
                                   bid "@" ask ". asset=" asset)}]}}})

(def ^:private crossing-rejection-gen
  (gen/fmap crossing-rejection
            (gen/tuple price-text-gen price-text-gen (gen/choose 0 300))))

(def ^:private exchange-reply-gen
  (gen/frequency
   [[3 crossing-rejection-gen]
    [1 (gen/return {:status "ok"
                    :response {:type "order"
                               :data {:statuses [{:error "Insufficient margin to place order."}]}}})]
    [1 (gen/fmap (fn [oid] {:status "ok"
                            :response {:type "order" :data {:statuses [{:resting {:oid oid}}]}}})
                 gen/nat)]]))

(defn- post-only-cross-touch
  [resp]
  (when-let [[_ bid ask] (some->> (get-in resp [:response :data :statuses 0 :error])
                                  (re-find #"bbo was (\S+)@(\S+)\. asset"))]
    {:bid bid :ask ask}))

(defn- reprice-laws-hold?
  [original submitted replies settled]
  (let [single-alo? (and (= 1 (count (:orders original)))
                         (= "Alo" (get-in original [:orders 0 :t :limit :tif])))
        buy? (get-in original [:orders 0 :b])
        n (count submitted)]
    (and (= original (first submitted))
         (<= 1 n 3)
         (= settled (nth replies (dec n)))
         (if single-alo? true (= 1 n))
         (every? (fn [i]
                   (let [touch (post-only-cross-touch (nth replies (dec i)))]
                     (and touch
                          (= (assoc-in original [:orders 0 :p] (if buy? (:bid touch) (:ask touch)))
                             (nth submitted i)))))
                 (range 1 n))
         (if (and single-alo? (< n 3))
           (nil? (post-only-cross-touch (nth replies (dec n))))
           true))))

(deftest post-only-rejection-reprices-to-own-side-touch-and-retries-boundedly-property-test
  (async done
    (run-generated-async-cases
     done
     (gen/sample (gen/tuple gen/boolean
                            (gen/elements ["Alo" "Alo" "Alo" "Gtc" "Ioc"])
                            (gen/frequency [[3 (gen/return 1)] [1 (gen/return 2)]])
                            (gen/vector exchange-reply-gen 3))
                 100)
     (fn [[buy? tif order-count replies]]
       (let [order {:a 197 :b buy? :p "0.004822" :s "100" :r false :t {:limit {:tif tif}}}
             original {:type "order" :orders (vec (repeat order-count order)) :grouping "na"}
             submitted (atom [])]
         (.then (#'execution-adapter/submit-with-reprice!
                 (fn [_store _address action]
                   (swap! submitted conj action)
                   (js/Promise.resolve (get replies (dec (count @submitted)) resting-reply)))
                 (atom {})
                 target
                 original
                 @#'execution-adapter/post-only-reprice-attempts)
                (fn [settled]
                  (reprice-laws-hold? original @submitted replies settled))))))))

(deftest submitted-passive-row-rests-after-crossing-rejections-property-test
  (async done
    (run-generated-async-cases
     done
     (gen/sample (gen/tuple gen/boolean
                            (gen/vector crossing-rejection-gen 0 2)
                            (gen/elements [resting-reply
                                           {:status "ok"
                                            :response {:type "order"
                                                       :data {:statuses [{:filled {:totalSz "100"
                                                                                   :avgPx "0.0048"
                                                                                   :oid 5}}]}}}]))
                 60)
     (fn [[buy? rejections final-reply]]
       (let [action {:type "order"
                     :orders [{:a 197 :b buy? :p "0.004822" :s "100" :r false
                               :t {:limit {:tif "Alo"}}}]
                     :grouping "na"}
             replies (conj rejections final-reply)
             submitted (atom [])]
         (.then (#'execution-adapter/submit-execution-row!
                 (fn [_store _address submitted-action]
                   (swap! submitted conj submitted-action)
                   (js/Promise.resolve (get replies (dec (count @submitted)) resting-reply)))
                 (atom {})
                 target
                 (ready-row-with-action action))
                (fn [row]
                  (and (= (count replies) (count @submitted))
                       (= (execution/settled-row-status final-reply) (:status row))
                       (reprice-laws-hold? action @submitted replies final-reply)))))))))

(deftest completed-run-bands-report-blocked-rows-as-unsent-exclusions-property-test
  (passes?
   (prop/for-all [statuses (gen/vector (gen/elements [:submitted :resting :blocked :skipped]) 1 20)]
     (let [rows (mapv (fn [s] {:status s}) statuses)
           blocked (count (filter #{:blocked} statuses))
           note (str blocked " below minimum (not sent)")
           done-text (hiccup/node-text (#'execution-tab/done-band rows))
           resting-text (hiccup/node-text (#'execution-tab/resting-band {} rows))]
       (and (= (pos? blocked) (str/includes? done-text note))
            (= (pos? blocked) (str/includes? resting-text note)))))))

(def ^:private message-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "abcdefghij klmnop:,.0123456789")) 1 160)))

(deftest rejected-row-surfaces-exchange-message-property-test
  (passes?
   (prop/for-all [message message-gen
                  reason (gen/elements [nil :order-rejected :below-min-notional])]
     (let [cell (#'order-table/state-cell :failed (cond-> {:status :failed
                                                           :error {:message message}}
                                                    reason (assoc :reason reason)))
           shown (hiccup/find-by-data-role cell "portfolio-optimizer-execution-row-error")
           shown-text (hiccup/node-text shown)
           visible (str/replace shown-text #"…$" "")]
       (and (= message (:title (hiccup/node-attrs cell)))
            (some? shown)
            (<= (count shown-text) 72)
            (str/starts-with? message visible)
            (if (<= (count message) 72) (= message shown-text) true))))))
