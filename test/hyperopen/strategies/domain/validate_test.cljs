(ns hyperopen.strategies.domain.validate-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.strategies.domain.validate :as validate]
            [hyperopen.strategies.fixtures :as fixtures]))

(def document fixtures/document)

(defn- has-error?
  [errors path fragment]
  (boolean (some #(and (= path (:path %)) (str/includes? (:message %) fragment)) errors)))

(defn- step-index
  [id]
  (first (keep-indexed #(when (= id (:id %2)) %1) (get-in document [:schedule :steps]))))

(deftest weekend-document-is-valid-test
  (is (nil? (validate/validate-document document))))

(deftest spec-shape-errors-test
  (testing "a missing required key"
    (let [errors (validate/validate-document (dissoc document :schedule))]
      (is (has-error? errors [:schedule] "missing the required key :schedule"))))
  (testing "a value outside its contract set"
    (let [errors (validate/validate-document (assoc-in document [:targets :transform] :log))]
      (is (has-error? errors [:targets :transform] "invalid value :log"))))
  (testing "a non-map document"
    (is (seq (validate/validate-document "not a document")))))

(deftest unknown-operator-test
  (let [errors (validate/validate-document
                (assoc-in document [:universe :filter] [:and [:eval "x"] true]))]
    (is (has-error? errors [:universe :filter 1] "Unknown operator :eval"))))

(deftest arity-test
  (let [errors (validate/validate-document
                (assoc-in document [:targets :score] [:ln [:snapshot :signal :mid] 2]))]
    (is (has-error? errors [:targets :score] "takes exactly 1 argument but was given 2")))
  (let [errors (validate/validate-document
                (assoc-in document [:targets :score] [:clamp [:snapshot :signal :mid] 0]))]
    (is (has-error? errors [:targets :score] "takes exactly 3 arguments"))))

(deftest undeclared-step-test
  (let [errors (validate/validate-document
                (assoc-in document [:targets :score] [:ln [:/ [:snapshot :close :mid] [:snapshot :reference :mid]]]))]
    (is (has-error? errors [:targets :score 1 1] "snapshot step :close")))
  (testing "a step that is not a snapshot step"
    (let [errors (validate/validate-document
                  (assoc-in document [:targets :score] [:snapshot :entry :mid]))]
      (is (has-error? errors [:targets :score] "snapshot step :entry")))))

(deftest bad-field-test
  (let [errors (validate/validate-document
                (assoc-in document [:targets :score] [:snapshot :signal :volume]))]
    (is (has-error? errors [:targets :score] ":volume is not a snapshot field")))
  (let [errors (validate/validate-document
                (assoc-in document [:universe :filter] [:and [:market :sector] true]))]
    (is (has-error? errors [:universe :filter 1] ":sector is not a market field"))))

(deftest undeclared-param-test
  (let [errors (validate/validate-document
                (assoc-in document [:order-policy :slippage-cap-bps] [:param :slip]))]
    (is (has-error? errors [:order-policy :slippage-cap-bps] "parameter :slip"))))

(deftest default-out-of-bounds-test
  (let [errors (validate/validate-document
                (assoc-in document [:parameters :leverage :default] 9))]
    (is (has-error? errors [:parameters :leverage :default] "above its maximum 8")))
  (let [errors (validate/validate-document
                (assoc-in document [:parameters :minimum-eligible :default] 1))]
    (is (has-error? errors [:parameters :minimum-eligible :default] "below its minimum 2"))))

(deftest snapshot-after-entry-test
  (let [i (step-index :signal)
        errors (validate/validate-document
                (update-in document [:schedule :steps i] assoc :day :sunday :time "11:00"))]
    (is (has-error? errors [:schedule :steps i] "must come before the entry step :entry"))
    (is (has-error? errors [:schedule :steps (inc i)] "steps must run in order through the week"))))

(deftest schedule-order-wraps-through-the-week-test
  (let [steps [{:id :ref :kind :snapshot :day :sunday :time "22:00" :window-minutes 5 :missed :reconstruct}
               {:id :in :kind :enter :day :monday :time "01:00" :window-minutes 5 :missed :skip-run}
               {:id :out :kind :exit :day :monday :time "09:00" :window-minutes 5 :missed :resume}
               {:id :rec :kind :reconcile :day :monday :time "10:00" :window-minutes 5 :missed :resume}]
        wrapped (-> document
                    (assoc-in [:schedule :steps] steps)
                    (assoc-in [:targets :score] [:snapshot :ref :mid])
                    (assoc :eligibility {:minimum-count 2 :predicates []}))]
    (is (nil? (validate/validate-document wrapped)))))

(deftest step-count-test
  (let [steps (filterv #(not= :exit (:kind %)) (get-in document [:schedule :steps]))
        errors (validate/validate-document (assoc-in document [:schedule :steps] steps))]
    (is (has-error? errors [:schedule :steps] "exactly one :exit step; it has 0")))
  (let [steps (conj (get-in document [:schedule :steps])
                    {:id :entry-2 :kind :enter :day :sunday :time "21:00" :window-minutes 10 :missed :skip-run})
        errors (validate/validate-document (assoc-in document [:schedule :steps] steps))]
    (is (has-error? errors [:schedule :steps] "exactly one :enter step; it has 2"))))

(deftest invalid-clock-time-test
  (let [errors (validate/validate-document
                (assoc-in document [:schedule :steps 0 :time] "25:00"))]
    (is (has-error? errors [:schedule :steps 0 :time] "invalid clock time"))))

(deftest validate-parameters-test
  (is (nil? (validate/validate-parameters document fixtures/default-parameters)))
  (is (nil? (validate/validate-parameters document {:leverage 2})))
  (let [errors (validate/validate-parameters document {:leverage 9
                                                       :include-isolated? "yes"
                                                       :universe-coins "xyz:NVDA"
                                                       :minimum-eligible 1
                                                       :staleness-minutes "60"
                                                       :mystery 1})]
    (is (has-error? errors [:leverage] "above its maximum 8"))
    (is (has-error? errors [:minimum-eligible] "below its minimum 2"))
    (is (has-error? errors [:include-isolated?] "must be true or false"))
    (is (has-error? errors [:universe-coins] "list of coin names"))
    (is (has-error? errors [:staleness-minutes] "must be a number"))
    (is (has-error? errors [:mystery] "not a parameter of this strategy"))))
