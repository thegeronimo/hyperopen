(ns hyperopen.portfolio.optimizer.instrument-keyed-codec-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.domain.black-litterman :as black-litterman]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.infrastructure.wire :as wire]
            [hyperopen.portfolio.optimizer.infrastructure.worker-client :as worker-client]
            [hyperopen.portfolio.optimizer.instrument-keyed-codec :as codec]
            [hyperopen.portfolio.optimizer.worker :as worker]))

(def ^:private wire-enum-keys
  [:code :default-order-type :fee-mode :instrument-type :kind :market-type :model
   :objective-kind :order-type :reason :side :source :status :strategy])

(def ^:private plain-keys
  [:label :message :detail :payload :solver :warnings :items :meta])

(def ^:private enum-word-gen
  (gen/elements ["solved" "single" "qp" "missing" "funding" "history" "market"
                 "limit" "buy" "sell" "perp" "spot" "black" "litterman"]))

(def ^:private enum-name-gen
  (gen/fmap #(str/join "-" %) (gen/vector enum-word-gen 1 3)))

(def ^:private enum-leaf-gen
  (gen/frequency
   [[6 (gen/fmap (fn [s] [s (keyword s)]) enum-name-gen)]
    [2 (gen/fmap (fn [s] [(str "  " s " ") (keyword s)]) enum-name-gen)]
    [1 (gen/fmap (fn [s] [s nil]) (gen/elements ["" "   "]))]]))

(def ^:private plain-leaf-gen
  (gen/one-of [(gen/fmap (fn [s] [s s]) enum-name-gen)
               (gen/fmap (fn [n] [n n]) gen/small-integer)]))

(defn- pairs->wire-and-expected
  [pairs]
  [(into {} (map (fn [[k [w _]]] [k w])) pairs)
   (into {} (map (fn [[k [_ e]]] [k e])) pairs)])

(defn- enum-node-gen
  [child-gen]
  (gen/fmap pairs->wire-and-expected
            (gen/vector (gen/one-of [(gen/tuple (gen/elements wire-enum-keys) enum-leaf-gen)
                                     (gen/tuple (gen/elements plain-keys) child-gen)])
                        0 4)))

(def ^:private enum-tree-gen
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(enum-node-gen inner)
                  (gen/fmap (fn [items] [(mapv first items) (mapv second items)])
                            (gen/vector (enum-node-gen inner) 0 3))]))
   plain-leaf-gen))

(def ^:private enum-message-gen
  (gen/fmap (fn [[root-leaves [nested-wire nested-expected]]]
              (let [[root-wire root-expected] (pairs->wire-and-expected
                                               (map vector wire-enum-keys root-leaves))]
                [(assoc root-wire :payload nested-wire)
                 (assoc root-expected :payload nested-expected)]))
            (gen/tuple (apply gen/tuple (repeat (count wire-enum-keys) enum-leaf-gen))
                       enum-tree-gen)))

(defn- through-worker-request
  [request]
  (let [captured (atom ::not-called)]
    (binding [worker/run-optimization-async (fn [req _opts]
                                              (reset! captured req)
                                              nil)]
      (worker/optimizer-result-payload request))
    @captured))

(defn- through-worker-message
  [message]
  (worker-client/normalize-worker-message (wire/clj->worker-boundary message)))

(deftest wire-enum-strings-arrive-as-keywords-on-every-boundary-path-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[wire-form expected] enum-message-gen]
                  (and (= expected (codec/normalize-wire-values wire-form))
                       (= expected (codec/normalize-boundary-node wire-form))
                       (= expected (codec/normalize-worker-boundary wire-form))
                       (= expected (codec/normalize-worker-boundary expected))
                       (= expected (through-worker-message wire-form))
                       (= expected (through-worker-request wire-form)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest solved-result-message-status-strategy-and-code-are-keywords-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [status (gen/elements ["solved" "infeasible" "error"])
                               strategy (gen/elements ["single-qp" "frontier-sweep" "closed-form"])
                               codes (gen/vector (gen/elements ["missing-funding-history"
                                                                "short-history"
                                                                "stale-price"])
                                                 0 3)]
                  (let [message {:id "run-1"
                                 :type "optimizer-result"
                                 :payload {:status status
                                           :solver {:strategy strategy}
                                           :warnings (mapv (fn [c] {:code c}) codes)}}
                        normalized (through-worker-message message)]
                    (and (= (keyword status) (get-in normalized [:payload :status]))
                         (= (keyword strategy) (get-in normalized [:payload :solver :strategy]))
                         (= (mapv keyword codes)
                            (mapv :code (get-in normalized [:payload :warnings])))
                         (= "run-1" (:id normalized))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private pinned-instrument-keyed-keys
  [:raw-price-series-by-instrument
   :cadence-by-instrument
   :expected-return-series-by-instrument
   :expected-return-intervals-by-instrument
   :pair-metadata
   :expected-returns-by-instrument])

(def ^:private instrument-id-gen
  (gen/elements ["perp:BTC" "perp:ETH" "perp:xyz:TSM" "spot:PURR/USDC" "spot:@107"
                 "vault:0xdfc24b077bc1425ad1dea75bcb6f8158e10df303"]))

(def ^:private instrument-value-gen
  (gen/one-of [(gen/double* {:infinite? false :NaN? false :min -10 :max 10})
               (gen/vector gen/small-integer 0 3)
               (gen/fmap (fn [n] {:weight n :observations [n (inc n)]}) gen/small-integer)]))

(def ^:private instrument-entries-gen
  (gen/fmap (fn [entries] (into {} entries))
            (gen/vector (gen/tuple instrument-id-gen instrument-value-gen) 1 4)))

(defn- keyed-as
  [as-keyword? entries]
  (into {} (map (fn [[id v]] [(if as-keyword? (keyword id) id) v])) entries))

(def ^:private wrapper-gen
  (gen/elements [:none :map :vector :map-in-vector]))

(defn- wrap
  [shape node]
  (case shape
    :none node
    :map {:outer node}
    :vector [node]
    :map-in-vector [{:outer node}]))

(defn- unwrap
  [shape node]
  (case shape
    :none node
    :map (:outer node)
    :vector (first node)
    :map-in-vector (:outer (first node))))

(def ^:private keyed-section-gen
  (gen/vector (gen/tuple instrument-entries-gen gen/boolean)
              (count pinned-instrument-keyed-keys)))

(defn- keyed-section
  [specs]
  (into {}
        (map (fn [k [entries as-keyword?]] [k (keyed-as as-keyword? entries)])
             pinned-instrument-keyed-keys
             specs)))

(defn- keyed-section-stringified?
  [section specs]
  (every? true?
          (map (fn [k [entries _]] (= entries (get section k)))
               pinned-instrument-keyed-keys
               specs)))

(deftest mixed-frequency-instrument-keyed-maps-cross-the-boundary-with-string-ids-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs keyed-section-gen
                               shape wrapper-gen]
                  (let [request {:history (wrap shape (keyed-section specs))}
                        read-back (fn [normalized]
                                    (unwrap shape (:history normalized)))]
                    (and (keyed-section-stringified?
                          (read-back (codec/normalize-instrument-keyed-maps request)) specs)
                         (keyed-section-stringified?
                          (read-back (codec/normalize-worker-boundary request)) specs)
                         (keyed-section-stringified?
                          (read-back (through-worker-message request)) specs)
                         (keyed-section-stringified?
                          (read-back (through-worker-request request)) specs)
                         (= (codec/normalize-worker-boundary request)
                            (codec/normalize-worker-boundary
                             (codec/normalize-worker-boundary request)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest result-payload-diagnostics-keep-string-instrument-ids-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [specs keyed-section-gen]
                  (let [message {:id "run-1"
                                 :payload {:diagnostics (keyed-section specs)}}
                        normalized (through-worker-message message)]
                    (keyed-section-stringified? (get-in normalized [:payload :diagnostics])
                                                specs))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private nonzero-weight-gen
  (gen/elements [-1 -0.5 0.25 0.5 1 2]))

(def ^:private view-weights-gen
  (gen/fmap (fn [entries] (into {} entries))
            (gen/vector (gen/tuple instrument-id-gen nonzero-weight-gen) 1 3)))

(def ^:private views-gen
  (gen/vector (gen/tuple view-weights-gen gen/boolean) 1 3))

(defn- bl-request
  [views]
  {:return-model {:kind "black-litterman"
                  :views (vec (map-indexed
                               (fn [i [weights as-keyword?]]
                                 {:id (str "view-" i)
                                  :kind "absolute"
                                  :return 0.2
                                  :confidence 0.75
                                  :weights (keyed-as as-keyword? weights)})
                               views))}})

(defn- view-weights-stringified?
  [normalized views]
  (= (mapv first views)
     (mapv :weights (get-in normalized [:return-model :views]))))

(deftest black-litterman-view-weights-cross-the-boundary-with-string-ids-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [views views-gen]
                  (let [request (bl-request views)]
                    (and (view-weights-stringified? (codec/normalize-worker-boundary request) views)
                         (view-weights-stringified? (through-worker-request request) views)
                         (view-weights-stringified? (through-worker-message request) views)
                         (= :black-litterman
                            (get-in (through-worker-request request) [:return-model :kind]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private universe-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "spot:PURR/USDC"])

(def ^:private outside-pool
  ["perp:DOGE" "perp:xyz:TSM" "spot:@107"])

(def ^:private bl-view-spec-gen
  (gen/one-of
   [(gen/fmap (fn [w] [:matching w]) (gen/vector nonzero-weight-gen 4))
    (gen/fmap (fn [w] [:outside w]) (gen/vector nonzero-weight-gen 1 3))
    (gen/fmap (fn [w] [:zero-matched w]) (gen/vector nonzero-weight-gen 1 3))]))

(defn- view-weights
  [instrument-ids [kind ws] pick]
  (case kind
    :matching (let [id (nth instrument-ids (mod pick (count instrument-ids)))]
                {id (first ws)})
    :outside (zipmap (take (count ws) outside-pool) ws)
    :zero-matched (merge {(nth instrument-ids (mod pick (count instrument-ids))) 0}
                         (zipmap (take (count ws) outside-pool) ws))))

(def ^:private posterior-case-gen
  (gen/let [n (gen/choose 1 4)
            variances (gen/vector (gen/choose 1 100) n)
            priors (gen/vector (gen/choose -50 50) n)
            specs (gen/vector (gen/tuple bl-view-spec-gen gen/nat
                                         (gen/elements [-0.4 -0.1 0.05 0.3])
                                         (gen/elements [0.3 0.5 0.9])
                                         gen/boolean)
                              1 3)]
    (let [instrument-ids (subvec universe-pool 0 n)
          prior-returns (mapv #(/ % 100) priors)
          views (vec (map-indexed
                      (fn [i [spec pick delta confidence keyword-keys?]]
                        (let [weights (view-weights instrument-ids spec pick)
                              keyed? (and keyword-keys? (not= :matching (first spec)))
                              view-prior (reduce + (map (fn [[id w]]
                                                          (* w (or (get (zipmap instrument-ids
                                                                                prior-returns)
                                                                        id)
                                                                   0)))
                                                        weights))]
                          (with-meta
                            {:id (str "view-" i)
                             :kind :absolute
                             :weights (keyed-as keyed? weights)
                             :return (+ view-prior delta)
                             :confidence confidence}
                            {:string-ids (set (keys weights))})))
                      specs))]
      {:instrument-ids instrument-ids
       :covariance (vec (for [i (range n)]
                          (vec (for [j (range n)]
                                 (if (= i j) (/ (nth variances i) 100) 0)))))
       :prior-weights (vec (repeat n (/ 1 n)))
       :prior-returns prior-returns
       :risk-aversion 1
       :tau 0.05
       :views views
       :prior-source :fallback-equal-weight})))

(defn- view-hits-universe?
  [instrument-ids view]
  (some (fn [id] (not (zero? (get-in view [:weights id] 0)))) instrument-ids))

(defn- view-portfolio-return
  [instrument-ids returns view]
  (reduce + (map (fn [id r] (* r (get-in view [:weights id] 0))) instrument-ids returns)))

(deftest black-litterman-views-off-universe-are-invalid-and-others-move-the-posterior-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [request posterior-case-gen]
                  (let [{:keys [instrument-ids views prior-returns]} request
                        posterior (black-litterman/posterior-returns request)
                        missing (remove #(view-hits-universe? instrument-ids %) views)]
                    (if (seq missing)
                      (and (= :invalid (:status posterior))
                           (= (zipmap instrument-ids prior-returns)
                              (:expected-returns-by-instrument posterior))
                           (= (mapv (fn [v] [:black-litterman-view-has-no-matching-instrument (:id v)])
                                    missing)
                              (mapv (juxt :code :view-id) (:warnings posterior)))
                           (= (mapv (fn [v] (:string-ids (meta v))) missing)
                              (mapv (comp set :instrument-ids) (:warnings posterior)))
                           (every? (fn [w] (and (vector? (:instrument-ids w))
                                                (every? string? (:instrument-ids w))))
                                   (:warnings posterior)))
                      (and (not= :invalid (:status posterior))
                           (empty? (:warnings posterior))
                           (or (< 1 (count views))
                               (let [view (first views)
                                     delta (- (:return view)
                                              (view-portfolio-return instrument-ids prior-returns view))
                                     moved (- (view-portfolio-return instrument-ids
                                                                     (:expected-returns posterior)
                                                                     view)
                                              (view-portfolio-return instrument-ids prior-returns view))
                                     ratio (/ moved delta)]
                                 (< 0 ratio 1))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private engine-request
  (fixtures/sample-engine-request
   {:draft (fixtures/sample-draft
            {:id "scenario-1"
             :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}
                        {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"}]
             :return-model {:kind :historical-mean}
             :risk-model {:kind :sample-covariance}
             :objective {:kind :minimum-variance}
             :constraints {:long-only? true
                           :max-asset-weight 0.8
                           :rebalance-tolerance 0.001}
             :execution-assumptions {:fallback-slippage-bps 20
                                     :prices-by-id {"perp:BTC" 100 "perp:ETH" 50}
                                     :fee-bps-by-id {"perp:BTC" 4 "perp:ETH" 5}}})
    :current-portfolio (fixtures/sample-current-portfolio
                        {:capital {:nav-usdc 10000}
                         :by-instrument {"perp:BTC" {:weight 0.6}
                                         "perp:ETH" {:weight 0.4}}})
    :history-data {:candle-history-by-coin
                   {"BTC" [{:time-ms 0 :close "100"}
                           {:time-ms 100 :close "101"}
                           {:time-ms 200 :close "103.02"}
                           {:time-ms 300 :close "106.1106"}]
                    "ETH" [{:time-ms 0 :close "100"}
                           {:time-ms 100 :close "102"}
                           {:time-ms 200 :close "101"}
                           {:time-ms 300 :close "104.5"}]}
                   :funding-history-by-coin
                   {"BTC" [{:time-ms 0 :funding-rate-raw 0.000045662100456621}]
                    "ETH" [{:time-ms 0 :funding-rate-raw -0.000009132420091324}]}}
    :market-cap-by-coin {}
    :as-of-ms 1000}))

(deftest run-with-off-universe-view-never-reaches-the-solver-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [views (gen/vector (gen/tuple (gen/elements ["perp:BTC" "perp:ETH"
                                                                           "perp:SOL" "spot:@107"])
                                                            nonzero-weight-gen)
                                                 1 3)]
                  (let [called? (atom false)
                        request (assoc engine-request
                                       :return-model
                                       {:kind :black-litterman
                                        :views (vec (map-indexed
                                                     (fn [i [id w]]
                                                       {:id (str "view-" i)
                                                        :kind :absolute
                                                        :weights {id w}
                                                        :return 0.2
                                                        :confidence 0.75})
                                                     views))})
                        outcome (engine/run-optimization
                                 request
                                 {:solve-problem (fn [_]
                                                   (reset! called? true)
                                                   {:status :solved :weights [0.5 0.5]})})
                        off-universe (remove (fn [[id _]] (#{"perp:BTC" "perp:ETH"} id)) views)]
                    (if (seq off-universe)
                      (and (= :infeasible (:status outcome))
                           (= :invalid-return-model (:reason outcome))
                           (false? @called?)
                           (= (count off-universe)
                              (count (filter #(= :black-litterman-view-has-no-matching-instrument
                                                 (:code %))
                                             (:warnings outcome)))))
                      (and (not= :invalid-return-model (:reason outcome))
                           (= #{"perp:BTC" "perp:ETH"}
                              (set (keys (:expected-returns-by-instrument outcome)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
