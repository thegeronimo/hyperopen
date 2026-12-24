---
document_id: HO-SPEC-015
version: "0.4"
status: draft
owner: product-and-trading-engineering
last_reviewed: 2026-12-09
review_cycle_days: 90
source_of_truth: false
target_release: Q1-2027
repository: thegeronimo/hyperopen
repository_commit: 0e0554cfcdb0dd0c9356aec4603f8929f94f0095
---

# HyperOpen Strategies Section and the Weekend Relative-Reversal Strategy

## 1 Purpose

Add a **Strategies** section to HyperOpen: a top-level workspace that houses rule-based, multi-market trading programmes the user configures, supervises and reviews from the browser. Three nouns are used throughout. A **strategy** is a rule, expressed as a strategy document that the runtime interprets (section 13); the app ships some and users may add their own. A **sleeve** is one funded trading account running one strategy with an allocated amount of capital; a subaccount holding $10,000 and running the weekend rule is a sleeve. A **run** is one execution of the strategy's cycle by one sleeve, with its own snapshots, signal, orders, fills and result; for the weekend rule a run is one weekend.

The first strategy is the **weekend relative-reversal** rule on trade.xyz equity perpetuals, taken from the research note of 7 December 2026 ("Weekend relative-reversal strategy on Hyperliquid equity perps: implementation spec"), as revised on 9 December 2026.

The section owns the generic cycle runtime, the strategy registry, the sleeve and run records, the executor, the journal, and the evaluation surfaces. The weekend strategy supplies only its pure rule. The section reuses the agent-wallet signer, the shared nonce coordinator, the committed IndexedDB journal, the named-dex order path and the info endpoints that already exist for Vol Range and the trade ticket.

"Must" identifies an acceptance requirement. A proposed file is marked new. Existing integration points are pinned to the commit above. This document describes a backtested rule and is not investment advice.

### Changes in 0.4

Version 0.4 follows the revised research note and is strategy document version 2. Version 1 stays in the registry so recorded runs resolve their own rule.

- Universe: every live trade.xyz market whose published category is "stocks" (single stocks and ETFs, US and non-US), read at each cycle, replaces the fixed list of 34. A setting leaves named markets out.
- Eligibility adds a previous-weekend volume floor of $250,000, a stricter staleness test, a minimum of 12 eligible markets (was 8), and exclusion of markets whose snapshot read failed.
- A per-market cap of 10% of gross is added to the weights. The four-market worked example stays the fixture for the uncapped rule.
- Costs are per market: half the spread at each of the signal and exit snapshots plus a fee, instead of a flat 4 basis points. The backtest average is 7.7 basis points on gross.
- The fee check is wired to the cost ceiling, which rises from 10 to 20 basis points.
- The weekend loss limit is 3 times the worst backtested weekend (0.54% on gross) at the chosen leverage.
- The expectation for evaluation is 31 basis points a weekend after costs, replacing 22.6.
- Reads share one request-weight budget; open items are replaced; the document contract gains an optional `:cap-share`, an optional `:prior-volume` step option, a `:category` market field and a `:prior-volume-usd` snapshot field.

### 1.1 Product decisions

| Area | Decision |
| --- | --- |
| Placement | New top-level route family `/strategies`, `/strategies/:strategy-id` and `/strategies/:strategy-id/runs/:run-id`, loaded as its own lazy module like `/staking` or `/vaults`, with a desktop nav entry placed like Optimize and a secondary mobile menu entry. A Strategies tab in Portfolio shows every sleeve beside the rest of the account. Each leg deep-links to its market on Trade. |
| Operating model | Supervised, client-side for the first release. The browser must be open with an unlocked agent session at the three scheduled moments. The Sunday exit must additionally have a close-only backstop outside the browser before live trading, or a full external runner if the agent key can be scoped to the sleeve's account (section 7). |
| Account | The strategy runs from a dedicated account that holds nothing else in the universe, chosen in Settings. A subaccount is preferred if subaccounts can trade the xyz dex (open item, section 11); otherwise a separate wallet. The account's positions in the universe are assumed to belong to the strategy. |
| Universe | Every live trade.xyz market whose deployer-published category is "stocks" (single stocks and ETFs, US and non-US), read from `metaAndAssetCtxs` and `perpConciseAnnotations` with `dex "xyz"` at each cycle, so new listings join. On 9 December 2026 that was 106 markets. A setting, "Markets to leave out", drops named coins. Other HIP-3 providers are not used. The universe is frozen on the run at the first snapshot. Section 3 has the detail. |
| Rule | Exactly the backtested rule: Friday 16:00 ET reference, Saturday 11:00 ET signal, Saturday 12:00 ET entry, Sunday 20:00 ET exit, dollar-neutral weights proportional to the relative move, no market above 10% of gross. No rebalancing during the hold. |
| Execution | Marketable limit orders (IOC) priced at a slippage cap from the mid. Reduce-only on exit. Child orders when the order is large relative to visible depth. No chasing. |
| Rebalancing | Not a feature of this rule. The only in-hold actions are the risk controls in section 6, and every trade caused by a risk control is attributed as such in the run report. |
| Isolated margin | Markets flagged `onlyIsolated` are modelled from the first paper run, because excluding them changes the peer average and therefore every signal. Each sleeve setting chooses include or exclude; both variants are recorded in the run so their results can be compared. |
| Live approval | The first live sleeve requires an explicit user approval of the basket before entry and exits automatically. |
| Release gating | Release S0 is paper mode: snapshots, signal table, intended orders and the journal, no signing. Release S1 adds placement behind the strategies execution gate. Release S2 adds the Portfolio Strategies tab, the run report and the cross-strategy evaluation views. |

### 1.2 User-facing meaning

Describe the sleeve as **scheduled, rule-based trading you supervise**. Say what the rule does and when it acts. Do not promise returns. Every screen that shows backtest figures labels them as backtest figures.

## 2 Where this fits in the current code

### 2.1 Existing integration map

| Existing code | Role for Strategies |
| --- | --- |
| `src/hyperopen/route_modules.cljs`, `shadow-cljs.edn` | Register the `strategies_route` module and the `/strategies` route recogniser, following the `:staking` and `:vaults` entries. |
| `src/hyperopen/views/header/nav.cljs` | Add the Strategies nav entry. |
| `src/hyperopen/api/endpoints/market.cljs` | `candleSnapshot`, `l2Book`, `fundingHistory` and `metaAndAssetCtxs` reads are already present. The sleeve adds no new endpoint. |
| `src/hyperopen/api/trading/agent_actions.cljs`, `nonce_coordinator.cljs`, `http.cljs` | Signing, nonce reservation and posting. Strategy sends refuse when nonce coordination is `:degraded`, as Vol Range sends do. |
| `src/hyperopen/order/effects.cljs` | Named-dex order construction (`:dex` on the request). Reuse the request builder; do not duplicate asset-id resolution. |
| `src/hyperopen/vol_range/infrastructure/journal.cljs` | Committed IndexedDB writes. The sleeve uses the same boundary with its own store names. |
| `src/hyperopen/vol_range/infrastructure/execution_gate.cljs` | Template for the strategies execution gate: a build flag plus a per-browser opt-out key. |
| `src/hyperopen/vol_range/infrastructure/execution_watcher.cljs` | Template for the cycle watcher: a timer that re-arms on `visibilitychange` and reconciles after reload. |
| `src/hyperopen/portfolio/optimizer/application/execution.cljs` | Reference for multi-leg IOC entry on thin named-dex books. Lift the pattern; do not call into the optimizer. |
| `src/hyperopen/views/portfolio/account_tabs.cljs` | Add the History tab beside `:vol-range`. |
| `src/hyperopen/runtime/collaborators.cljs`, `effect_adapters.cljs`, `schema/runtime_registration/` | Register strategy actions and effects the way Vol Range registers its three groups. |

### 2.2 Proposed feature ownership (all new)

| Namespace | Owns |
| --- | --- |
| `hyperopen.strategies.contracts` | Versioned strategy-definition, sleeve, run, snapshot, signal-row, target, order-intent, fill, run-result and settings records. State path constants. The strategy definition contract is section 13. |
| `hyperopen.strategies.registry` | Shipped strategy documents plus the user's imported ones, read from IndexedDB. Adding a shipped strategy means adding one document to the catalog. |
| `hyperopen.strategies.catalog.weekend_reversal` | The weekend rule as a strategy document (EDN data): schedule, universe filter, eligibility predicates, target formula, order policy, risk controls, parameters and expectation. No functions. |
| `hyperopen.strategies.domain.expressions` | Pure: the closed expression language of section 13.2 and its evaluator over snapshot rows. |
| `hyperopen.strategies.domain.validate` | Pure: validate a strategy document against the contract, the expression grammar and the parameter bounds; produce human-readable errors. |
| `hyperopen.strategies.infrastructure.interpreter` | Later tier: runs code strategies through the Small Clojure Interpreter in a lazily loaded module with only the strategy input namespaces exposed. |
| `hyperopen.strategies.domain.schedule` | Pure, generic: evaluate a strategy's declared schedule (named steps at wall-clock times in a zone) against a UTC instant; next step, windows, missed-step classification. |
| `hyperopen.strategies.domain.sizing` | Pure, generic: dollar targets to contracts with `szDecimals` rounding, minimum-notional drop, margin projection and gross scaling. |
| `hyperopen.strategies.domain.orders` | Pure, generic: order intents from targets under a strategy's order policy; slippage-capped limit prices, depth-based child splitting, imbalance trim, reduce-only closes sized from actual positions. |
| `hyperopen.strategies.domain.risk` | Pure, generic: loss limit, margin ceiling, net-exposure tolerance, price-bound detection, drawdown stop, each a verdict with a reason and an attribution tag. |
| `hyperopen.strategies.domain.evaluation` | Pure, generic: per-run and per-sleeve statistics from run records (section 12). |
| `hyperopen.strategies.application.cycle` | The generic run state machine: which step is due, which strategy function it calls, what it reads and writes, what a missed step means. Pure transitions over state and clock. |
| `hyperopen.strategies.application.snapshots` | Turn `l2Book` reads into a snapshot record (mid, staleness, depth within 10 basis points). |
| `hyperopen.strategies.application.reconcile` | Compare account positions and working orders against targets and fills; decide `exit-submitted` versus `flat`; produce the run result with its attribution. |
| `hyperopen.strategies.application.replay` | Drive the same cycle state machine over historical hourly candles instead of live books, producing replay runs for evaluation (section 12). |
| `hyperopen.strategies.application.view_model` | Projections for the seven screens. |
| `hyperopen.strategies.infrastructure.reads` | Barrier reads of market list, books, clearinghouse state and fills for the subaccount on the xyz dex. |
| `hyperopen.strategies.infrastructure.info_budget` | One shared token bucket that every Strategies `/info` read takes its weight from (section 3). |
| `hyperopen.strategies.infrastructure.executor` | Place, cancel and close through the agent path. One send per order intent, each with its own committed intent record. |
| `hyperopen.strategies.infrastructure.journal` | Committed IndexedDB records and weekend pruning. |
| `hyperopen.strategies.infrastructure.watcher` | The timer that fires cycle steps, re-arms on visibility change, and reconciles on reload. |
| `hyperopen.strategies.actions`, `execution_actions`, `report_actions` | Action groups registered with the runtime. |
| `hyperopen.views.strategies.*` | Strategies home, the This weekend screen, run detail, sleeve settings, strategy import and editor. |
| `hyperopen.views.portfolio.strategies_tab` | Portfolio tab: every sleeve's allocated equity, exposure, run profit, link to the active run. |

Views consume projections and emit commands. They do not compute the signal, build prices, call IndexedDB or decide whether an order can be retried.

## 3 Universe and data

The universe is every live market on the trade.xyz dex (`dex "xyz"`, coin names of the form `xyz:TICKER`) whose deployer-published category in `perpConciseAnnotations` is "stocks". That covers single stocks and ETFs, US and non-US (Korean, Japanese, Chinese and Indian listings). On 9 December 2026 that was 106 live markets. The list is read at each cycle, so new listings join without a release.

The universe filter works on the category, so it leaves out indices, commodities, currencies, rates and pre-IPO markets. On 9 December 2026, 8 live xyz markets had no published category (STX, SNOW, SMCI, SOXS, RBLX, WULF, COHR, APP) and are therefore left out too. Other HIP-3 providers are not used: their spreads of 6 to 70 basis points and thin books turn the effect into a loss after costs.

The setting "Markets to leave out" (`:excluded-coins`, default empty) drops named coins. The universe is frozen on the run as `:universe-coins` when the first snapshot is taken; the signal read, the exit and the flatness check all use that list, so a listing change mid-weekend never changes what the run must close. Later reads do not fetch categories; a market keeps the category it had when the universe was frozen.

| Need | Request | Fields |
| --- | --- | --- |
| Market list and settings | `metaAndAssetCtxs` with `dex "xyz"` | `name`, `szDecimals`, `maxLeverage`, `onlyIsolated`, `growthMode`, `isDelisted`, `markPx`, `dayNtlVlm`, `openInterest` |
| Market category | `perpConciseAnnotations` with `dex "xyz"` | `category` |
| Snapshot price and depth | `l2Book` per coin | best bid, best ask, size per level |
| Live staleness | `recentTrades` per coin | time of the latest trade |
| Reconstruction of a missed snapshot, and previous-weekend volume | `candleSnapshot` per coin, `1h` | open, close, volume, trade count |
| Funding paid or received | `fundingHistory` per coin, `userFunding` for the subaccount | `fundingRate`, `delta` |
| Account state | `clearinghouseState` for the subaccount with `dex "xyz"` | positions, margin used, account value |
| Fills | `userFillsByTime` for the subaccount | price, size, fee, time, cloid |

The snapshot price is the midpoint of best bid and best ask. If a snapshot was missed because the browser was closed, the cycle may reconstruct it from the opening price of the hourly candle at the snapshot hour and must mark the snapshot as reconstructed in the journal and on the Cycle status screen.

Previous-weekend volume is the sum of hourly candle volume times close, in USD, from Friday 16:00 to Sunday 20:00 ET of the weekend before, read at the Friday reference step.

**Read budget.** Every Strategies `/info` read must take its weight from a shared token bucket (capacity 200, refill 800 per minute, so at most 1,000 weight in any minute) in `hyperopen.strategies.infrastructure.info_budget`, so the sleeve never starves the rest of the app of the shared 1,200 per minute limit. The weights are 2 for `l2Book`, 20 for `recentTrades` and 20 plus 1 per 60 candles for `candleSnapshot`. A live snapshot reads all books first, then trades. Executor and paper exit reads are books only, and the books that an order waits for are read before everything else in the queue. Replay reads categories and selects the universe by filter, and reads two extra weeks of candles so the oldest replayed week has its previous weekend; a replay of about 100 markets takes several minutes.

## 4 Eligibility

A market is eligible on a weekend only if all of these hold:

- It is in the frozen universe, is listed and not delisted, and has a book with both sides at both snapshots.
- It is fresh at each snapshot. A live snapshot needs a last trade less than the staleness limit (default 60 minutes) old; a live snapshot with no trades now fails. A reconstructed snapshot needs at least one trade in its hourly candle.
- It traded at least $250,000 (USD notional, hourly candle volume times close) over the previous weekend, Friday 16:00 to Sunday 20:00 ET. A market with no candle at or before the previous window's start has no previous weekend and is ineligible.
- Its mid is not at the dex's price bound at the signal snapshot.

A market whose snapshot read failed is excluded with the reason `read-failed`. The weekend is skipped when reads failed for more than 10% of the universe. If fewer than the minimum (default 12) markets remain eligible, the weekend is skipped and the Cycle status screen says why.

## 5 Signal and target weights

For each eligible market with reference price P0 and signal price P1: the own move is the natural log of P1 over P0; the relative move is the own move minus the average own move across eligible markets; the target dollar position is minus the gross exposure times the relative move divided by the sum of absolute relative moves. Gross exposure is account equity at the signal snapshot times the leverage setting. Longs and shorts are equal in dollars and the absolute positions sum to the gross exposure.

The worked example from the research note is the acceptance fixture for the uncapped rule: four markets with own moves +2.0%, +0.5%, −0.5% and −2.0% and gross $100,000 produce targets of short $40,000, short $10,000, long $10,000 and long $40,000.

**Per-market cap.** No market may exceed 10% of gross. Apply the cap to the weights as shares of gross (target divided by gross), repeating until no share exceeds the cap, to a maximum of 50 passes: clip every share to the range from −10% to +10%; subtract the average share from each, so longs and shorts balance again; divide every share by the sum of their absolute values, so they add up to 100% of gross again. The cap is declared in the document as an optional `:cap-share` in `:targets` (default 10%, the `:per-market-cap-fraction` parameter). The signal table shows each market's share before and after the cap and whether the cap was met. In the four-market example the cap cannot be met, because four markets at 10% reach only 40% of gross; the cap needs at least 10 eligible markets, which is one reason the minimum is 12.

Contracts are the dollar target divided by the entry mid, rounded down to `szDecimals`. A position below the exchange minimum order value is dropped. With about 100 markets and the 10% cap, a small allocation puts many legs under Hyperliquid's $10 minimum order value; those legs are dropped, as before. If projected initial margin (each notional divided by the market's `maxLeverage`, summed) exceeds the margin ceiling, gross exposure is scaled down before entry and the scaling is shown.

## 6 Execution and risk controls

**Entry.** At Saturday 12:00 ET send one IOC limit per market priced no further than the slippage cap (default 10 basis points) from the mid. Where the order exceeds the size cap (default 25% of visible depth within 10 basis points), split it into child orders spread across the entry window (default 10 minutes). Cancel anything unfilled at the end of the window and keep the smaller position. If longs and shorts differ by more than the imbalance tolerance (default 5% of gross), trim the larger side with reduce-only orders.

**Account.** A run keeps the account on which its entry was approved. Every later send and read uses that one, also when the sleeve is set to another account in between. A live strategy should have an account of its own: its orders add to or reduce positions that the user already holds in the same markets, and the backstop (section 7) closes everything in its coin list.

**Exit.** At Sunday 20:00 ET close what the run opened, in each market at most the position that is there, with reduce-only IOC limits using the same cap and child logic. What an entry order without an answer did is read from the account's fills first (section 8). A run that never sent an entry order closes nothing. If anything of the run remains at the end of the window, widen the cap in steps of 10 basis points and keep closing until flat. Flat before Monday pre-market takes priority over price.

**Reconcile.** At Sunday 20:30 ET read positions, fills and funding, confirm that nothing the run opened is left, and write the weekend result.

**In-hold controls.** Weekend loss limit (close all), margin ceiling (reduce all proportionally), net-exposure tolerance (alert, optional rebalance to neutral), price-bound flag at exit, fee check at the signal (skip the weekend if the expected round-trip cost exceeds the cost ceiling), drawdown stop (halt new entries), and a manual kill switch that cancels all orders and closes all positions reduce-only. Each control changes behaviour relative to the backtested rule and the Settings screen says so.

**Costs.** The assumed round-trip cost is per market: half the spread at the signal snapshot plus half the spread at the exit snapshot plus a round-trip fee. The fee is 2 basis points on growth-mode markets (`:assumed-fee-bps`) and 18 basis points on markets without growth mode (`:fee-bps-without-growth-mode`, suggested and unconfirmed: HIP-3 fees are 2 times the base fee with a 90% discount under growth mode). A reconstructed snapshot cannot show a spread, so 5 basis points (`:fallback-spread-bps`) stand in. The backtest average is 7.7 basis points on gross. Version 1 runs keep their flat 4 basis points.

**Fee check.** At the signal, the expected round-trip cost, the signal spreads plus fees weighted by target size, must be compared with the cost ceiling (default 20 basis points). Above it, the weekend is skipped and the Cycle status screen says why.

**Weekend loss limit.** The limit is 3 times the worst backtested weekend (0.54% on gross) at the chosen leverage: the parameter `:loss-limit-fraction-at-1x` (0.0162) multiplied by leverage, as a fraction of equity.

Every send has a committed intent record before the nonce is reserved. Sends refuse when nonce coordination is degraded or the execution gate is off. The cancel path never depends on the gate.

## 7 Operating model and the Sunday backstop

HyperOpen has no server component that trades. The cycle runs in the browser from a watcher that fires on a timer and re-arms when the tab becomes visible. Each step degrades differently if the browser is closed or the machine is asleep. A missed reference or signal snapshot is reconstructed from hourly candles. A missed entry skips the weekend. A missed exit leaves positions open into Monday and is not acceptable.

Release S1 therefore requires one of two backstops before placement is enabled on mainnet, chosen in the ExecPlan:

- A scheduled Cloudflare Worker (a separate worker project with a cron trigger, since the repo's Pages Functions do not run on a schedule) holding its own agent key that, at Sunday 20:05 ET, reads `clearinghouseState` on the xyz dex and sends reduce-only IOC closes for any position in the universe. It does nothing else and never opens positions.
- An exchange-side timed close, if Hyperliquid provides one for positions. The codebase knows `scheduledCancel` only as an order status; whether a position-level dead-man switch exists is an open item and must be verified before being relied on.

The backstop worker still takes an explicit `UNIVERSE` coin list. With the wider universe the owner must list every stock coin, or the worker needs a follow-up to accept the whole dex (section 11).

Until a backstop exists, the Cycle status screen shows a persistent warning that the browser must stay open through Sunday 20:30 ET and the agent session must be unlocked.

## 8 Screens

The primary screen is **This weekend** (generically, the current run). Opened on Saturday at 11:15 ET it must answer three questions at a glance: what the sleeve will own at noon, what entering and exiting will cost, and what could prevent execution.

| Screen | Shows |
| --- | --- |
| Strategies home | Every strategy in the registry, shipped and imported, with its sleeves, each sleeve's mode (paper or live), armed or paused state, allocated capital, last run result and next scheduled step. Add a sleeve, import a strategy document, or duplicate a shipped one to edit, from here. |
| Strategy editor | The strategy document as a form rendered from the contract: schedule steps, universe filter, eligibility predicates, target formula, order policy, risk controls, parameters and expectation, with validation errors inline and a preview of the targets the formula would have produced on the most recent snapshots. Export as a file. |
| This weekend (current run) | Header: trading account, paper or live, armed state, long and short totals, projected margin, runner health, next scheduled action and countdown in ET and local time. Table before entry: per market the Friday and Saturday mids, own move, relative move, previous-weekend volume, share of gross before and after the cap (with whether the cap was met), target dollars, executable size at current depth, and eligibility with exclusion reason; excluded markets stay visible. The same table after entry: target against filled, entry price against snapshot mid, unrealised profit, margin used. During exit: remaining size per market with the state `exit-submitted` or `flat`. Each row deep-links to the market on Trade. |
| Run detail | A finished run's report: paper basket against actual result, decomposed into missed size, fill prices, fees, funding and risk interventions; per-order slippage against mid, fee, fill time, unfilled remainder, and the oracle session the fill occurred in; both snapshots with provenance. |
| Sleeve settings | Every parameter in section 9, the account, mode, isolated-margin inclusion, the execution gate state, arm and pause, and the flatten (kill switch) control. |
| Portfolio Strategies tab | Every sleeve beside the rest of the account: allocated equity, gross and net exposure, run profit, link to the active run; the evaluation views of section 12. |

A run finishes only after fresh exchange data confirms that nothing it opened is held any more and none of its orders is working. Other positions and orders of the account in these markets stay as they are. An order that was sent without an answer is waited for until its 30 seconds have passed; then the account's fills, by client order id, say what it did, and only then does the exit close what is left. When these fills cannot be read nothing is closed and the mailbox says why. A partially filled close leaves the residual visible and raises an alert. Flatten closes everything in the strategy's markets and repeats until nothing is left, five passes at most. When more than ten minutes have passed since its press or its last pass, because the page was closed or the computer slept, it does not go on by itself; the mailbox offers it again.

Nothing is sent by old numbers. A closing pass, of the exit or of Flatten, that was due more than five minutes ago when it is about to send, because the computer slept in between, sends nothing; the next one reads the account anew. An entry sends nothing at prices that it read more than five minutes ago and is not tried again; when none of its orders left, the run ends as skipped. When the account has had so many fills since an unanswered order that the exchange no longer keeps them all, the exit closes nothing and stops, and the mailbox offers Flatten.

Alerts: missed or failed snapshot, breach of any risk limit, unfilled size at the end of a window, a position still open after the exit window, a change in fees or market settings, and the agent session locked within 15 minutes of a scheduled step.

## 9 Parameters

Values marked "backtest" reproduce the tested rule. The others are suggested starting points that the backtest did not exercise.

| Parameter | Default | Basis |
| --- | --- | --- |
| Reference snapshot | Friday 16:00 ET | backtest |
| Signal snapshot | Saturday 11:00 ET | backtest |
| Entry time | Saturday 12:00 ET | backtest |
| Exit time | Sunday 20:00 ET | backtest |
| Universe | all live trade.xyz stock and ETF markets | backtest |
| Markets to leave out (`:excluded-coins`) | none | suggested |
| Minimum previous-weekend volume per market | $250,000 | backtest |
| Minimum eligible markets | 12 | backtest |
| Weighting | proportional to relative move, dollar-neutral | backtest |
| Per-market cap | 10% of gross | backtest |
| Leverage (gross exposure ÷ equity) | 1× | backtest base case |
| Assumed round-trip cost | each market's spread plus its fee | backtest |
| Round-trip fee, growth-mode markets (`:assumed-fee-bps`) | 2 basis points | backtest |
| Spread assumed when a snapshot shows none (`:fallback-spread-bps`) | 5 basis points | backtest |
| Round-trip fee, markets without growth mode (`:fee-bps-without-growth-mode`) | 18 basis points | suggested (unconfirmed) |
| Staleness limit for a snapshot price | 60 minutes | suggested |
| Entry and exit window | 10 minutes | suggested |
| Slippage cap per order | 10 basis points from mid | suggested |
| Order size cap | 25% of visible depth within 10 basis points | suggested |
| Long-short imbalance tolerance | 5% of gross | suggested |
| Margin ceiling | 70% of equity | suggested |
| Weekend loss limit | 3 times the worst backtested weekend at the chosen leverage (`:loss-limit-fraction-at-1x` 0.0162 times leverage) | suggested |
| Cost ceiling before pausing | 20 basis points round trip on gross | suggested |
| Drawdown stop | 15% below peak equity | suggested |

## 10 Journal

For every run store the strategy id and definition version, the sleeve, both snapshots with timestamps and provenance, the signal table, every order intent and its outcome, every fill, funding payments, risk-control events, and the reconciled result. Records are versioned and migrate forward. Reload recovery reads the journal first and the venue second, and never re-sends an intent whose outcome is unknown without reading the venue.

## 11 Open items

- Confirm the exact taker and maker fee on trade.xyz markets under growth mode, and whether that programme has an end date.
- Confirm the fee on markets without growth mode. The 18 basis point round trip is suggested (HIP-3 fees are 2 times the base fee with a 90% growth-mode discount) and unconfirmed.
- Measure real weekend spreads and depth at Saturday 12:00 and Sunday 20:00 ET for every eligible market.
- Confirm the current oracle hand-over time on Sunday evening and the price-bound rules for stock markets. A reviewer reports external pricing resuming at 20:05 ET, which puts a 20:00 to 20:10 exit on both sides of the transition; every fill records which oracle session it occurred in.
- Decide how to handle isolated-margin markets, which are 87% of trade.xyz stocks. Each sleeve setting includes or excludes them and both variants are recorded.
- Confirm which non-US stock markets have an underlying exchange that is closed all weekend, and whether any should be excluded.
- Decide how the 8 live xyz markets with no published category should be treated if the deployer later assigns one.
- Re-run the backtest at the exact times in this spec using mid prices, once enough order-book history has been collected.
- Simulate fills at the intended account size, including market impact and unfilled orders in the smaller markets, and count the legs dropped under the $10 minimum order value.
- Decide the leverage setting and each suggested risk limit.
- Run the full cycle in paper mode for several weekends and compare the signal table and results with an independent calculation.
- Define the live review rule: how many weekends, and what shortfall against the backtest, pause the strategy.
- The backstop worker (`tools/strategies-backstop-worker`) needs an explicit `UNIVERSE` coin list. With about 106 markets the owner must list every stock coin, or the worker needs a follow-up to accept the whole dex.
- Record whether an agent key can be restricted to one subaccount and what expiry it carries; the backstop worker's key scope depends on it.
- Confirm SCI's bundle size and content-security-policy behaviour in a release build before the code tier is scheduled.

## 12 Evaluation across strategies

Every strategy produces run records in the same shape (section 10), so evaluation is generic and written once in `hyperopen.strategies.domain.evaluation`. For each sleeve it computes, per run and cumulatively: gross return on allocated capital, costs, funding, net return, hit rate, the realised round-trip cost against the strategy's assumed cost, the share of result attributable to risk interventions, and the running equity curve against the strategy's declared expectation (for the weekend rule, version 2: 31 basis points a weekend after costs at 1×, volatility 65 basis points a weekend, annual volatility 4.7%, cost 7.7 basis points, from 52 weekends between December 2025 and December 2026; weekends before 15 May 2026 averaged 9 basis points and later ones 47. Each run is compared with the expectation of its own document version, so version 1 runs keep 22.6 basis points). A sleeve in paper mode and a sleeve in live mode on the same strategy are compared on the same figures, so the gap between paper and live is a first-class number.

Three evaluation views live in the Portfolio Strategies tab. **Sleeve report** is one sleeve's history. **Compare** places every sleeve on the same axes: net return per run, volatility, worst run, realised cost, paper-live gap, and whether the live record is still inside the expectation's confidence band. **Review rule** shows, per strategy, the pause rule the user set (how many runs and what shortfall against expectation pause new entries) and how close the sleeve is to triggering it; the drawdown stop in section 6 is the mechanical form of this rule.

Because a strategy definition is pure functions over snapshots (section 13), the same definition can be driven by `application.replay` over historical hourly candles instead of live books. Replay runs are stored as runs with provenance `replay` and appear in the same views, so a new strategy can be evaluated in the browser against the venue's own history before it is given a paper sleeve. Replay uses candle opens as both snapshot and fill price, so it reproduces the research note's method and its idealised-fill limitation, which the view states.

## 13 Strategy documents

### 13.1 Shape and tiers

A strategy is a **strategy document**: a versioned EDN map the runtime interprets. The app ships documents in its catalog, and a user may import, edit, duplicate and export documents without any code being deployed. Strategies are never loaded as code into the main application: the release build's content-security policy forbids code evaluation, and a document the runtime interprets can be validated, previewed and replayed before it ever reaches an order.

Three tiers of strategy exist, each a superset of the one before.

| Tier | What the user supplies | Release |
| --- | --- | --- |
| Parameterised | A sleeve of a shipped or imported strategy with its parameters changed, universe list included. | S0 |
| Declarative | A strategy document whose universe, eligibility and targets are written in the closed expression language of 13.2. Import, edit, duplicate, export. | S0 for the shipped weekend document; import and editor in S2 |
| Code | A strategy document whose universe, eligibility or targets are Clojure functions run through the Small Clojure Interpreter (SCI), a real interpreter that works under the content-security policy and exposes only the namespaces the runtime hands it. | A later release behind its own gate, taken only if a real strategy cannot be expressed declaratively |

The document has these keys. All are data.

| Key | Meaning |
| --- | --- |
| `:id`, `:name`, `:version`, `:origin` | Identity. `:origin` is `:shipped` or `:imported`. The version is written into every run record so a changed rule never mixes with old runs; editing a document creates a new version. |
| `:description` | Plain-language statement of what the rule does and when it acts. |
| `:schedule` | A vector of named steps, each with a wall-clock time, a time zone, a window length and a kind (`:snapshot`, `:enter`, `:hold`, `:exit`, `:reconcile`), plus the rule for a missed step (`:reconstruct`, `:skip-run`, `:resume`). A snapshot step may carry an optional `:prior-volume {:from <step> :to <step>}`, which reads each market's USD volume over the previous week's window between those steps (the weekend rule uses `{:from :reference :to :exit}`). |
| `:universe` | A filter expression over market fields (dex, coin list, flags such as `onlyIsolated`, daily volume, open interest). |
| `:eligibility` | A vector of predicate expressions over a market's snapshots with named thresholds, and the minimum count. |
| `:targets` | A target expression: a per-market score formula over named snapshots, a cross-sectional transform, and a weighting mode, plus an optional `:cap-share` expression, the largest share of gross any one market may hold (section 5). |
| `:order-policy` | Entry and exit order parameters: order type, slippage cap, depth cap, window, imbalance tolerance, reduce-only on exit, cap-widening steps. |
| `:risk-controls` | The controls from section 6 the strategy enables and their defaults. |
| `:parameters` | Every tunable with default, bounds and basis (`:backtest` or `:suggested`); Sleeve settings and the editor render from this. Expressions refer to parameters by name. |
| `:expectation` | Expected return per run, its volatility, the assumed cost, and the sample it came from, for evaluation. |
| `:report-fields` | Optional extra figures for the run report, as expressions. |

The generic runtime owns everything else: the cycle state machine, snapshots, journal, executor, reconciliation, recovery, alerts, evaluation and every screen. A strategy document chooses targets. It never chooses an order type outside its policy, and it cannot bypass the slippage cap, the margin ceiling, the loss limit, the approval gate or the flatten control, all of which the sleeve owns. That bound is what makes user strategies acceptable: a wrong strategy is a bad basket inside limits the user set elsewhere, not an unbounded trading agent.

### 13.2 Expression language

The expression language is closed and small on purpose. It has literals, parameter references, snapshot field references of the form `[:snapshot <step-name> <field>]` where field is one of mid, bid, ask, depth-within-bps, last-trade-age, candle-open, candle-volume, candle-trades, prior-volume-usd (set only on a step with a `:prior-volume` option); market field references `[:market <field>]`, where field includes `:category` (the deployer-published category, such as `:stocks`); arithmetic, comparison and boolean operators; `ln`, `abs`, `max`, `min`, `clamp`; and the cross-sectional transforms `:demean`, `:rank`, `:zscore`, `:winsorize`, which take the vector of per-market scores. Weighting modes are `:proportional`, `:rank`, `:equal`, each with `:sign` (`:follow` or `:fade`) and `:neutral?` (dollar-neutral when true). There is no iteration, no recursion, no definition of new operators, and no access to anything outside the snapshot rows and market fields passed in. Division by zero and missing fields yield an exclusion for that market, never an error.

The weekend rule in this language: score is `(ln (/ [:snapshot :signal :mid] [:snapshot :reference :mid]))`, transform `:demean`, weighting `:proportional` with `:sign :fade` and `:neutral? true`. Version 2 adds the optional `:cap-share` in `:targets`. The acceptance test is that the uncapped document reproduces the worked example in section 5.

The language will eventually meet a rule it cannot express. The code tier exists so the language can stay small instead of growing into a programming language.

### 13.3 Validation, import and trust

Every document is validated before it can be given a sleeve: shape against the contract, expressions against the grammar, parameter values within bounds, schedule steps consistent (every snapshot an expression names exists and precedes the entry step). Errors are shown inline in the editor in plain language. The editor previews the targets the document would have produced on the most recent stored snapshots, and replay (section 12) can run it over history.

Import reads a file the user chooses; the app never fetches a strategy from a URL. An imported document is shown in full before it is saved. An imported or edited strategy may be given a paper sleeve at once; a live sleeve requires at least one completed paper run of that document version. Exported documents carry their version and origin. Documents live in IndexedDB in their own store and follow the browser-storage rules of the repository.

Code-tier documents, when that release exists, additionally show a warning that the strategy runs user code, run behind a separate gate, and receive exactly the same inputs as declarative ones.

## 14 Sources

Research note: "Weekend relative-reversal strategy on Hyperliquid equity perps: implementation spec", 7 December 2026, as revised on 9 December 2026 (all-stocks universe, volume floor, 10% cap, per-market costs, 31 basis point expectation). Version 0.3 of this document followed the earlier edition of the note. Hyperliquid public info API. The Vol Range specification (HO-SPEC-014, since pruned from the repository) for the execution foundations this sleeve reuses.
