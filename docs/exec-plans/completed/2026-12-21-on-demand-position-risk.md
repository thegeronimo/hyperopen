# Load position risk when a row opens

## Purpose and scope

Prevent collapsed rows from competing with trading chart data on accounts with many positions. Keep the active market header, spot holding inspection, and saved reminders working. Provide a direct way to retry a failed trading chart.

## Context References

Direct user request on 21 December 2026 to defer position analytics after an ETH chart failure on an account with 18 positions. See the [holding analytics plan](2026-12-21-holding-and-venue-analytics.md) and [Hyperliquid rate limits](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/rate-limits-and-user-limits).

## Progress

- [x] Inspect the request paths and count calls in Spectate mode.
- [x] Restrict forecast, fill, funding, price history and market subscription work.
- [x] Test the 18-row workflow, switching, closing, reminders, spot and chart recovery.

## Decision Log

Keep the selected market forecast independent. Request position history on expansion. A saved reminder can still verify the trade without backfilling candles. Share recent fills within one account and invalidate the cache on changes. Never identify a generic chart failure as an HTTP 429 without evidence.

## Surprises & Discoveries

The pre-change Spectate run saw 18 hourly markets and 18 context subscriptions. Extra market candles and execution history were intercepted to avoid a live burst. The empty test replies also showed immediate repeated hourly requests. A separate rendering issue surfaced when pinning a row from the bottom of a long list. The pinned row now has a different parent from the sorted list.

## Validation and acceptance

Verify the request counts before and after selection, including rapid row changes, closure and account isolation. Run the browser suite and repository gates. Keep all account testing read-only.

## Outcomes & Retrospective

The live Spectate check showed 18 positions with one active market subscription before expansion. Switching to Risk added no position-specific history calls. Inspecting a single position fetched one hourly window and one 15-minute price window, with three pages of account fills. ETH daily candles remained loaded. Closing the position stopped the observed risk traffic. Standard account funding pagination and header volatility remain independent of row expansion.

Collapsed rows show size and open P&L. Previously inspected results stay timestamped until a change invalidates them. Saved review reminders can verify a trade without loading price history. The trading chart can be retried on the same timeframe.

The original chart failure had no HTTP status. These counts identify avoidable work and do not establish the original cause. The live check did not observe HTTP 429.
