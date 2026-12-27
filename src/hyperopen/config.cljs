(ns hyperopen.config)

(goog-define APP_VERSION "0.1.0")

(goog-define POSITION_RISK true)
(goog-define MARKET_VOLATILITY true)

(goog-define VOL_RANGE_PREVIEW true)

(goog-define VOL_RANGE_EXECUTION true)

(goog-define VOL_RANGE_REPORTING true)

(goog-define STRATEGIES_EXECUTION false)

(def config
  {:ws-url "wss://api.hyperliquid.xyz/ws"
   :icon-service-worker-path "/sw.js"
   :app-version APP_VERSION
   :cooldowns {:reconnect-ms 5000
               :reset-subscriptions-ms 5000
               :auto-recover-severe-threshold-ms 30000
               :auto-recover-cooldown-ms 300000}
   :ui {:wallet-copy-feedback-ms 1500
        :order-toast-ms 3500}
   :trading {:agent-expires-after-ms 15000
             :agent-schedule-cancel-ahead-ms 60000
             :agent-schedule-cancel-refresh-ms 30000}
   :ws-migration {:order-fill-ws-first? true
                  :startup-bootstrap-ws-first? true
                  :candle-subscriptions? false
                  :auto-fallback-on-health-degrade? true}
   :startup {:deferred-bootstrap-delay-ms 1200
             :stream-backfill-delay-ms 450
             :funding-history-lookback-ms 604800000
             :per-dex-stagger-ms 120
             :startup-summary-delay-ms 5000}
   :optimizer-history-api {:enabled? true
                           :base-url "https://price-history.hyperopen.xyz"
                           :proxy-policy :approved-proxy-allowed
                           :include-aligned-returns? true
                           :fallback-to-legacy? true
                           :legacy-fallback-request-spacing-ms 200
                           :request-timeout-ms 60000}
   :diagnostics {:timeline-limit 50}
   :vol-range {:preview-enabled? VOL_RANGE_PREVIEW
               :execution-built? VOL_RANGE_EXECUTION
               :reporting-enabled? VOL_RANGE_REPORTING}
   :strategies {:execution-built? STRATEGIES_EXECUTION}
   :messages {:agent-storage-mode-reset "Trading persistence updated. Enable Trading again."
              :agent-protection-mode-reset "Trading session protection updated. Enable Trading again."}})

(defn vol-range-execution-built?
  "True when this build includes Vol Range placement (still needs arming)."
  []
  (boolean (get-in config [:vol-range :execution-built?])))

(defn vol-range-preview-enabled?
  "True when the Vol Range A0 preview capability is on for this build."
  []
  (boolean (get-in config [:vol-range :preview-enabled?])))

(defn strategies-execution-built?
  "True when this build includes Strategies order placement (HO-SPEC-015
  section 6). Off in every build until Milestone 5 turns it on; a browser
  must still opt in."
  []
  (boolean (get-in config [:strategies :execution-built?])))

(defn vol-range-reporting-enabled?
  "True when this build includes Vol Range reporting (spec 15.2)."
  []
  (boolean (get-in config [:vol-range :reporting-enabled?])))
