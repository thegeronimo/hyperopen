# Audit open decisions: long-only book, total-loss backtest, liquidation projection, edge bars

Durable context: on 2026-12-08 the maintainer asked for work to continue through the audit findings batches 1 to 10 left for an owner decision, without asking for confirmation, until done. opt-risk-2 has its own ExecPlan, `2026-12-08-opt-risk-2-closest-feasible-assumption-correlations.md`. This plan covers the rest.

## Purpose and decisions

- **opt-objectives-3:** under Long only, an asset set Short was encoded `[0, max]` with no violation. A shortable perp the user had set Short was therefore bought long. A held lock on a short position kept its negative weight, so a long-only run could publish a short.
  - Both are now hard violations, so the run is infeasible instead of quietly reversing a side:
    - `:long-only-short-requested` lists the instruments;
    - `:locked-short-long-only` names one instrument and its weight.
  - Each carries a `:message` that the infeasible panel renders, telling the user to set the asset Long, unlock it, or turn off Long only.
  - The holdings auto-seed gives a held short perp the Short side. A user with one who turns on Long only now sees the conflict, where before their short was bought back and flipped long.
- **opt-objectives-1:** under Long only, Equal Risk and Risk-weighted sizing solved to the gross band's midpoint G, and publishing then rescaled the book to sum to 1. A G below 1 is reachable through a band: `{:gross-min 0.2 :gross-max 1.0}` passes the presolve's gross-maximum check. Measured through the real engine with 0.4 caps, the published weights reached 0.46 (Risk-weighted sizing) and 0.64 (Equal Risk).
  - `equal-risk/exposure-targets`, which both objectives read, now targets the encoded net target under Long only. A long-only book's gross is its net, and Long only pins net to 1, so the solve and the published book agree.
  - The four other objectives already solved to net 1 under Long only.
  - Rejected: publishing the solved G instead. It would contradict the long-only net pin that every other objective obeys.
- **portfolio-metrics-2:** `tear_sheet.backtest/run` had no floor. A leveraged or short target could fall below -100%; metrics normalization then dropped those rows, and the hero stats showed a survivable loss.
  - The backtest now stops at total loss. From the first step where the book's value is zero or less, every row reads -100%, trading stops (as on a liquidated account), and `:wiped-out-ms` records when.
  - Normalization is unchanged. Its drop rule is pinned by committed formal vectors, and with the floor no optimizer row reaches it.

- **trading-core-5:** the ticket's Liquidation Price was wrong in three ways:
  - any open position's own `liquidationPx` was shown whatever the order;
  - a flat projection used all available-to-trade as the buffer;
  - margin mode and leverage were ignored.

  New `domain.trading.liquidation` projects the position the order leaves behind with Hyperliquid's formula, `p − d·margin_available/|s|/(1 − l·d)`, where the maintenance leverage is 2 × maxLeverage:
  - Isolated: the posted margin is |s|p/leverage for a new or flipped position, the existing margin plus the added notional/leverage when adding, and the same share of margin as of size when reducing.
  - Cross: the cross account value, less the maintenance requirement of the other cross positions (`crossMaintenanceMarginUsed` less this asset's own share) and of the new position.
  - An existing position's mode wins over the form's, because Hyperliquid cannot change the mode of an open position.
  - With no order size the ticket shows the position's own `liquidationPx`, as before. Portfolio-margin accounts keep the position's own price.
  - Everything is priced at the order's reference price. Account value and isolated margin arrive marked at mark, so they are moved to the reference price by the current position's PnL. A limit order away from mark therefore projects its own fill.
  - A projected price on the wrong side of the reference price (a long liquidated above it) means bad inputs and shows nothing.
  - Portfolio-margin and unified accounts back perps with spot collateral, not the perp clearinghouse's account value. For them the ticket keeps the position's own price when there is no order, and shows nothing once an order would change the position, instead of a stale number.
  - Checked against a live clearinghouse payload: `crossMaintenanceMarginUsed` equals Σ positionValue / (2 × maxLeverage), confirming the maintenance rate. Not verified: whether an isolated position's `marginUsed` includes unrealized PnL. The projection treats it as marked at mark, so an existing isolated position's projection may be off by its PnL until that is checked against a live isolated position.
- **history-5 (no change):** a corrupt bar at either end of a series, such as closes `[100 101 0.25]`, stays. It contains no rejected return, so dropping it means calling a one-way move of up to −99.75% bad data. No measurement bounds the worst real down bar of a sparse vault: a vault sampled every 13 days can really lose two thirds, and total losses are exactly what portfolio-metrics-2 exists to show. A measured downside bound is the way to revisit this.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests:
  - `test/hyperopen/portfolio/optimizer/application/engine_long_only_book_test.cljs` covers the Short request, the locked short, an all-long control, and the objectives-1 guards.
  - `tear_sheet_backtest_test.cljs` `a-book-that-loses-everything-stays-at-total-loss-test`.
  - `test/hyperopen/state/trading/liquidation_projection_test.cljs` covers the audit's four counterexamples (isolated 20x sell and buy within r/L, leverage and mode changing the price, a flip reading the new side) plus a close and an isolated reduction. Three `market_summary_test.cljs` expectations that pinned the old projection are updated: a flip's price, the flat SOL case (52/148 → 50.5/148.5), and a cross add that can no longer be liquidated by price.
- Red check: with the source changes reversed:
  - the Short-request, locked-short and total-loss assertions fail;
  - 8 of the 12 liquidation assertions fail;
  - the objectives-1 band case published 0.46 and 0.64 against a 0.4 cap.

  The all-long, gross-below-1-rejected and surviving-book cases pass on the old code, because they guard existing behaviour.
- `tear_sheet_model_test.cljs` `a-wiped-out-target-reports-total-loss-test` checks the hero stats: −100% cumulative return and a full drawdown, with no NaN. Nothing in the UI reads `:wiped-out-ms` yet; the stats themselves now say total loss.
- `metrics_and_submit_test.cljs` expected the old flat projection, $52.00. It now expects $50.51.

## Progress

- [x] opt-objectives-3 violations.
- [x] opt-objectives-1: long-only Equal Risk and Risk-weighted sizing target net 1.
- [x] Backtest floor at total loss.
- [x] Post-fill liquidation projection.
- [x] history-5 kept, with reasons.

## Browser check (2026-12-08)

Spectating public mainnet accounts on the dev build:

- Unified account, HYPE cross short, no order: the ticket showed $90.42, the exchange's own liquidationPx.
- Classic account, 10M USDC BTC short at 47,399 over an existing 0.3 BTC cross long: $56,647.63, equal to the hand formula from the app's account value (2,166,143.53) and cross maintenance (68,677.69).
- Classic account, 10,000 USDC ETH isolated 20x long at 1,432.30 (maxLeverage 25): $1,388.45, equal to the hand formula.
- Unified account with an order: the blank price carried the "position risk is low" tooltip, which read as a safety claim. The summary now flags `:liquidation-unprojected?` and the footer says the ticket does not project a price for unified and portfolio-margin accounts.
