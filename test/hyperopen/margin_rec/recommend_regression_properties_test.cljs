(ns hyperopen.margin-rec.recommend-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.margin-rec.paths :as paths]
            [hyperopen.margin-rec.recommend :as recommend]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.margin-rec.tiers :as tiers]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.views.account-info.margin-recommendation-panel :as panel]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.account-info.tabs.positions.desktop :as positions-desktop]
            [hyperopen.views.account-info.tabs.positions.mobile :as positions-mobile]
            [hyperopen.views.account-info.tabs.positions.test-support :as positions-support]))

(def ^:private hour-ms 3600000)

(def ^:private risk-modes
  [:conservative :balanced :capital-efficient])

(defn- random-walk-candles
  [n seed]
  (let [rng (paths/mulberry32 seed)]
    (loop [i 0
           c 100.0
           rows []]
      (if (> i n)
        rows
        (let [c* (* c (js/Math.exp (* 0.005 (- (* 2 (rng)) 1))))]
          (recur (inc i)
                 c*
                 (conj rows {:t (* i hour-ms) :o c :c c :l (* c 0.997) :h (* c 1.003)})))))))

(def ^:private candles (random-walk-candles 240 77))

(def ^:private last-close (:c (peek candles)))

(def ^:private alpha-dependent-keys
  [:risk-mode :alpha :status :p-after :recommended :breakdown :reduce-suggestion])

(def ^:private position-inputs-gen
  (gen/let [long? gen/boolean
            size (gen/elements [0.1 0.5 2 7.5 40])
            leverage (gen/elements [3 5 10 20 40])
            equity-pct (gen/choose 1 60)
            funding-bps (gen/choose -20 20)
            dex (gen/elements [nil "xyz"])
            horizon-hours (gen/one-of [(gen/return nil) (gen/choose 1 1000)])]
    (let [szi (if long? size (- size))
          equity (* (/ equity-pct 100) size last-close)
          schedule (tiers/flat-schedule leverage)]
      {:coin (if dex "xyz:TSM" "TSM")
       :dex dex
       :szi szi
       :mark last-close
       :margin-used equity
       :liquidation-px (tiers/liquidation-price schedule szi last-close equity)
       :max-leverage leverage
       :margin-table nil
       :funding-rate-hourly (/ funding-bps 100000)
       :fills []
       :horizon-override-hours horizon-hours})))

(defn- sorted-distribution
  [values]
  (let [arr (js/Float64Array.from (clj->js values))]
    (.sort arr)
    arr))

(def ^:private scenario-gen
  (gen/let [inputs position-inputs-gen
            notional-fractions (gen/vector (gen/choose 0 2000) 5 300)
            computed-mode (gen/elements risk-modes)
            viewed-mode (gen/elements risk-modes)]
    {:inputs inputs
     :required (mapv #(* (/ % 10000) (js/Math.abs (:szi inputs)) last-close)
                     notional-fractions)
     :computed-mode computed-mode
     :viewed-mode viewed-mode}))

(defn- prepare-under
  [inputs mode]
  (recommend/prepare (assoc inputs :candle-rows candles :risk-mode mode)))

(defn- finalize-under
  [{:keys [inputs required]} mode]
  (recommend/finalize (prepare-under inputs mode)
                      (sorted-distribution required)))

(deftest every-mode-is-precomputed-regardless-of-active-mode-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [computed-mode viewed-mode] :as scenario} scenario-gen]
                  (let [computed (finalize-under scenario computed-mode)
                        viewed (finalize-under scenario viewed-mode)]
                    (and (= (set risk-modes) (set (keys (:by-risk-mode computed))))
                         (= (:by-risk-mode computed) (:by-risk-mode viewed))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selecting-a-mode-equals-computing-under-that-mode-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [computed-mode viewed-mode] :as scenario} scenario-gen]
                  (let [computed (finalize-under scenario computed-mode)
                        viewed (finalize-under scenario viewed-mode)
                        selected (margin-rec-state/select-risk-mode computed viewed-mode)]
                    (and (= viewed-mode (:risk-mode selected))
                         (= (select-keys viewed alpha-dependent-keys)
                            (select-keys selected alpha-dependent-keys))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tightest-first [:conservative :balanced :capital-efficient])

(defn- non-increasing?
  [values]
  (every? (fn [[tighter looser]]
            (>= tighter (- looser (* 1e-9 (max 1 (js/Math.abs looser))))))
          (partition 2 1 values)))

(deftest tighter-risk-modes-never-ask-for-less-collateral-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [computed-mode] :as scenario} scenario-gen]
                  (let [by-mode (:by-risk-mode (finalize-under scenario computed-mode))
                        equity (fn [mode] (get-in by-mode [mode :recommended :equity]))
                        additional (fn [mode] (get-in by-mode [mode :recommended :additional]))]
                    (and (non-increasing? (map equity tightest-first))
                         (non-increasing? (map additional tightest-first))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest simulation-seed-ignores-the-risk-mode-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [inputs computed-mode viewed-mode]} scenario-gen]
                  (let [a (prepare-under inputs computed-mode)
                        b (prepare-under inputs viewed-mode)]
                    (= (select-keys (:params a) [:seed :horizon-bars :q :p0])
                       (select-keys (:params b) [:seed :horizon-bars :q :p0])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private now-ms 1780000000000)

(defn- fresh-candles
  []
  (mapv (fn [i]
          {:t (- now-ms (* (- 80 i) hour-ms)) :o 440 :c 440 :l 438 :h 442})
        (range 80)))

(defn- isolated-state
  [{:keys [szi margin-used]} mode]
  (let [position {:coin "xyz:TSM"
                  :szi (str szi)
                  :entryPx "440"
                  :positionValue (str (* (js/Math.abs szi) 440))
                  :marginUsed (str margin-used)
                  :maxLeverage 10
                  :leverage {:type "isolated" :value 10}}]
    {:webdata2 {:clearinghouseState {:assetPositions [] :withdrawable "800"}}
     :perp-dex-clearinghouse {"xyz" {:assetPositions [{:position position}]
                                     :withdrawable "500"}}
     :asset-selector {:market-by-key {"perp:xyz:TSM" {:market-type :perp
                                                      :coin "xyz:TSM"
                                                      :dex "xyz"
                                                      :asset-id 100001
                                                      :maxLeverage 10}}}
     :trading-settings {:margin-rec-risk-mode mode}
     :margin-rec (margin-rec-state/default-state)
     :candles {"xyz:TSM" {margin-rec-state/candle-interval (fresh-candles)}}}))

(def ^:private position-key "xyz:TSM|xyz")

(deftest switching-risk-mode-never-schedules-a-recompute-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [inputs computed-mode viewed-mode]} scenario-gen]
                  (let [computed-state (isolated-state inputs computed-mode)
                        job (margin-rec-state/compute-job
                             computed-state
                             (margin-rec-state/isolated-positions computed-state)
                             now-ms)
                        stored (assoc-in (isolated-state inputs viewed-mode)
                                         (conj margin-rec-state/recs-path position-key)
                                         {:status :ok
                                          :result {}
                                          :input-sig (:input-sig job)
                                          :structural-sig (:structural-sig job)
                                          :computed-at (- now-ms 1000)})
                        after-switch (margin-rec-state/compute-job
                                      stored
                                      (margin-rec-state/isolated-positions stored)
                                      (+ now-ms (* 10 60000)))]
                    (and (some? job) (nil? after-switch)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- hint-follows-viewed-mode?
  [hint computed viewed]
  (let [viewed-additional (get-in viewed [:recommended :additional])
        both-ok? (= :ok (:status computed) (:status viewed))]
    (and (or (nil? hint)
             (and (= viewed-additional (:additional hint))
                  (= (get-in viewed [:recommended :equity]) (:target hint))))
         (or (>= viewed-additional 0.01) (nil? hint))
         (or (not both-ok?) (< viewed-additional 0.01) (some? hint)))))

(deftest stored-result-reads-follow-the-active-mode-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [inputs computed-mode viewed-mode] :as scenario} scenario-gen]
                  (let [computed (finalize-under scenario computed-mode)
                        viewed (finalize-under scenario viewed-mode)
                        base-state (isolated-state inputs viewed-mode)
                        recs {position-key {:status (:status computed)
                                            :result computed
                                            :structural-sig (margin-rec-state/structural-sig
                                                             (margin-rec-state/live-entry base-state position-key))}}
                        state (assoc-in base-state margin-rec-state/recs-path recs)
                        hint (margin-rec-state/modal-hint recs position-key viewed-mode)]
                    (and (= (get-in viewed [:recommended :equity])
                            (margin-rec-state/ready-recommended-equity state position-key))
                         (hint-follows-viewed-mode? hint computed viewed)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- node-children
  [node]
  (if (map? (second node)) (drop 2 node) (rest node)))

(defn- node-by-role
  [root role]
  (some #(when (and (vector? %)
                    (map? (second %))
                    (= role (:data-role (second %))))
           %)
        (tree-seq vector? node-children root)))

(defn- strings-under
  [node]
  (vec (filter string? (tree-seq vector? node-children node))))

(def ^:private view-position-data
  {:position {:coin "xyz:TSM" :szi "2" :entryPx "100" :positionValue "200"
              :liquidationPx "90" :marginUsed "20" :maxLeverage 10
              :leverage {:type "isolated" :value 10}}
   :dex "xyz"})

(defn- render-summary
  [result mode]
  (let [position-data view-position-data]
    (strings-under
     (node-by-role
      (panel/margin-recommendation-panel
       {:position-key position-key
        :rec {:status (:status result) :result result :computed-at 1}
        :row-vm (positions-vm/position-row-vm position-data)
        :read-only? false
        :risk-mode mode
        :anchor nil})
      "margin-rec-summary"))))

(deftest panel-summary-shows-the-selected-mode-recommendation-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [computed-mode viewed-mode] :as scenario} scenario-gen]
                  (= (render-summary (finalize-under scenario viewed-mode) viewed-mode)
                     (render-summary (finalize-under scenario computed-mode) viewed-mode))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rec-recs
  [stored-status result]
  {position-key {:status stored-status :result result :computed-at 1}})

(defn- render-desktop-suggestion
  [stored-status result mode]
  (strings-under
   (node-by-role
    (positions-desktop/position-row-from-vm
     (positions-vm/position-row-vm view-position-data)
     nil nil nil false
     {:margin-rec {:recs (rec-recs stored-status result) :panel nil :risk-mode mode}})
    "margin-rec-row-suggestion")))

(defn- render-mobile-margin-hint
  [stored-status result mode]
  (positions-support/with-phone-viewport
    (fn []
      (let [modal (position-margin/from-position-row
                   {:perp-dex-clearinghouse {"xyz" {:withdrawable "500"}}}
                   view-position-data)]
        (strings-under
         (node-by-role
          (positions-mobile/mobile-position-overlay-outlet
           #{position-key} nil nil modal false
           {:recs (rec-recs stored-status result) :risk-mode mode})
          "position-margin-rec-hint"))))))

(deftest position-row-suggestions-follow-the-selected-mode-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [computed-mode viewed-mode] :as scenario} scenario-gen]
                  (let [viewed (finalize-under scenario viewed-mode)
                        computed (finalize-under scenario computed-mode)]
                    (every? (fn [stored-status]
                              (and (= (render-desktop-suggestion stored-status viewed viewed-mode)
                                      (render-desktop-suggestion stored-status computed viewed-mode))
                                   (= (render-mobile-margin-hint stored-status viewed viewed-mode)
                                      (render-mobile-margin-hint stored-status computed viewed-mode))))
                            (distinct [(:status computed) (:status viewed)])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
