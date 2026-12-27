(ns hyperopen.account.places-that-send-test
  "A new place that sends for an account has to be listed here with the effects that lead
  to it, and each of those has to say why a repeat does not act twice."
  (:require [clojure.set :as set]
            [cljs.test :refer-macros [deftest is]]
            [hyperopen.account.guarded-effects :as guarded-effects]))

(def ^:private root "src/hyperopen/")

(def ^:private subaccount-effects
  [:effects/api-create-subaccount
   :effects/api-rename-subaccount
   :effects/api-transfer-subaccount])

(def ^:private referral-effects
  [:effects/api-set-referrer
   :effects/api-register-referrer
   :effects/api-claim-referral-rewards])

(def ^:private effects-by-place
  {"funding/effects.cljs" [:effects/api-submit-funding-send
                           :effects/api-submit-funding-transfer
                           :effects/api-submit-funding-withdraw]
   "funding/repay.cljs" [:effects/api-submit-funding-repay]
   "funding/application/deposit_submit.cljs" [:effects/api-submit-funding-deposit]
   "funding/infrastructure/wallet_rpc.cljs" [:effects/api-submit-funding-transfer]
   "order/effects.cljs" [:effects/api-submit-order
                         :effects/api-cancel-order
                         :effects/api-submit-position-tpsl
                         :effects/api-submit-position-margin]
   "referrals/effects.cljs" referral-effects
   "runtime/action_adapters/wallet.cljs" [:effects/enable-agent-trading]
   "runtime/effect_adapters.cljs" (into subaccount-effects
                                        [:effects/api-authorize-api-wallet
                                         :effects/api-remove-api-wallet])
   "runtime/effect_adapters/borrow_lend.cljs" [:effects/api-submit-borrow-lend]
   "runtime/effect_adapters/outcome_merge.cljs" [:effects/api-submit-outcome-merge]
   "runtime/effect_adapters/portfolio_optimizer.cljs" [:effects/execute-portfolio-optimizer-plan]
   "runtime/effect_adapters/portfolio_optimizer_vault_funding.cljs"
   [:effects/run-portfolio-optimizer-vault-funding]
   "runtime/effect_adapters/referrals.cljs" referral-effects
   "runtime/effect_adapters/strategies.cljs" [:effects/strategies-io]
   "runtime/effect_adapters/vol_range_execution.cljs" [:effects/vol-range-execute]
   "staking/effects.cljs" [:effects/api-submit-staking-deposit
                           :effects/api-submit-staking-withdraw
                           :effects/api-submit-staking-delegate
                           :effects/api-submit-staking-undelegate]
   "subaccounts/management_effects.cljs" subaccount-effects
   "vaults/effects/transfer.cljs" [:effects/api-submit-vault-transfer]})

(def ^:private places-without-an-effect
  {"api/trading.cljs" "Passes on to the sender."
   "wallet/agent_safety.cljs" "Sets the time at which open orders are cancelled. A repeat sets the same one."})

(def ^:private effects-that-send-nothing
  #{:effects/confirm-api-submit-order})

(defn- sources
  [directory]
  (let [fs (js/require "fs")]
    (mapcat (fn [entry]
              (let [path (str directory (.-name entry))]
                (cond
                  (.isDirectory entry) (sources (str path "/"))
                  (re-find #"[.]clj[cs]$" path) [[path (.readFileSync fs path "utf8")]])))
            (.readdirSync fs directory #js {:withFileTypes true}))))

(def ^:private sends-pattern
  #"(?<!`)(?:trading|trading-api|agent-actions|user-actions|delivery)/(?:submit-[a-z0-9-]+|cancel-order|create-sub-account|modify-sub-account|transfer-sub-account(?:-spot)?|set-referrer|register-referrer|claim-rewards|schedule-cancel|approve-agent|sign-and-post[a-z-]*)!|\"eth_sendTransaction\"")

(defn- only-pretends?
  [path]
  (re-find #"/telemetry/console_preload/" path))

(deftest every-place-that-sends-is-listed-test
  (is (= (into (sorted-set)
               (mapcat keys)
               [effects-by-place places-without-an-effect])
         (into (sorted-set)
               (comp (remove (comp only-pretends? first))
                     (filter (comp #(re-find sends-pattern %) second))
                     (map #(subs (first %) (count root))))
               (sources root)))))

(deftest every-effect-that-leads-there-is-classified-test
  (is (= (set/difference (into (set (keys guarded-effects/guarded-effects))
                               (keys guarded-effects/repeatable-effects))
                         effects-that-send-nothing)
         (set (mapcat val effects-by-place)))))
