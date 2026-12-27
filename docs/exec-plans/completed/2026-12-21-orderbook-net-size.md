# Order book net size

## Purpose and scope

Replace the full-row glow with optional centered bars in the existing HyperOpen book. The desktop ladder and split mobile book should stay calm and retain their current price selection, own orders, sweep and depth readouts. Support 1, 5, 10, 20, 30 and 60 seconds, initially off with 1 second selected. Remember preferences locally. The next task extends volatility after a commit checkpoint.

## Progress

- [x] Inspect the accepted snapshot and incremental book paths, controls and prior timing measurements. Save the development build for a comparison.
- [x] Implement bounded comparisons and persisted controls.
- [x] Replace flash styling and integrate desktop and mobile presentations.
- [x] Verify deterministic, browser and performance cases and run the complete gate suite.

## Context References

Direct user request on 21 December 2026, following the [order book motion tests](../completed/2026-12-20-order-book-motion-and-selector.md) on local main.

## Surprises & Discoveries

On remount, the native select initially displayed its first option despite the stored preference. Explicit selection on each option fixed the mismatch.

Two events can share a single pending projection. A reference-only update now checks the book in the store before skipping the write, so it cannot hide a price update awaiting the same flush.

## Decision Log

Keep the market projection scheduler and subscriptions intact. Compare the same side and raw numeric price on the active market, independent of row movement, label precision and display units. Use exchange timestamps from accepted books. Keep only a short bounded history of visible sizes outside application state and expose a baseline to the view. Reset after source changes and gaps. A price beyond the old visible ladder has unknown size. Show that state explicitly. A missing level inside covered prices has zero resting size.

Keep the depth wash behind the aligned figures. Use a quiet center tick and a soft fill matching the book side. Left means less, right means more. Retain the selected time beside the toggle and show signed figures on inspection. Respect reduced motion and the animation preference.

## Validation and acceptance

Test all horizons, missing coverage, shifts, grouped quotes, reconnects, stale data, persistence and rendering. Use deterministic Playwright websocket fixtures for market regressions, exercise desktop and mobile and compare the same sequence on both builds. Check the working tree and run npm run gates before committing. No remote operations.

## Outcomes & Retrospective

All 38 gates passed, including 11,149 application tests and 764 websocket tests. All 10 market browser scenarios passed, including the signed depth readout, persistence and mobile price targets.

Two Chromium passes per mode replayed 60 measured compressed BTC events at 100 ms intervals after warm-up. All arrived in the DOM. The previous build measured 24 ms at p95, the new build 24 ms with the feature off and 23–24 ms on. The same two feed subscriptions were present throughout. These are local fixture results. Actual latency depends on the device and exchange. The optional indicator needs fresh book history and samples at up to ten times per second.
