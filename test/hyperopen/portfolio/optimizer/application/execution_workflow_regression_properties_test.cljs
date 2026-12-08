(ns hyperopen.portfolio.optimizer.application.execution-workflow-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.execution-workflow :as execution-workflow]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution :as execution-adapter]
            [hyperopen.test-support.async :as async-support]))

(def ^:private message-fns
  {:order-error-message execution-workflow/order-error-message
   :error-message execution-workflow/error-message})

(def ^:private padding-gen
  (gen/elements ["" " " "  " "\n"]))

(def ^:private core-text-gen
  (gen/fmap (fn [[head tail]] (str head tail))
            (gen/tuple (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghij0123456789$"))
                       (gen/fmap #(apply str %)
                                 (gen/vector (gen/elements (seq "abcdefghijklmnop qrstuvwxyz0123456789.$=")) 0 40)))))

(def ^:private padded-text-gen
  (gen/fmap (fn [[before core after]] {:raw (str before core after) :trimmed (str/trim core)})
            (gen/tuple padding-gen core-text-gen padding-gen)))

(def ^:private blank-text-gen
  (gen/elements ["" " " "   " "\t" "\n "]))

(def ^:private leaf-gen
  (gen/one-of [(gen/return nil)
               gen/small-integer
               (gen/fmap :raw padded-text-gen)
               blank-text-gen
               (gen/elements [:ok :err :resting])
               gen/boolean]))

(def ^:private structured-key-gen
  (gen/elements [:status :response :data :statuses :status :type :error :message :resting :oid]))

(def ^:private arbitrary-value-gen
  (gen/recursive-gen (fn [inner]
                       (gen/one-of [(gen/vector inner 0 3)
                                    (gen/map structured-key-gen inner {:max-elements 4})]))
                     leaf-gen))

(defn- readable-detail?
  [text]
  (and (string? text)
       (seq (str/trim text))
       (not (str/includes? text "{"))
       (not (str/includes? text "["))))

(defn- quick-check-passes?
  [property]
  (let [result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest error-detail-is-always-readable-text-never-a-printed-structure-property-test
  (quick-check-passes?
   (prop/for-all [value arbitrary-value-gen
                  fn-key (gen/elements (keys message-fns))]
     (readable-detail? ((get message-fns fn-key) value)))))

(def ^:private decoy-gen
  (gen/one-of [(gen/return nil) (gen/fmap :raw padded-text-gen) blank-text-gen]))

(def ^:private trailing-statuses-gen
  (gen/vector (gen/one-of [(gen/return "success")
                           (gen/fmap (fn [oid] {:resting {:oid oid}}) gen/nat)
                           (gen/fmap (fn [t] {:error (:raw t)}) padded-text-gen)])
              0 2))

(def ^:private hl-rejection-gen
  (gen/fmap (fn [[error-text status trailing top-error top-message]]
              {:error-text error-text
               :response (cond-> {:status status
                                  :response {:type "order"
                                             :data {:statuses (into [{:error (:raw error-text)}]
                                                                    trailing)}}}
                           (some? top-error) (assoc :error top-error)
                           (some? top-message) (assoc :message top-message))})
            (gen/tuple padded-text-gen
                       (gen/elements ["ok" "err"])
                       trailing-statuses-gen
                       decoy-gen
                       decoy-gen)))

(deftest first-status-error-is-the-detail-over-any-other-field-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [error-text response]} hl-rejection-gen
                  fn-key (gen/elements (keys message-fns))]
     (= (:trimmed error-text) ((get message-fns fn-key) response)))))

(def ^:private message-only-map-gen
  (gen/fmap (fn [[message statuses blank-error]]
              {:message message
               :value (cond-> {:message (:raw message)}
                        (seq statuses) (assoc :response {:data {:statuses statuses}})
                        (some? blank-error) (assoc :error blank-error))})
            (gen/tuple padded-text-gen
                       (gen/vector (gen/one-of [(gen/return "success")
                                                (gen/fmap (fn [b] {:error b}) blank-text-gen)])
                                   0 2)
                       (gen/one-of [(gen/return nil) blank-text-gen]))))

(deftest blank-errors-fall-through-to-the-trimmed-message-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [message value]} message-only-map-gen
                  fn-key (gen/elements (keys message-fns))]
     (= (:trimmed message) ((get message-fns fn-key) value)))))

(def ^:private top-level-error-map-gen
  (gen/fmap (fn [[error message response statuses]]
              {:error error
               :value (cond-> {:error (:raw error)}
                        (some? message) (assoc :message message)
                        (some? response) (assoc :response response)
                        (seq statuses) (update :response
                                               (fn [r]
                                                 (if (map? r) r {:data {:statuses statuses}}))))})
            (gen/tuple padded-text-gen
                       decoy-gen
                       (gen/one-of [(gen/return nil) (gen/fmap :raw padded-text-gen)])
                       (gen/vector (gen/one-of [(gen/return "success")
                                                (gen/fmap (fn [b] {:error b}) blank-text-gen)])
                                   0 2))))

(deftest top-level-error-is-the-detail-over-message-and-response-text-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [error value]} top-level-error-map-gen
                  fn-key (gen/elements (keys message-fns))]
     (= (:trimmed error) ((get message-fns fn-key) value)))))

(deftest thrown-errors-and-bare-strings-yield-their-trimmed-text-property-test
  (quick-check-passes?
   (prop/for-all [text padded-text-gen
                  blank blank-text-gen
                  fn-key (gen/elements (keys message-fns))]
     (let [f (get message-fns fn-key)]
       (and (= (:trimmed text) (f (js/Error. (:raw text))))
            (= (:trimmed text) (f (:raw text)))
            (readable-detail? (f (js/Error. blank)))
            (readable-detail? (f blank)))))))

(def ^:private submit-target
  {:owner-address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" :options {}})

(def ^:private rejection-shape-gen
  (gen/elements [:status-error :err-response]))

(defn- rejection-response
  [shape raw-text]
  (case shape
    :status-error {:status "ok"
                   :response {:type "order" :data {:statuses [{:error raw-text}]}}}
    :err-response {:status "err" :response raw-text}))

(def ^:private submit-case-gen
  (gen/hash-map :text padded-text-gen
                :shape rejection-shape-gen
                :stage (gen/elements [:pre-action :order])))

(defn- submit-row
  [stage]
  {:row-id "perp:BTC"
   :status :ready
   :request (cond-> {:action {:type "order" :orders [{:a 0 :b true :p "100" :s "1"}]}}
              (= :pre-action stage) (assoc :pre-actions [{:type "updateLeverage" :asset 0}]))})

(defn- stub-submit-order
  [{:keys [text shape stage]}]
  (fn [_store _address action]
    (js/Promise.resolve
     (if (or (= :order stage) (= "updateLeverage" (:type action)))
       (rejection-response shape (:raw text))
       {:status "ok" :response {:type "default"}}))))

(defn- submit-case!
  [submit-case]
  (-> (#'execution-adapter/submit-execution-row!
       (stub-submit-order submit-case)
       (atom {})
       submit-target
       (submit-row (:stage submit-case)))
      (.then (fn [row] {:case submit-case :row row}))))

(deftest rejected-row-detail-is-the-exchange-text-at-every-submit-stage-property-test
  (async done
    (let [cases (gen/sample submit-case-gen 60)]
      (-> (js/Promise.all (into-array (map submit-case! cases)))
          (.then (fn [outcomes]
                   (let [mismatches (remove (fn [{:keys [row] :as outcome}]
                                              (and (= :failed (:status row))
                                                   (= (get-in outcome [:case :text :trimmed])
                                                      (get-in row [:error :message]))))
                                            (array-seq outcomes))]
                     (is (empty? mismatches)
                         (pr-str (map (fn [{:keys [row] :as outcome}]
                                        {:case (:case outcome) :message (get-in row [:error :message])})
                                      (take 3 mismatches)))))
                   (done)))
          (.catch (async-support/unexpected-error done))))))
