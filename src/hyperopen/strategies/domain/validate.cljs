(ns hyperopen.strategies.domain.validate
  "Validation of strategy documents and sleeve parameter values
  (HO-SPEC-015 13.3). Every function returns nil when valid, otherwise a
  vector of `{:path [...] :message \"plain English\"}`. Nothing here throws
  on malformed input."
  (:require [cljs.spec.alpha :as s]
            [clojure.string :as str]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.expressions :as expressions]))

(def ^:private minutes-per-week 10080)

(def ^:private weekday-index
  {:monday 0 :tuesday 1 :wednesday 2 :thursday 3 :friday 4 :saturday 5 :sunday 6})

(defn- error
  [path message]
  {:path (vec path) :message message})

(defn- describe-path
  [path]
  (if (seq path)
    (str "The value at " (str/join " " (map pr-str path)))
    "The document"))

(defn- missing-key
  [pred]
  (let [form (s/abbrev pred)]
    (when (and (seq? form)
               (= 'contains? (first form))
               (keyword? (last form)))
      (last form))))

(defn- spec-problem->error
  [{:keys [in pred val]}]
  (if-let [k (missing-key pred)]
    (error (conj (vec in) k)
           (str (describe-path in) " is missing the required key " (pr-str k) "."))
    (error in
           (str (describe-path in) " has an invalid value " (pr-str val)
                "; it must satisfy " (pr-str (s/abbrev pred)) "."))))

(defn- spec-errors
  [document]
  (when-let [problems (::s/problems (s/explain-data ::contracts/document document))]
    (mapv spec-problem->error problems)))

(defn- literal?
  [x]
  (or (number? x) (boolean? x) (string? x) (keyword? x) (nil? x)))

(defn- snapshot-step-ids
  [document]
  (into #{}
        (comp (filter #(= :snapshot (:kind %))) (map :id))
        (get-in document [:schedule :steps])))

(defn- reference-errors
  [document path op args]
  (case op
    :param (let [[k] args]
             (when-not (contains? (:parameters document) k)
               [(error path (str "The expression reads parameter " (pr-str k)
                                 ", which is not declared in :parameters."))]))
    :snapshot (let [[step field] args]
                (cond-> []
                  (not (contains? (snapshot-step-ids document) step))
                  (conj (error path (str "The expression reads snapshot step " (pr-str step)
                                         ", which is not a :snapshot step in the schedule.")))
                  (not (contains? contracts/snapshot-fields field))
                  (conj (error path (str (pr-str field) " is not a snapshot field. Use one of "
                                         (str/join ", " (map pr-str (sort contracts/snapshot-fields))) ".")))))
    :market (let [[field] args]
              (when-not (contains? contracts/market-fields field)
                [(error path (str (pr-str field) " is not a market field. Use one of "
                                  (str/join ", " (map pr-str (sort contracts/market-fields))) "."))]))
    nil))

(defn- arity-message
  [op n]
  (let [[lo hi] (get expressions/arities op)]
    (str "The operator " (pr-str op) " takes "
         (cond
           (= lo hi) (str "exactly " lo)
           (nil? hi) (str "at least " lo)
           :else (str lo " to " hi))
         (if (= 1 lo hi) " argument" " arguments")
         " but was given " n ".")))

(def ^:private reference-operators #{:param :snapshot :market})

(defn expression-errors
  "Grammar and reference errors for one expression at `path`."
  [document path expr]
  (cond
    (literal? expr) []
    (not (vector? expr))
    [(error path (str "Expected a literal or an operator vector but found " (pr-str expr) "."))]

    (not (contains? contracts/expression-operators (first expr)))
    [(error path (str "Unknown operator " (pr-str (first expr)) ". Allowed operators are "
                      (str/join ", " (map pr-str (sort contracts/expression-operators))) "."))]

    :else
    (let [[op & args] expr
          args (vec args)
          n (count args)]
      (cond
        (not (expressions/arity-ok? op n)) [(error path (arity-message op n))]
        (contains? reference-operators op) (vec (reference-errors document path op args))
        :else (vec (mapcat (fn [i arg] (expression-errors document (conj (vec path) (inc i)) arg))
                           (range) args))))))

(defn- expression-sites
  [document]
  (concat
   [[[:universe :filter] (get-in document [:universe :filter])]
    [[:eligibility :minimum-count] (get-in document [:eligibility :minimum-count])]
    [[:targets :score] (get-in document [:targets :score])]]
   (when (contains? (:targets document) :cap-share)
     [[[:targets :cap-share] (get-in document [:targets :cap-share])]])
   (map-indexed (fn [i p] [[:eligibility :predicates i :test] (:test p)])
                (get-in document [:eligibility :predicates]))
   (map (fn [[k v]] [[:order-policy k] v]) (:order-policy document))
   (map (fn [[k v]] [[:risk-controls k] v]) (:risk-controls document))
   (map-indexed (fn [i f] [[:report-fields i :value] (:value f)]) (:report-fields document))))

(defn- all-expression-errors
  [document]
  (into [] (mapcat (fn [[path expr]] (expression-errors document path expr))) (expression-sites document)))

(defn- parameter-default-errors
  [document]
  (into []
        (mapcat (fn [[k {:keys [default min max kind]}]]
                  (let [path [:parameters k :default]]
                    (cond
                      (and (or (some? min) (some? max)) (not (number? default)))
                      [(error path (str "Parameter " (pr-str k) " has bounds but its default "
                                        (pr-str default) " is not a number."))]

                      (and (some? min) (some? max) (> min max))
                      [(error [:parameters k] (str "Parameter " (pr-str k) " has a minimum " min
                                                   " above its maximum " max "."))]

                      (and (some? min) (< default min))
                      [(error path (str "Parameter " (pr-str k) " default " default
                                        " is below its minimum " min "."))]

                      (and (some? max) (> default max))
                      [(error path (str "Parameter " (pr-str k) " default " default
                                        " is above its maximum " max "."))]

                      (and (= kind :boolean) (not (boolean? default)))
                      [(error path (str "Parameter " (pr-str k) " is a boolean but its default is "
                                        (pr-str default) "."))]

                      :else []))))
        (:parameters document)))

(defn- clock-minutes
  [time]
  (let [[_ hh mm] (re-matches #"(\d{2}):(\d{2})" (str time))
        h (js/parseInt hh 10)
        m (js/parseInt mm 10)]
    (when (and hh (< h 24) (< m 60))
      (+ (* 60 h) m))))

(defn- minute-of-week
  [{:keys [day time]}]
  (when-let [minutes (clock-minutes time)]
    (when-let [d (get weekday-index day)]
      (+ (* 1440 d) minutes))))

(defn- step-count-errors
  [steps]
  (into []
        (keep (fn [kind]
                (let [n (count (filter #(= kind (:kind %)) steps))]
                  (when (not= 1 n)
                    (error [:schedule :steps]
                           (str "The schedule needs exactly one " (pr-str kind)
                                " step; it has " n "."))))))
        [:enter :exit :reconcile]))

(defn- duplicate-id-errors
  [steps]
  (into []
        (keep (fn [[id n]]
                (when (> n 1)
                  (error [:schedule :steps] (str "Step id " (pr-str id) " is used " n " times.")))))
        (frequencies (map :id steps))))

(defn- order-errors
  [steps offsets]
  (into []
        (keep (fn [i]
                (when (< (nth offsets i) (nth offsets (dec i)))
                  (error [:schedule :steps i]
                         (str "Step " (pr-str (:id (nth steps i))) " is scheduled before the step "
                              (pr-str (:id (nth steps (dec i)))) " listed ahead of it; steps must run in order through the week.")))))
        (range 1 (count steps))))

(defn- snapshot-before-entry-errors
  [steps offsets]
  (when-let [entry-index (first (keep-indexed #(when (= :enter (:kind %2)) %1) steps))]
    (let [entry-offset (nth offsets entry-index)]
      (into []
            (keep-indexed (fn [i step]
                            (when (and (= :snapshot (:kind step))
                                       (>= (nth offsets i) entry-offset))
                              (error [:schedule :steps i]
                                     (str "Snapshot step " (pr-str (:id step))
                                          " must come before the entry step "
                                          (pr-str (:id (nth steps entry-index))) ".")))))
            steps))))

(defn- prior-volume-errors
  "A step's `:prior-volume` window must name two steps of the schedule, the
  `:from` step listed before the `:to` step."
  [steps]
  (let [index-of (into {} (map-indexed (fn [i step] [(:id step) i])) steps)]
    (vec (mapcat (fn [i {:keys [prior-volume] :as step}]
                    (when prior-volume
                      (let [{:keys [from to]} prior-volume
                            path [:schedule :steps i :prior-volume]]
                        (cond-> []
                          (not (contains? index-of from))
                          (conj (error path (str "Step " (pr-str (:id step)) " measures prior volume from "
                                                 (pr-str from) ", which is not a step in the schedule.")))
                          (not (contains? index-of to))
                          (conj (error path (str "Step " (pr-str (:id step)) " measures prior volume to "
                                                 (pr-str to) ", which is not a step in the schedule.")))
                          (and (contains? index-of from) (contains? index-of to)
                               (>= (index-of from) (index-of to)))
                          (conj (error path (str "Step " (pr-str (:id step)) " measures prior volume from "
                                                 (pr-str from) " to " (pr-str to)
                                                 "; the first must be listed before the second.")))))))
                 (range) steps))))

(defn- schedule-errors
  [document]
  (let [steps (vec (get-in document [:schedule :steps]))
        times (mapv minute-of-week steps)
        bad-times (into []
                        (keep-indexed (fn [i t]
                                        (when (nil? t)
                                          (error [:schedule :steps i :time]
                                                 (str "Step " (pr-str (:id (nth steps i)))
                                                      " has an invalid clock time " (pr-str (:time (nth steps i))) ".")))))
                        times)
        base (vec (concat (step-count-errors steps) (duplicate-id-errors steps) bad-times
                          (prior-volume-errors steps)))]
    (if (or (seq bad-times) (empty? steps))
      base
      (let [origin (first times)
            offsets (mapv #(mod (- % origin) minutes-per-week) times)]
        (into base (concat (order-errors steps offsets)
                           (snapshot-before-entry-errors steps offsets)))))))

(defn validate-document
  "nil when `document` is a valid strategy document, else a vector of
  `{:path :message}` errors. Shape errors from the contract spec are returned
  alone, since the deeper checks assume the shape."
  [document]
  (let [errors (or (spec-errors document)
                   (vec (concat (all-expression-errors document)
                                (parameter-default-errors document)
                                (schedule-errors document))))]
    (when (seq errors) errors)))

(defn- value-errors
  [k {:keys [kind min max]} value]
  (let [path [k]
        label (pr-str k)]
    (case kind
      :number (cond
                (not (and (number? value) (js/isFinite value)))
                [(error path (str "Parameter " label " must be a number but is " (pr-str value) "."))]
                (and (some? min) (< value min))
                [(error path (str "Parameter " label " is " value ", below its minimum " min "."))]
                (and (some? max) (> value max))
                [(error path (str "Parameter " label " is " value ", above its maximum " max "."))]
                :else [])
      :boolean (if (boolean? value)
                 []
                 [(error path (str "Parameter " label " must be true or false but is " (pr-str value) "."))])
      :coin-list (if (and (sequential? value) (every? #(and (string? %) (not (str/blank? %))) value))
                   []
                   [(error path (str "Parameter " label " must be a list of coin names but is " (pr-str value) "."))])
      [(error path (str "Parameter " label " has an unknown kind " (pr-str kind) "."))])))

(defn validate-parameters
  "nil when every value in `params` is a declared parameter of `document`, of
  the declared kind, and within bounds; else a vector of `{:path :message}`.
  Keys missing from `params` are not errors: the runtime fills defaults."
  [document params]
  (let [declared (:parameters document)
        errors (into []
                     (mapcat (fn [[k value]]
                               (if-let [spec (get declared k)]
                                 (value-errors k spec value)
                                 [(error [k] (str (pr-str k) " is not a parameter of this strategy."))])))
                     params)]
    (when (seq errors) errors)))
