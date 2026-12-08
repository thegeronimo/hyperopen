(ns hyperopen.portfolio.optimizer.application.view-model.setup-history-assumption-cards-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model :as view-model]))

(def ^:private btc {:instrument-id "perp:BTC" :market-type :perp :coin "BTC"})
(def ^:private eth {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"})
(def ^:private new-perp {:instrument-id "perp:NEW" :market-type :perp :coin "NEW"})

(def ^:private universe [btc eth new-perp])

(def ^:private draft
  {:universe universe
   :objective {:kind :minimum-variance}
   :constraints {:max-asset-weight 0.5}
   :history-assumptions
   {"perp:NEW" {:behavior :proxy
                :expected-return 0.0
                :volatility 0.8
                :max-weight 0.05
                :proxy {:instrument-ids ["perp:BTC" "perp:ETH"]
                        :relationship-strength :high
                        :prior-weights nil}}}})

(defn- readiness-for
  [window-observations overlap]
  {:request {:requested-universe universe
             :universe [btc eth]
             :objective {:kind :minimum-variance}
             :history (cond-> {:eligible-instruments [btc eth]}
                        window-observations
                        (assoc :history-window
                               {:return-observations window-observations})
                        overlap
                        (assoc :served-observations-by-instrument
                               {"perp:NEW" overlap}))}
   :blocking-warnings []})

(def ^:private loaded-state
  {:status :succeeded :request-signature {:universe universe}})

(defn- proxy-card
  [window-observations overlap]
  (-> (view-model/history-assumption-cards
       {} draft (readiness-for window-observations overlap) loaded-state)
      :cards
      first))

(defn- rail-pairs
  [window-observations overlap]
  (->> (view-model/history-assumption-rail-model
        {} draft (readiness-for window-observations overlap) loaded-state)
       :rows
       first
       :summary-pairs
       (into {})))

(defn- days-label
  [k]
  (if (and k (pos? k))
    (str k " days of returns")
    "No usable native returns"))

(def ^:private window-gen
  (gen/one-of [(gen/return nil) (gen/choose 1 2000)]))

(def ^:private overlap-gen
  (gen/one-of [(gen/return nil) (gen/return 0) (gen/choose 1 2000)]))

(deftest proxy-card-reports-shared-covariance-window-not-overlap-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [m window-gen
                               n overlap-gen]
                  (let [card (proxy-card m n)
                        cell (last (:diagnostics card))]
                    (and (= :history-window (:key cell))
                         (= "Covariance window" (:label cell))
                         (= (days-label (or m n)) (:value cell))
                         (= m (:covariance-observations card))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest proxy-card-window-detail-mentions-overlap-only-as-calibration-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [m (gen/choose 1 2000)
                               n overlap-gen]
                  (let [detail (:detail (last (:diagnostics (proxy-card m n))))]
                    (= detail
                       (if (and n (pos? n))
                         (str "Extended via proxies · " n "-day overlap calibrates weights")
                         "Extended via proxies · no native overlap (prior weights only)")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest proxy-rail-history-used-is-shared-window-and-overlap-is-calibration-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [m window-gen
                               n overlap-gen]
                  (let [pairs (rail-pairs m n)]
                    (and (= (if m
                              (str (days-label m) " · via proxies")
                              (days-label n))
                            (get pairs "History used"))
                         (= (days-label n) (get pairs "Calibration overlap"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
