(ns hyperopen.referrals.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.referrals.vm :as vm]))

(def ^:private cents-gen (gen/choose 0 5000000))

(def ^:private entry-amounts-gen
  (gen/tuple cents-gen
             cents-gen
             cents-gen
             (gen/elements [:string :number])
             (gen/elements [:string :int])))

(defn- ->entry [id [u c b fmt kfmt]]
  {:id id :u u :c c :b b :fmt fmt :kfmt kfmt})

(def ^:private ids-including-usdc-gen
  (gen/let [others (gen/vector-distinct (gen/choose 1 400) {:min-elements 0 :max-elements 5})
            ordered (gen/shuffle (conj others 0))]
    (vec ordered)))

(def ^:private entries-gen
  (gen/let [ids ids-including-usdc-gen
            amounts (gen/vector entry-amounts-gen (count ids))]
    (mapv ->entry ids amounts)))

(def ^:private entry-gen
  (gen/fmap (fn [[id amounts]] (->entry id amounts))
            (gen/tuple (gen/choose 0 400) entry-amounts-gen)))

(defn- render [fmt cents]
  (let [n (/ cents 100)]
    (if (= fmt :string) (str n) n)))

(defn- token-key [{:keys [id kfmt]}]
  (if (= kfmt :int) id (str id)))

(defn- state-map [{:keys [u c b fmt]}]
  {:unclaimedRewards (render fmt u)
   :claimedRewards (render fmt c)
   :builderRewards (render fmt b)})

(defn- pairs-shape [entries]
  (mapv (fn [e] [(token-key e) (state-map e)]) entries))

(defn- maps-shape [entries]
  (mapv (fn [e] (assoc (state-map e) :token (token-key e))) entries))

(defn- map-shape [entries]
  (into {} (map (fn [e] [(token-key e) (state-map e)])) entries))

(defn- close? [a b]
  (< (js/Math.abs (- a b)) 1e-6))

(defn- rewards-of [raw]
  (:rewards (vm/referrals-vm {:referrals {:raw raw}})))

(defn- expected-unclaimed [entries]
  (/ (reduce + (map :u entries)) 100))

(defn- expected-claimed [entries]
  (/ (reduce + (map :c entries)) 100))

(defn- matches-totals? [entries rewards]
  (and (close? (:claimable rewards) (expected-unclaimed entries))
       (close? (:earned rewards)
               (+ (expected-unclaimed entries) (expected-claimed entries)))
       (= (count entries) (count (:rows rewards)))))

(defn- expected-label [{:keys [id]}]
  (if (zero? id) "USDC" (str id)))

(defn- labels-of [raw]
  (mapv :token (:rows (rewards-of raw))))

(defn- unclaimed-by-label [raw]
  (into {} (map (juxt :token :unclaimed)) (:rows (rewards-of raw))))

(defn- expected-unclaimed-by-label [entries]
  (into {} (map (fn [e] [(expected-label e) (/ (:u e) 100)])) entries))

(defn- same-unclaimed-by-label? [expected actual]
  (and (= (set (keys expected)) (set (keys actual)))
       (every? (fn [[label amount]] (close? amount (get actual label))) expected)))

(deftest token-to-state-pairs-sum-rewards-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [entries entries-gen]
                  (matches-totals? entries (rewards-of {:tokenToState (pairs-shape entries)}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest token-to-state-shapes-agree-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [entries entries-gen]
                  (and (matches-totals? entries (rewards-of {:tokenToState (maps-shape entries)}))
                       (matches-totals? entries (rewards-of {:tokenToState (map-shape entries)}))
                       (matches-totals? entries (rewards-of {:referrerState {:data {:tokenToState (pairs-shape entries)}}})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest token-zero-and-nil-label-usdc-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [entries entries-gen]
                  (let [nil-rows (:rows (rewards-of {:tokenToState [[nil (state-map (first entries))]]}))]
                    (and (= (mapv expected-label entries)
                            (labels-of {:tokenToState (pairs-shape entries)}))
                         (= ["USDC"] (map :token nil-rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest token-keyed-map-labels-usdc-for-zero-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [entries entries-gen]
                  (let [raw {:tokenToState (map-shape entries)}]
                    (and (= (sort (map expected-label entries))
                            (sort (labels-of raw)))
                         (same-unclaimed-by-label? (expected-unclaimed-by-label entries)
                                                   (unclaimed-by-label raw))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest token-field-entries-label-usdc-for-zero-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [entries entries-gen]
                  (let [untokened (dissoc (state-map (first entries)) :token)]
                    (and (= (mapv expected-label entries)
                            (labels-of {:tokenToState (maps-shape entries)}))
                         (= ["USDC"] (labels-of {:tokenToState [untokened]}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest flat-reward-fields-yield-single-usdc-row-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [e entry-gen
                               nested? gen/boolean]
                  (let [flat (state-map e)
                        raw (if nested? {:referrerState {:data flat}} flat)
                        rewards (rewards-of raw)]
                    (and (= ["USDC"] (map :token (:rows rewards)))
                         (matches-totals? [e] rewards)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
