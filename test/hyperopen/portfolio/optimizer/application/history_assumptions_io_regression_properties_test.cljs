(ns hyperopen.portfolio.optimizer.application.history-assumptions-io-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-assumptions-io :as io]))

(def ^:private tickers
  ["AAVE" "SOL" "DOGE" "AVAX" "NEAR" "APT" "ARB" "OP"])

(def ^:private unknown-tickers
  ["ZZQ" "QQX" "NOPE"])

(defn- perp-id
  [ticker]
  (str "perp:" ticker))

(def ^:private split-gen
  (gen/bind (gen/shuffle tickers)
            (fn [shuffled]
              (gen/fmap (fn [[universe-size twins]]
                          {:universe-tickers (vec (take universe-size shuffled))
                           :pool-tickers (vec (drop universe-size shuffled))
                           :spot-twins (set twins)})
                        (gen/tuple (gen/choose 1 3)
                                   (gen/vector (gen/elements tickers) 0 3))))))

(defn- universe-instruments
  [universe-tickers]
  (mapv (fn [ticker] {:instrument-id (perp-id ticker) :coin ticker :market-type :perp})
        universe-tickers))

(defn- pool-instruments
  [pool-tickers spot-twins]
  (into (mapv (fn [ticker] {:key (perp-id ticker) :coin ticker :market-type :perp})
              pool-tickers)
        (map (fn [ticker] {:key (str "spot:" ticker) :coin ticker :market-type :spot}))
        (sort spot-twins)))

(def ^:private text-form-gen
  (gen/elements [:id :ticker :lower-id :lower-ticker :mixed-id :foreign-prefix :lower-foreign-prefix]))

(defn- spell-text
  [form ticker]
  (case form
    :id (perp-id ticker)
    :ticker ticker
    :lower-id (str/lower-case (perp-id ticker))
    :lower-ticker (str/lower-case ticker)
    :mixed-id (str "Perp:" ticker)
    :foreign-prefix (str "spot:" ticker)
    :lower-foreign-prefix (str/lower-case (str "xyz:" ticker))))

(def ^:private id-forms
  #{:id :lower-id :mixed-id})

(defn- unambiguous-form
  [spot-twins ticker form]
  (if (and (contains? spot-twins ticker) (not (contains? id-forms form)))
    :lower-id
    form))

(def ^:private field-gen
  (gen/elements [:instrument-id :symbol]))

(def ^:private key-style-gen
  (gen/elements [:keyword :string]))

(defn- field-key
  [key-style field]
  (if (= :string key-style) (name field) field))

(def ^:private ref-spelling-gen
  (gen/hash-map :shape (gen/elements [:map :map :bare])
                :form text-form-gen
                :field field-gen
                :key-style key-style-gen
                :weight (gen/choose 1 9)))

(defn- spell-ref
  [{:keys [shape form field key-style weight]} ticker]
  (let [text (spell-text form ticker)]
    (if (= :bare shape)
      text
      {(field-key key-style field) text
       (field-key key-style :weight) weight})))

(def ^:private import-case-gen
  (gen/bind split-gen
            (fn [{:keys [universe-tickers pool-tickers] :as split}]
              (let [target (first universe-tickers)
                    candidates (vec (concat (rest universe-tickers) pool-tickers))]
                (gen/bind (gen/choose 1 (min 4 (count candidates)))
                          (fn [n]
                            (gen/hash-map
                             :split (gen/return split)
                             :target (gen/return target)
                             :members (gen/fmap #(vec (take n %)) (gen/shuffle candidates))
                             :member-spellings (gen/vector ref-spelling-gen n)
                             :unknowns (gen/vector (gen/tuple (gen/elements unknown-tickers)
                                                              ref-spelling-gen)
                                                   0 3)
                             :target-spelling (gen/hash-map :form text-form-gen
                                                            :field field-gen
                                                            :key-style key-style-gen))))))))

(defn- interleave-unknowns
  [known-refs unknown-refs]
  (vec (concat (take 1 known-refs) unknown-refs (drop 1 known-refs))))

(defn- target-entry
  [{:keys [form field key-style]} ticker approach extra]
  (merge {(field-key key-style field) (spell-text form ticker)
          (field-key key-style :approach) approach}
         extra))

(defn- run-import
  [{:keys [split]} entry]
  (io/import-plan {:assumptions {}
                   :universe (universe-instruments (:universe-tickers split))
                   :proxy-pool (pool-instruments (:pool-tickers split) (:spot-twins split))
                   :data {"assets" [entry]}}))

(defn- quick-check-passes?
  [property]
  (let [result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest proxy-basket-is-identical-under-every-reference-spelling-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [split target members member-spellings unknowns] :as import-case} import-case-gen]
     (let [known-refs (mapv (fn [spelling ticker]
                              (spell-ref (update spelling :form
                                                 #(unambiguous-form (:spot-twins split) ticker %))
                                         ticker))
                            member-spellings
                            members)
           unknown-refs (mapv (fn [[ticker spelling]] (spell-ref spelling ticker)) unknowns)
           entry {"instrument-id" (perp-id target)
                  "approach" "proxy"
                  "proxies" (interleave-unknowns known-refs unknown-refs)}
           plan (run-import import-case entry)]
       (and (= :ok (:status plan))
            (= 1 (:applied plan))
            (= (count unknowns) (:skipped-proxies plan))
            (= (mapv perp-id members)
               (get-in plan [:assumptions (perp-id target) :proxy :instrument-ids])))))))

(deftest target-asset-resolves-under-every-reference-spelling-property-test
  (quick-check-passes?
   (prop/for-all [{:keys [target target-spelling members] :as import-case} import-case-gen
                  approach (gen/elements ["conservative" "proxy"])]
     (let [entry (target-entry target-spelling target approach
                               {"proxies" (mapv perp-id members)})
           plan (run-import import-case entry)]
       (and (= :ok (:status plan))
            (= 0 (:unknown plan))
            (= [(perp-id target)] (:applied-instrument-ids plan)))))))

(def ^:private count-fields
  [:unchanged :unknown :invalid :skipped-proxies])

(def ^:private summary-gen
  (gen/hash-map :applied (gen/one-of [(gen/return 0) (gen/choose 1 5)])
                :unchanged (gen/choose 0 6)
                :unknown (gen/choose 0 6)
                :invalid (gen/choose 0 6)
                :skipped-proxies (gen/choose 0 6)))

(deftest import-message-reports-every-count-whether-or-not-anything-applied-property-test
  (quick-check-passes?
   (prop/for-all [summary summary-gen
                  field (gen/elements count-fields)
                  bump (gen/choose 1 7)]
     (let [before (assoc summary field 0)
           after (assoc summary field bump)
           message (io/import-success-message after)]
       (and (not= (io/import-success-message before) message)
            (str/includes? message (str bump)))))))
