# Position analytics for HIP-3 and spot holdings

## Purpose and scope

Give venue perpetuals the same position timeline, excursions, costs, review controls and forecast as native perpetuals. Expose spot analytics from Balances without changing trading, transfers or account permissions.

## Context References

Direct user request on 21 December 2026 for NVDA and spot holdings. This extends the [Delta One volatility release](2026-12-21-delta-one-volatility.md). The [exchange account API](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/info-endpoint) returns bounded execution history.

## Progress

- [x] Trace execution, market history, reminder and balance sources.
- [x] Add venue-aware perpetual replay, quote and snapshot handling.
- [x] Introduce holding reconciliation, coverage states and a Balances disclosure.
- [x] Verify the desktop and phone workflows, then run the full gates.

## Decision Log

Match the full market identifier and account. Keep venue-specific funding, settlement currency and fee amounts separate until their units agree. Preserve the existing native store keys. Load spot history on inspection. Use weighted-average acquisition cost and reconcile inventory against the actual holding. Never infer a zero acquisition price for transfers. Suppress unverifiable lifetime totals while retaining supported current figures. Exclude the USDC cash balance, outcomes and external wallet balances.

Choose the spot pair by token index, preferring the USDC quote. Purchases add to the remaining cost, sales realize gains or losses against the current average, and outbound transfers remove inventory at that average. Trading fees reduce received units or change quote cash flow. Missing prices, an unverified quote change or incomplete ledger coverage prevent a full cost history. Where inventory alone reconciles back to zero, show the holding period even when the cost is unknown.

Use the per-market hourly model for spot risk. Show a dollar value when the pair or the balance supplies a USDC valuation. Preserve the quote unit for an unconvertible estimate. Keep funding and liquidation calculations exclusive to perpetuals. Watch only the selected holding and holdings with local reminders. A notification requires the same account, trade identity, size and fresh market data.

## Surprises & Discoveries

The old venue path displayed estimates without replay. Balance rows already have a market value and sometimes an exchange-reported entry notional, which can remain useful even when historical fills are missing.

A balance can be opened just before the first background refresh for a new account. Binding that selection to the network and effective account at click time prevents the refresh from dropping the new selection or keeping an old one. Standard view now waits for a verified entry time before offering its age preview. The funding calculator also had a stacking conflict with the neighboring volatility trigger. Both the hover and pinned cases are covered.

## Validation and acceptance

Check venue collisions, partial exits, mixed fee currencies, closed and reopened holdings, transfers and incomplete price history. Verify history, chart controls and reminder behavior with deterministic account data. Check scope isolation and existing market and trading UI.

## Outcomes & Retrospective

The public NVDA check used a simulated 100-unit position and 222 completed one-minute candles, with local execution and funding fixtures. The chart and table matched independently calculated gross P&L of −$280, MAE of −$297, MFE of +$18 and giveback of $298. These are fixture results only.

A public HYPE check hit a rate limit. An accelerated replay using cached HYPE prices, two purchases, a partial sale, a transfer and fees in two tokens produced a remaining cost of $6,948.66, realized P&L of +$67.95, open P&L of +$614.22 and total P&L of +$682.16. These matched a separate calculation before rounding. No wallet was connected and no order was submitted.

The broad Chromium regression run passed 52 scenarios. All 17 focused scenarios passed after the account selection fix. An immediate-click reproduction retained the new account's panel at each refresh and a separate account switch removed it. The final build also displayed 114.96 units without floating-point noise after the simulated sale and withdrawal.

All 38 repository gates passed, including 11,156 application tests and 764 WebSocket tests. The supplemental build and two Python calibration checks passed. Credible results still depend on a continuous trade and balance history, reliable settlement units, and available price coverage. No private account data was used.
