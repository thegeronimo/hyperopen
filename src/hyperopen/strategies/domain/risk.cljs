(ns hyperopen.strategies.domain.risk
  "Risk-control verdicts (HO-SPEC-015 section 6, in-hold controls).

  Every control takes a map of already-resolved numbers and returns a verdict:

  `{:control :breached? :reason :action :attribution :risk-control}`

  `:action` is one of `:close-all`, `:reduce-all`, `:alert`,
  `:pause-entries`, `:exclude` or `:none` (always `:none` when not breached).
  The attribution tag follows any order the verdict causes into the run
  record, so a result can be split into the rule's part and the controls'
  part. A control whose inputs are missing or not finite is not breached and
  says so in its reason. Pure."
  (:require [clojure.string :as str]))

(def ^:private price-bound-epsilon 1e-6)

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(defn- fmt [x]
  (if (finite? x) (.toFixed x 2) "n/a"))

(defn- fmt-pct [fraction]
  (if (finite? fraction) (str (.toFixed (* 100 fraction) 2) "%") "n/a"))

(defn- verdict
  ([control breached? reason action]
   (verdict control breached? reason action nil))
  ([control breached? reason action extra]
   (merge {:control control
           :breached? (boolean breached?)
           :reason reason
           :action (if breached? action :none)
           :attribution :risk-control}
          extra)))

(defn- missing [control]
  (verdict control false "Not evaluated: an input is missing." :none))

(defn run-loss-limit
  "Close everything when the run's loss reaches the limit:
  breached when `run-pnl-usd <= -(limit-fraction * equity-usd)` (a loss
  exactly at the limit breaches)."
  [{:keys [run-pnl-usd equity-usd limit-fraction]}]
  (if-not (every? finite? [run-pnl-usd equity-usd limit-fraction])
    (missing :run-loss-limit)
    (let [limit-usd (* limit-fraction equity-usd)
          breached? (<= run-pnl-usd (- limit-usd))]
      (verdict :run-loss-limit breached?
               (if breached?
                 (str "Run loss $" (fmt (- run-pnl-usd)) " reached the limit of $" (fmt limit-usd)
                      " (" (fmt-pct limit-fraction) " of equity); closing all positions.")
                 (str "Run P&L $" (fmt run-pnl-usd) " is inside the loss limit of $" (fmt limit-usd) "."))
               :close-all
               {:limit-usd limit-usd}))))

(defn margin-ceiling
  "Reduce every position proportionally when margin used exceeds
  `ceiling-fraction * equity-usd` (margin exactly at the ceiling is fine).
  A breach carries `:factor` = ceiling / margin used, the multiplier to apply
  to every position."
  [{:keys [margin-used-usd equity-usd ceiling-fraction]}]
  (if-not (every? finite? [margin-used-usd equity-usd ceiling-fraction])
    (missing :margin-ceiling)
    (let [ceiling-usd (* ceiling-fraction equity-usd)
          breached? (and (pos? margin-used-usd) (> margin-used-usd ceiling-usd))
          factor (if breached? (/ (max ceiling-usd 0) margin-used-usd) 1)]
      (verdict :margin-ceiling breached?
               (if breached?
                 (str "Margin used $" (fmt margin-used-usd) " exceeds the ceiling of $" (fmt ceiling-usd)
                      " (" (fmt-pct ceiling-fraction) " of equity); reducing all positions to "
                      (fmt-pct factor) ".")
                 (str "Margin used $" (fmt margin-used-usd) " is within the ceiling of $" (fmt ceiling-usd) "."))
               :reduce-all
               {:factor factor :ceiling-usd ceiling-usd}))))

(defn net-exposure
  "Alert when `|long-usd - short-usd| > tolerance-fraction * gross-usd`
  (a gap exactly at the tolerance is fine)."
  [{:keys [long-usd short-usd gross-usd tolerance-fraction]}]
  (if-not (every? finite? [long-usd short-usd gross-usd tolerance-fraction])
    (missing :net-exposure)
    (let [gap (js/Math.abs (- long-usd short-usd))
          tolerance-usd (* tolerance-fraction gross-usd)
          breached? (> gap tolerance-usd)]
      (verdict :net-exposure breached?
               (str "Longs $" (fmt long-usd) " and shorts $" (fmt short-usd) " differ by $" (fmt gap)
                    (if breached? ", over" ", within") " the tolerance of $" (fmt tolerance-usd) ".")
               :alert
               {:gap-usd gap :tolerance-usd tolerance-usd}))))

(defn price-bound
  "Exclude a market whose mid sits at its discovery bound. trade.xyz bounds
  the mark to +/-(1 / max-leverage) of a reference price, so the market is
  excluded when `|mid / reference-px - 1| >= 1 / max-leverage - 1e-6`
  (reaching the bound, less a float tolerance, excludes). `:coin` is copied
  into the verdict when given."
  [{:keys [coin mid reference-px max-leverage]}]
  (if-not (and (every? finite? [mid reference-px max-leverage])
               (pos? reference-px) (pos? max-leverage))
    (merge (missing :price-bound) (when coin {:coin coin}))
    (let [distance (js/Math.abs (- (/ mid reference-px) 1))
          bound (/ 1 max-leverage)
          breached? (>= distance (- bound price-bound-epsilon))]
      (verdict :price-bound breached?
               (str (or coin "Market") " mid is " (fmt-pct distance) " from its reference; the bound is "
                    (fmt-pct bound) (if breached? ", so it is excluded." "."))
               :exclude
               (cond-> {:distance-fraction distance :bound-fraction bound}
                 coin (assoc :coin coin))))))

(defn round-trip-cost-bps
  "Round-trip cost in bps: `2 * (taker-fee-bps + half-spread-bps)`."
  [taker-fee-bps half-spread-bps]
  (* 2 (+ taker-fee-bps half-spread-bps)))

(defn cost-ceiling
  "Pause entries when the expected round-trip cost
  `2 * (taker-fee-bps + half-spread-bps)` exceeds `ceiling-bps` (a cost
  exactly at the ceiling is fine). `:coin` is copied into the verdict when
  given, since the fee differs per market (growth mode)."
  [{:keys [coin taker-fee-bps half-spread-bps ceiling-bps]}]
  (if-not (every? finite? [taker-fee-bps half-spread-bps ceiling-bps])
    (merge (missing :cost-ceiling) (when coin {:coin coin}))
    (let [cost (round-trip-cost-bps taker-fee-bps half-spread-bps)
          breached? (> cost ceiling-bps)]
      (verdict :cost-ceiling breached?
               (str "Round-trip cost " (fmt cost) " bps is " (if breached? "over" "within")
                    " the ceiling of " (fmt ceiling-bps) " bps" (if breached? "; pausing entries." "."))
               :pause-entries
               (cond-> {:cost-bps cost} coin (assoc :coin coin))))))

(defn drawdown-stop
  "Pause new entries when equity has fallen `stop-fraction` or more below
  its peak: breached when `(peak - equity) / peak >= stop-fraction` (a
  drawdown exactly at the stop breaches)."
  [{:keys [equity-usd peak-equity-usd stop-fraction]}]
  (if-not (and (every? finite? [equity-usd peak-equity-usd stop-fraction]) (pos? peak-equity-usd))
    (missing :drawdown-stop)
    (let [drawdown (/ (- peak-equity-usd equity-usd) peak-equity-usd)
          breached? (>= drawdown stop-fraction)]
      (verdict :drawdown-stop breached?
               (str "Equity is " (fmt-pct (max drawdown 0)) " below its peak; the stop is " (fmt-pct stop-fraction)
                    (if breached? ", so new entries are paused." "."))
               :pause-entries
               {:drawdown-fraction drawdown}))))

(def ^:private controls
  [[:run-loss-limit run-loss-limit]
   [:margin-ceiling margin-ceiling]
   [:net-exposure net-exposure]
   [:price-bound price-bound]
   [:cost-ceiling cost-ceiling]
   [:drawdown-stop drawdown-stop]])

(defn evaluate-all
  "Every verdict for the controls present in `inputs`, breached first, each
  group in control order. `inputs` maps a control key (`:run-loss-limit`,
  `:margin-ceiling`, `:net-exposure`, `:price-bound`, `:cost-ceiling`,
  `:drawdown-stop`) to that control's input map; `:price-bound` and
  `:cost-ceiling` may instead be a sequence of per-market maps, giving one
  verdict per market."
  [inputs]
  (let [verdicts (into []
                       (mapcat (fn [[k f]]
                                 (let [input (get inputs k)]
                                   (cond
                                     (nil? input) nil
                                     (map? input) [(f input)]
                                     :else (map f input)))))
                       controls)]
    (into (filterv :breached? verdicts) (remove :breached? verdicts))))

(defn breached-actions
  "Distinct actions of the breached verdicts, in verdict order."
  [verdicts]
  (into [] (comp (filter :breached?) (map :action) (distinct)) verdicts))

(defn summary
  "One-line summary of breached verdicts' reasons, or nil when none."
  [verdicts]
  (let [reasons (keep #(when (:breached? %) (:reason %)) verdicts)]
    (when (seq reasons) (str/join " " reasons))))
