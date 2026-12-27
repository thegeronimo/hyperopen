# Delta One volatility

## Purpose and scope

Extend the existing volatility feature to native perpetuals, HIP-3 perpetuals and spot pairs on desktop and mobile. Use the same one-hour forecast for open HIP-3 positions in Risk. Keep fill reconciliation, trade excursions, review reminders and order entry unchanged. Exclude outcome contracts.

## Context References

Direct user request on 21 December 2026, after the [original risk release](../completed/2026-12-20-position-risk-volatility.md) and commit 11c1bd86b. The [exchange info endpoint](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/info-endpoint) defines the exact coin names accepted by candleSnapshot.

## Progress

- [x] Inspect the selector, chart, public request path and position snapshots.
- [x] Share instrument identity between the forecast runtime and UI.
- [x] Verify market and position displays with deterministic fixtures.
- [x] Run gates and browser regressions.

## Surprises & Discoveries

The market selector can match on a base symbol. A forecast must stay scoped to the venue or spot pair even if a display symbol is shared.

A public-data smoke check revealed that long HIP-3 descriptions could push part of the mark under the sticky selector. The subtitle now has a tighter width on compact desktops. On mobile the spot badge moves below the symbol. The spot summary already displays the mark, so its detail panel shows volume and volatility. The loading-state property test now checks one mark and verifies that perpetual-only fields are absent.

## Decision Log

Use the exchange coin for request deduplication and cache lookup. Use the selected pair symbol for display. Keep the 72-hour half-life, contiguous completed hourly candles, 720-return minimum and existing freshness rules. Show a reason for insufficient history. Use only the selected market and positions in the visible Risk view for forecast requests. Do not load the full catalog of price histories.

The HIP-3 position estimate combines its own forecast with a fresh mark from the market context or the corresponding venue snapshot. Liquidation distance additionally requires a fresh liquidation price. Keep those positions outside native trade reconciliation, historical funding, reminders and fill requests.

## Validation and acceptance

Cover two venues with a common symbol, indexed spot, PURR/USDC, quote changes, outcomes, incomplete data, switching and position freshness. Check the desktop overlay and mobile sheet, run the browser regression selection and npm run gates.

## Outcomes & Retrospective

Public snapshots for xyz:GOLD, @107 and PURR/USDC each returned 2,161 consecutive completed hours. An independent weighted sum of squared log returns matched all 18 rounded screen values across the three markets. The signed-in account paths were exercised with simulated data only. Keep forecasts unavailable when data is missing or stale.

The final npm run gates passed 38 of 38 steps, including 11,152 application tests and 764 websocket tests. The broad Chromium pass succeeded on all 48 scenarios. A final run of the eight position and volatility scenarios also covered the 390 px HIP-3 position sheet. Both calibration tests passed. Live BTC depth rendered each of the six net size windows without additional subscriptions.
