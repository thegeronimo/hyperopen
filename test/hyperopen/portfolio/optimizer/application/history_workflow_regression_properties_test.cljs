(ns hyperopen.portfolio.optimizer.application.history-workflow-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-workflow :as workflow]
            [hyperopen.portfolio.optimizer.application.view-model.setup-history-assumption-cards :as assumption-cards]))

(def ^:private symbol-pool
  ["BTC" "ETH" "SOL" "HYPE" "POL" "STRK" "XRP" "KAS"])

(defn- perp
  [id]
  {:instrument-id id :market-type :perp :coin (subs id 5)})

(def ^:private prefetch-opts
  {:source :selection-prefetch :queue? true :merge? true})

(def ^:private reference-scenario-gen
  (gen/let [symbols (gen/shuffle symbol-pool)
            universe-count (gen/choose 1 3)
            reference-count (gen/choose 1 3)
            queued-universe-count (gen/choose 0 2)
            queued-reference-count (gen/choose 1 3)
            aligned-only-index (gen/choose 0 5)
            queue-order (gen/shuffle (range 6))]
    (let [ids (mapv #(str "perp:" %) symbols)
          universe-ids (vec (take universe-count ids))
          reference-ids (vec (take reference-count (drop universe-count ids)))
          queued (concat (take (min queued-reference-count reference-count) reference-ids)
                         (take (min queued-universe-count universe-count) universe-ids))
          queued-ids (vec (sort-by #(nth queue-order (.indexOf (vec queued) %)) queued))]
      {:universe-ids universe-ids
       :reference-ids reference-ids
       :queued-ids queued-ids
       :aligned-only-id (nth (into universe-ids reference-ids)
                             (mod aligned-only-index (+ universe-count reference-count)))})))

(defn- point-series
  [id]
  {:instrument-id (str "hl:" id)
   :lineage-kind :native
   :points [{:time-ms 1000 :close 1 :return nil}
            {:time-ms 2000 :close 1.01 :return 0.01}]})

(defn- prefetch-state
  [{:keys [universe-ids reference-ids queued-ids]} cached-ids aligned-only-id]
  {:portfolio
   {:optimizer
    {:draft {:universe (mapv perp universe-ids)
             :proxy-reference-instruments (mapv perp reference-ids)}
     :history-data
     {:api-v2-history
      {:status :partial
       :series-by-instrument (into {}
                                   (map (fn [id]
                                          [id (if (= id aligned-only-id)
                                                {:instrument-id (str "hl:" id) :points []}
                                                (point-series id))]))
                                   cached-ids)
       :aligned-returns-by-instrument (into {}
                                            (map (fn [id] [id {:returns [0.01]}]))
                                            cached-ids)}}
     :history-prefetch {:queue (mapv perp queued-ids)
                        :active-instrument-id nil
                        :by-instrument-id (into {}
                                                (map (fn [id] [id {:status :queued}]))
                                                queued-ids)}
     :runtime {:as-of-ms 3000 :stale-after-ms 60000}}}})

(deftest aligned-only-refetch-covers-universe-and-reference-proxies-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [universe-ids reference-ids aligned-only-id] :as scenario} reference-scenario-gen]
                  (let [state (prefetch-state scenario (into universe-ids reference-ids) aligned-only-id)
                        started (workflow/begin-selection-prefetch {:state state
                                                                    :opts prefetch-opts
                                                                    :now-ms 2000})
                        requested-ids (mapv :instrument-id
                                            (get-in started [:commands 0 :request :universe]))]
                    (and (= (set (into universe-ids reference-ids)) (set requested-ids))
                         (= (count requested-ids) (count (distinct requested-ids)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest completed-reference-proxy-prefetch-merges-and-keeps-its-status-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [universe-ids queued-ids] :as scenario} reference-scenario-gen]
                  (let [state (prefetch-state scenario universe-ids nil)
                        started (workflow/begin-selection-prefetch {:state state
                                                                    :opts prefetch-opts
                                                                    :now-ms 2000})
                        command (first (:commands started))
                        completed (workflow/complete-selection-prefetch
                                   {:state (:state started)
                                    :instrument-id (:instrument-id command)
                                    :instrument-ids (:instrument-ids command)
                                    :request-signature (:request-signature command)
                                    :completed-at-ms 2100
                                    :bundle {:api-v2-history
                                             {:status :ok
                                              :series-by-instrument (into {}
                                                                          (map (juxt identity point-series))
                                                                          queued-ids)
                                              :warnings []}
                                             :warnings []}
                                    :opts prefetch-opts})
                        optimizer (get-in completed [:state :portfolio :optimizer])]
                    (and (= queued-ids (:instrument-ids command))
                         (= queued-ids (mapv :instrument-id (get-in command [:request :universe])))
                         (every? (fn [id]
                                   (and (= (str "hl:" id)
                                           (get-in optimizer [:history-data :api-v2-history
                                                              :series-by-instrument id :instrument-id]))
                                        (= :succeeded
                                           (get-in optimizer [:history-prefetch :by-instrument-id
                                                              id :status]))))
                                 queued-ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- proxy-market
  [coin market-type volume]
  {:key (str (name market-type) ":" coin)
   :coin coin
   :symbol (str coin (if (= :spot market-type) "/USDC" "-USDC"))
   :market-type market-type
   :volume24h volume})

(defn- near-miss-coins
  [base]
  [(str base "X") (str "W" base) (str base "2") (str "K" base)
   (str base "Y") (str "M" base) (str base "Z") (str "J" base)])

(def ^:private lowest-volume-exact-match-gen
  (gen/let [base (gen/elements ["SOL" "ARB" "LINK"])
            near-miss-count (gen/choose 6 8)
            exact-type (gen/elements [:perp :spot])
            near-miss-types (gen/vector (gen/elements [:perp :spot]) 8)
            volumes (gen/shuffle (range 2 12))
            query-case (gen/elements [:lower :upper :padded])
            excluded-indices (gen/vector-distinct (gen/choose 0 7) {:min-elements 1 :max-elements 3})]
    (let [near-misses (mapv proxy-market
                            (take near-miss-count (near-miss-coins base))
                            near-miss-types
                            volumes)
          excluded-ids (keep #(some-> (get near-misses %) :key) excluded-indices)]
      {:markets (conj near-misses (proxy-market base exact-type 1))
       :exact-id (str (name exact-type) ":" base)
       :self-id (first excluded-ids)
       :selected-ids (vec (rest excluded-ids))
       :query (case query-case
                :lower (.toLowerCase base)
                :upper base
                :padded (str "  " base " "))})))

(deftest proxy-picker-ranks-an-exact-symbol-match-first-despite-lowest-volume-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [markets exact-id self-id selected-ids query]} lowest-volume-exact-match-gen]
                  (let [results (#'assumption-cards/proxy-search-results
                                 {:asset-selector {:markets markets}}
                                 self-id
                                 selected-ids
                                 query)
                        result-ids (map :instrument-id results)]
                    (and (= exact-id (first result-ids))
                         (= 1 (count (filter #{exact-id} result-ids)))
                         (not-any? (set (cons self-id selected-ids)) result-ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
