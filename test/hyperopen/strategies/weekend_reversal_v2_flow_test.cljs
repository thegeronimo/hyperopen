(ns hyperopen.strategies.weekend-reversal-v2-flow-test
  "Version 2 through the real seams: the tick's read effect, `reads/read-step!`
  against a stubbed venue, and `run-actions/apply-read`, from the reference
  snapshot to the signal. Later reads fetch no categories, so this is where a
  market losing its category between reads would show."
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.catalog.weekend-reversal :as weekend]
            [hyperopen.strategies.infrastructure.info-budget :as budget]
            [hyperopen.strategies.infrastructure.reads :as reads]
            [hyperopen.strategies.registry :as registry]
            [hyperopen.strategies.run-actions :as run-actions]))

(def document weekend/document)

(def january-anchor 1799643600000)
(def friday-16-00 1800046800000)
(def saturday-11-00 1800115200000)

(def meta-response
  [{:universe [{:name "xyz:NVDA" :szDecimals 3 :maxLeverage 10}
               {:name "xyz:TSLA" :szDecimals 3 :maxLeverage 20}
               {:name "xyz:AAPL" :szDecimals 3 :maxLeverage 10}
               {:name "xyz:GOLD" :szDecimals 2 :maxLeverage 20}]}
   [{:markPx "130"} {:markPx "360"} {:markPx "200"} {:markPx "4000"}]])

(def annotations
  [["xyz:NVDA" {:category "stocks"}]
   ["xyz:TSLA" {:category "stocks"}]
   ["xyz:AAPL" {:category "stocks"}]
   ["xyz:GOLD" {:category "commodities"}]])

(defn- book [mid]
  {:levels [[{:px (str (- mid 0.05)) :sz "1000"}] [{:px (str (+ mid 0.05)) :sz "1000"}]]})

(defn- venue
  "A post-info! stub. `mids` is an atom of `{coin mid}` so a test can move
  prices between snapshots; `calls` records `[type coin]`."
  [calls mids]
  (fn [body _opts]
    (let [type (get body "type")
          coin (or (get body "coin") (get-in body ["req" "coin"]))]
      (swap! calls conj [type coin])
      (case type
        "metaAndAssetCtxs" (js/Promise.resolve meta-response)
        "perpConciseAnnotations" (js/Promise.resolve annotations)
        "l2Book" (js/Promise.resolve (book (get @mids coin)))
        "recentTrades" (js/Promise.resolve [{:time (- (platform/now-ms) 60000)}])
        "candleSnapshot" (let [start (get-in body ["req" "startTime"])]
                           (js/Promise.resolve
                            (mapv (fn [i] {:t (+ start (* i 3600000)) :v "1000" :c "100" :o "100" :n 5})
                                  (range 80))))
        (js/Promise.reject (js/Error. (str "unexpected " type)))))))

(def sleeve
  {:id "sleeve-flow" :strategy-id :weekend-reversal :strategy-version 2 :allocated-usd 100000
   :account {:address "" :kind :main :vault-address nil}
   :mode :paper :armed? true :created-at-ms 1
   :parameters (assoc (sleeves/default-parameters document)
                      :minimum-eligible 2
                      :cost-ceiling-bps 100)})

(defn- state-at
  [now-ms runs]
  {:wallet {:address nil}
   :strategies {:registry {:documents (registry/registry-index (registry/shipped-documents))}
                :sleeves {(:id sleeve) sleeve}
                :runs (into {} (map (juxt :id identity)) runs)
                :busy #{}
                :replay {}
                :watcher {:last-tick-ms nil}
                :ui {:selected-strategy-id nil :selected-sleeve-id nil :settings-open? false
                     :parameter-drafts {} :parameter-errors {} :persisted? true :load-error nil}
                :dev {:clock-ms now-ms}}})

(defn- effect-params
  [effects op]
  (some (fn [[effect-id op* params]]
          (when (and (= :effects/strategies-io effect-id) (= op op*)) params))
        effects))

(defn- read-and-apply
  "Runs the tick at `now-ms`, performs its read against `post-info!` and
  applies the result as the effect adapter does. Promise of
  `{:params :run}`."
  [post-info! now-ms runs]
  (let [state (state-at now-ms runs)
        params (effect-params (run-actions/tick state now-ms) :read-step)]
    (-> (reads/read-step! post-info! (assoc params :acquire! budget/unbudgeted))
        (.then (fn [result]
                 (let [payload (assoc result :cycle-start-ms (:cycle-start-ms params))
                       effects (run-actions/apply-read state (:id sleeve) (:step-id params) payload)]
                   {:params params
                    :run (:run (effect-params effects :commit-run))}))))))

(deftest reference-then-signal-through-real-reads-test
  (async done
    (let [calls (atom [])
          mids (atom {"xyz:NVDA" 130 "xyz:TSLA" 360 "xyz:AAPL" 200 "xyz:GOLD" 4000})
          post-info! (venue calls mids)]
      (-> (read-and-apply post-info! friday-16-00 [])
          (.then (fn [{:keys [params run]}]
                   (is (= :reference (:step-id params)))
                   (is (= january-anchor (:cycle-start-ms run)))
                   (is (= ["xyz:AAPL" "xyz:NVDA" "xyz:TSLA"] (:universe-coins run)) "stocks only, frozen")
                   (is (= :stocks (get-in run [:markets "xyz:NVDA" :category])))
                   (is (some #(= ["candleSnapshot" "xyz:NVDA"] %) @calls) "previous-weekend volume read")
                   (reset! calls [])
                   (swap! mids assoc "xyz:NVDA" 136.5 "xyz:AAPL" 196)
                   (read-and-apply post-info! saturday-11-00 [run])))
          (.then (fn [{:keys [params run]}]
                   (is (= :signal (:step-id params)))
                   (is (= ["xyz:AAPL" "xyz:NVDA" "xyz:TSLA"] (:coins params)))
                   (is (not-any? #(= "perpConciseAnnotations" (first %)) @calls) "no categories on later reads")
                   (is (= :stocks (get-in run [:markets "xyz:NVDA" :category])) "the category survives the later read")
                   (is (= :signal-taken (:state run)) (str "skipped: " (:skip-reason run)))
                   (is (= 3 (get-in run [:signal :eligible-count])))
                   (is (neg? (:target-usd (first (filter #(= "xyz:NVDA" (:coin %)) (:signal-table run)))))
                       "the riser is faded")))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))
