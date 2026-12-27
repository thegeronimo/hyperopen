(ns hyperopen.margin-rec.actions-regression-properties-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.margin-rec.actions :as actions]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.schema.contracts.common :as common]))

(def ^:private hour-ms 3600000)

(def ^:private wallet-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private coin-name-gen
  (gen/let [base (gen/not-empty gen/string-alphanumeric)
            dex (gen/elements [nil "xyz" "abc" "flx"])]
    {:dex dex
     :coin (if dex (str dex ":" base) base)}))

(defn- position-for
  [coin szi mark]
  {:coin coin
   :szi (str szi)
   :entryPx (str mark)
   :positionValue (str (* (js/Math.abs szi) mark))
   :marginUsed "12.5"
   :maxLeverage 10
   :leverage {:type "isolated" :value 10}})

(defn- candles-ending-at
  [last-t n]
  (mapv (fn [i]
          {:t (- last-t (* (- (dec n) i) hour-ms)) :o 100 :c 100 :l 99 :h 101})
        (range n)))

(def ^:private sync-position-gen
  (gen/let [{:keys [coin dex]} coin-name-gen
            szi (gen/elements [0.5 -0.5 2 -3 0.01])
            mark (gen/choose 1 5000)
            candles (gen/elements [:missing :fresh :stale :short])
            request (gen/elements [:none :recent :old])]
    {:coin coin :dex dex :szi szi :mark mark :candles candles :request request}))

(def ^:private sync-scenario-gen
  (gen/let [positions (gen/vector sync-position-gen 1 4)
            now-ms (gen/large-integer* {:min 1600000000000 :max 1900000000000})
            stale-rec-keys (gen/vector (gen/not-empty gen/string-alphanumeric) 0 3)
            fills-status (gen/elements [:idle :ready :loading :error])
            address? gen/boolean
            computing? gen/boolean]
    {:positions positions
     :now-ms now-ms
     :stale-rec-keys stale-rec-keys
     :fills-status fills-status
     :address? address?
     :computing? computing?}))

(defn- candle-rows-for
  [kind now-ms]
  (case kind
    :missing nil
    :fresh (candles-ending-at (- now-ms 1000) 80)
    :stale (candles-ending-at (- now-ms (* 5 hour-ms)) 80)
    :short (candles-ending-at (- now-ms 1000) 10)))

(defn- request-stamp-for
  [kind now-ms]
  (case kind
    :none nil
    :recent (- now-ms 1000)
    :old (- now-ms hour-ms)))

(defn- sync-state
  [{:keys [positions now-ms stale-rec-keys fills-status address? computing?]}]
  (reduce
   (fn [state {:keys [coin dex szi mark candles request]}]
     (let [position {:position (position-for coin szi mark)}
           rows (candle-rows-for candles now-ms)
           stamp (request-stamp-for request now-ms)]
       (cond-> state
         dex (update-in [:perp-dex-clearinghouse dex :assetPositions]
                        (fnil conj [])
                        position)
         (nil? dex) (update-in [:webdata2 :clearinghouseState :assetPositions]
                               conj
                               position)
         rows (assoc-in [:candles coin margin-rec-state/candle-interval] rows)
         stamp (assoc-in (conj margin-rec-state/candle-requests-path coin) stamp))))
   (cond-> {:webdata2 {:clearinghouseState {:assetPositions [] :withdrawable "100"}}
            :perp-dex-clearinghouse {}
            :asset-selector {:market-by-key {}}
            :trading-settings {}
            :margin-rec (-> (margin-rec-state/default-state)
                            (assoc-in [:fills :status] fills-status)
                            (assoc :recs (into {}
                                               (map (fn [k] [(str "gone-" k) {:status :ok}]))
                                               stale-rec-keys)))
            :candles {}}
     address? (assoc-in [:wallet :address] wallet-address)
     computing? (assoc-in margin-rec-state/computing-path {:key "busy" :started-at 0}))
   positions))

(defn- save-effect?
  [[effect-id]]
  (contains? #{:effects/save :effects/save-many} effect-id))

(defn- apply-saves
  [state effects]
  (reduce (fn [acc [effect-id path value]]
            (if (= :effects/save effect-id)
              (assoc-in acc path value)
              acc))
          state
          effects))

(defn- fetched-coins
  [effects]
  (keep (fn [[effect-id _ coin]]
          (when (= :effects/fetch-candle-snapshot effect-id)
            coin))
        effects))

(deftest margin-rec-sync-saves-only-keyword-paths-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario sync-scenario-gen]
                  (let [effects (actions/margin-rec-sync (sync-state scenario)
                                                         (:now-ms scenario))]
                    (every? (fn [[effect-id & args]]
                              (or (not= :effects/save effect-id)
                                  (s/valid? ::common/save-args (vec args))))
                            effects))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest margin-rec-sync-projects-before-heavy-io-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario sync-scenario-gen]
                  (let [effects (actions/margin-rec-sync (sync-state scenario)
                                                         (:now-ms scenario))
                        [saves others] (split-with save-effect? effects)]
                    (and (not-any? save-effect? others)
                         (or (empty? others) (seq saves))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest margin-rec-sync-candle-stamps-round-trip-and-suppress-refetch-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario sync-scenario-gen]
                  (let [now-ms (:now-ms scenario)
                        state (sync-state scenario)
                        effects (actions/margin-rec-sync state now-ms)
                        fetched (set (fetched-coins effects))
                        before (get-in state margin-rec-state/candle-requests-path)
                        next-state (apply-saves state effects)
                        after (get-in next-state margin-rec-state/candle-requests-path)]
                    (and (every? #(= now-ms (get after %)) fetched)
                         (every? (fn [[coin stamp]]
                                   (or (contains? fetched coin)
                                       (= stamp (get after coin))))
                                 before)
                         (empty? (fetched-coins
                                  (actions/margin-rec-sync next-state now-ms)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private agent-statuses
  [:ready :locked :unlocking :not-ready :approving :error nil])

(def ^:private batch-position-gen
  (gen/let [dex (gen/elements [nil "xyz" "abc"])
            long? gen/boolean
            size (gen/elements [0.25 1 3])
            mark (gen/choose 10 900)
            additional (gen/elements [0.5 2 6.22 15 40])
            p-now (gen/choose 1 99)
            level (gen/elements [:high :elevated])]
    {:dex dex
     :szi (if long? size (- size))
     :mark mark
     :additional additional
     :p-now (/ p-now 100)
     :level level}))

(def ^:private batch-scenario-gen
  (gen/let [positions (gen/vector batch-position-gen 1 5)
            withdrawable (gen/vector (gen/elements ["0" "0.4" "3" "25" "500"]) 3)
            deselect-mask (gen/vector gen/boolean 5)
            status (gen/elements agent-statuses)]
    {:positions positions
     :withdrawable withdrawable
     :deselect-mask deselect-mask
     :status status}))

(defn- batch-coin
  [dex i]
  (if dex (str dex ":C" i) (str "C" i)))

(defn- batch-state
  [{:keys [positions withdrawable deselect-mask status]}]
  (let [indexed (map-indexed vector positions)
        keys-by-index (into {}
                            (map (fn [[i {:keys [dex]}]]
                                   [i (str (batch-coin dex i) "|" (or dex "default"))]))
                            indexed)
        deselected (set (keep (fn [[i _]]
                                (when (nth deselect-mask i) (keys-by-index i)))
                              indexed))
        [default-w xyz-w abc-w] withdrawable]
    (reduce
     (fn [state [i {:keys [dex szi mark additional p-now level]}]]
       (let [coin (batch-coin dex i)
             position {:position (position-for coin szi mark)}
             position-key (keys-by-index i)]
         (cond-> (-> state
                     (assoc-in [:asset-selector :market-by-key (str "perp:" coin)]
                               {:market-type :perp
                                :coin coin
                                :dex dex
                                :asset-id (+ 100000 i)
                                :maxLeverage 10})
                     (assoc-in (conj margin-rec-state/recs-path position-key)
                               {:status :ok
                                :structural-sig (margin-rec-state/structural-sig
                                                 {:szi szi :equity 12.5})
                                :result {:status :ok
                                         :risk-level level
                                         :p-now p-now
                                         :p-after 0.01
                                         :recommended {:equity (+ 12.5 additional)
                                                       :additional additional}}}))
           dex (update-in [:perp-dex-clearinghouse dex :assetPositions] conj position)
           (nil? dex) (update-in [:webdata2 :clearinghouseState :assetPositions]
                                 conj
                                 position))))
     (cond-> {:webdata2 {:clearinghouseState {:assetPositions []
                                              :withdrawable default-w}}
              :perp-dex-clearinghouse {"xyz" {:assetPositions [] :withdrawable xyz-w}
                                       "abc" {:assetPositions [] :withdrawable abc-w}}
              :asset-selector {:market-by-key {}}
              :trading-settings {}
              :margin-rec (assoc (margin-rec-state/default-state)
                                 :batch {:open? true :anchor nil :deselected deselected})
              :candles {}}
       (some? status) (assoc-in [:wallet :agent :status] status))
     indexed)))

(defn- effect-ids
  [effects]
  (mapv first effects))

(defn- submit-requests
  [effects]
  (keep (fn [[effect-id request]]
          (when (= :effects/api-submit-position-margin effect-id)
            request))
        effects))

(defn- closes-batch-panel?
  [effects]
  (some (fn [[effect-id path value]]
          (and (= :effects/save effect-id)
               (= margin-rec-state/batch-path path)
               (false? (:open? value))))
        effects))

(deftest the-generated-batches-contain-topups-test
  (is (some (comp seq :submits actions/margin-rec-batch-plan batch-state)
            (gen/sample batch-scenario-gen 100))))

(deftest apply-batch-submits-only-when-trading-is-ready-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario batch-scenario-gen]
                  (let [state (batch-state scenario)
                        planned (map :request (:submits (actions/margin-rec-batch-plan state)))
                        effects (actions/apply-margin-rec-batch state)
                        status (:status scenario)]
                    (cond
                      (empty? planned)
                      (= [:effects/save] (effect-ids effects))

                      (= :ready status)
                      (and (= planned (submit-requests effects))
                           (closes-batch-panel? effects))

                      (= :locked status)
                      (= [[:effects/save-many [[[:wallet :agent :status] :unlocking]
                                               [[:wallet :agent :error] nil]]]
                          [:effects/unlock-agent-trading
                           {:after-success-actions [[:actions/apply-margin-rec-batch]]}]]
                         effects)

                      (= :unlocking status)
                      (= [] effects)

                      :else
                      (= [[:effects/save [:wallet :agent :recovery-modal-open?] true]]
                         effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- apply-save-many
  [state effects]
  (reduce (fn [acc [effect-id payload]]
            (if (= :effects/save-many effect-id)
              (reduce (fn [acc* [path value]] (assoc-in acc* path value)) acc payload)
              acc))
          state
          effects))

(deftest locked-batch-replay-after-unlock-submits-the-original-plan-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario batch-scenario-gen]
                  (let [locked (batch-state (assoc scenario :status :locked))
                        planned (map :request (:submits (actions/margin-rec-batch-plan locked)))
                        locked-effects (actions/apply-margin-rec-batch locked)
                        after-prompt (apply-saves (apply-save-many locked locked-effects)
                                                  locked-effects)
                        replay-payload (some (fn [[effect-id payload]]
                                               (when (= :effects/unlock-agent-trading effect-id)
                                                 payload))
                                             locked-effects)
                        unlocked (assoc-in after-prompt [:wallet :agent :status] :ready)]
                    (or (empty? planned)
                        (and (empty? (submit-requests locked-effects))
                             (not (closes-batch-panel? locked-effects))
                             (= :unlocking (get-in after-prompt [:wallet :agent :status]))
                             (s/valid? ::common/unlock-agent-trading-args [replay-payload])
                             (= [] (actions/apply-margin-rec-batch after-prompt))
                             (= planned
                                (submit-requests
                                 (actions/apply-margin-rec-batch unlocked))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
