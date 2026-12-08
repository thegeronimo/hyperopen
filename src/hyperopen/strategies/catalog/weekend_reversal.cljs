(ns hyperopen.strategies.catalog.weekend-reversal
  "The weekend relative-reversal strategy as a document (HO-SPEC-015 v0.3,
  sections 3 to 9). Data only: the runtime interprets it exactly as it would
  interpret a document a user imported.

  The rule: at Saturday 11:00 ET take each market's log move since Friday's
  16:00 ET close, subtract the average move across eligible markets, and hold
  a dollar position opposite to that relative move, sized in proportion to
  it, so longs and shorts are equal in dollars. Enter at 12:00 Saturday,
  close everything at 20:00 Sunday, before trade.xyz's external stock pricing
  resumes at 20:05.")

(def universe-coins
  ["xyz:NVDA" "xyz:TSLA" "xyz:SNDK" "xyz:MU" "xyz:GOOGL" "xyz:CRWV" "xyz:MSTR"
   "xyz:AAPL" "xyz:EWY" "xyz:CRCL" "xyz:NBIS" "xyz:AMD" "xyz:INTC" "xyz:META"
   "xyz:AMZN" "xyz:MRVL" "xyz:ORCL" "xyz:MSFT" "xyz:COIN" "xyz:TSM" "xyz:IREN"
   "xyz:HOOD" "xyz:NET" "xyz:AVGO" "xyz:LLY" "xyz:BABA" "xyz:PLTR" "xyz:SOXL"
   "xyz:ARM" "xyz:RKLB" "xyz:DELL" "xyz:CRWD" "xyz:MRNA" "xyz:BE"])

(def document
  {:id :weekend-reversal
   :name "Weekend Relative Reversal"
   :version 1
   :origin :shipped
   :description
   "Each weekend, buy the trade.xyz stock perps that fell most against their peers since Friday's close and short those that rose most, in equal dollars. Enter Saturday 12:00 ET, close everything Sunday 20:00 ET before external stock pricing resumes. No rebalancing during the hold."
   :schedule
   {:zone "America/New_York"
    :steps [{:id :reference :kind :snapshot :day :friday :time "16:00" :window-minutes 10 :missed :reconstruct}
            {:id :signal :kind :snapshot :day :saturday :time "11:00" :window-minutes 10 :missed :reconstruct}
            {:id :entry :kind :enter :day :saturday :time "12:00" :window-minutes 10 :missed :skip-run}
            {:id :hold :kind :hold :day :saturday :time "12:10" :window-minutes 0 :missed :resume}
            {:id :exit :kind :exit :day :sunday :time "20:00" :window-minutes 10 :missed :resume}
            {:id :reconcile :kind :reconcile :day :sunday :time "20:30" :window-minutes 30 :missed :resume}]}
   :universe
   {:dex "xyz"
    :filter [:and
             [:in [:market :coin] [:param :universe-coins]]
             [:not [:market :delisted?]]
             [:or [:param :include-isolated?] [:not [:market :only-isolated?]]]]}
   :eligibility
   {:minimum-count [:param :minimum-eligible]
    :predicates [{:id :has-reference-price :test [:some? [:snapshot :reference :mid]]}
                 {:id :has-signal-price :test [:some? [:snapshot :signal :mid]]}
                 {:id :reference-fresh
                  :test [:or [:not [:some? [:snapshot :reference :last-trade-age-ms]]]
                         [:<= [:snapshot :reference :last-trade-age-ms] [:* [:param :staleness-minutes] 60000]]]}
                 {:id :signal-fresh
                  :test [:or [:not [:some? [:snapshot :signal :last-trade-age-ms]]]
                         [:<= [:snapshot :signal :last-trade-age-ms] [:* [:param :staleness-minutes] 60000]]]}]}
   :targets
   {:score [:ln [:/ [:snapshot :signal :mid] [:snapshot :reference :mid]]]
    :transform :demean
    :weighting :proportional
    :sign :fade
    :neutral? true}
   :order-policy
   {:order-type :ioc-limit
    :slippage-cap-bps [:param :slippage-cap-bps]
    :depth-cap-fraction [:param :depth-cap-fraction]
    :depth-window-bps 10
    :window-minutes 10
    :imbalance-tolerance-fraction [:param :imbalance-tolerance-fraction]
    :exit-reduce-only? true
    :exit-cap-step-bps 10}
   :risk-controls
   {:run-loss-limit-fraction [:param :run-loss-limit-fraction]
    :margin-ceiling-fraction [:param :margin-ceiling-fraction]
    :net-exposure-tolerance-fraction [:param :imbalance-tolerance-fraction]
    :cost-ceiling-bps [:param :cost-ceiling-bps]
    :drawdown-stop-fraction [:param :drawdown-stop-fraction]
    :exclude-at-price-bound? true}
   :parameters
   {:universe-coins {:label "Universe" :kind :coin-list :default universe-coins :basis :backtest}
    :include-isolated? {:label "Include isolated-margin markets" :kind :boolean :default true :basis :backtest}
    :minimum-eligible {:label "Minimum eligible markets" :kind :number :default 8 :min 2 :max 34 :basis :backtest}
    :leverage {:label "Leverage (gross exposure over allocated capital)" :kind :number :default 1 :min 0.1 :max 8 :basis :backtest}
    :assumed-cost-bps {:label "Assumed round-trip cost (bps of gross)" :kind :number :default 4 :min 0 :max 50 :basis :backtest}
    :staleness-minutes {:label "Snapshot staleness limit (minutes)" :kind :number :default 60 :min 1 :max 1440 :basis :suggested}
    :slippage-cap-bps {:label "Slippage cap per order (bps from mid)" :kind :number :default 10 :min 1 :max 100 :basis :suggested}
    :depth-cap-fraction {:label "Order size cap (fraction of depth within 10 bps)" :kind :number :default 0.25 :min 0.01 :max 1 :basis :suggested}
    :imbalance-tolerance-fraction {:label "Long-short imbalance tolerance (fraction of gross)" :kind :number :default 0.05 :min 0 :max 0.5 :basis :suggested}
    :margin-ceiling-fraction {:label "Margin ceiling (fraction of equity)" :kind :number :default 0.7 :min 0.1 :max 1 :basis :suggested}
    :run-loss-limit-fraction {:label "Run loss limit (fraction of equity)" :kind :number :default 0.0174 :min 0.001 :max 0.5 :basis :suggested}
    :cost-ceiling-bps {:label "Cost ceiling before pausing (bps round trip)" :kind :number :default 10 :min 1 :max 100 :basis :suggested}
    :drawdown-stop-fraction {:label "Drawdown stop (fraction below peak equity)" :kind :number :default 0.15 :min 0.01 :max 0.9 :basis :suggested}}
   :expectation
   {:return-bps-per-run 22.6
    :volatility-bps-per-run 60
    :cost-bps-per-run 4
    :sample "55 weekends, November 2025 to December 2026, 4-hour candles; the first half is not distinguishable from zero"}
   :report-fields []})
