# Guard the fast order book snapshot timestamp and investigate CPU use

## Purpose and scope

This direct maintainer request follows the live comparison of `1513acfe1` and main `df782f894`. Continue the [grouped book investigation](../completed/2026-12-20-grouped-order-book-correctness.md) on `fix/market-update-latency`. Prevent a delta arriving at the fast snapshot timestamp from corrupting depth. Retest precision switching in development and optimized builds. Investigate CPU separately and leave the application’s rendering settings unchanged.

## Progress

- [x] Reproduce the captured ETH change from three to four significant figures on the pre-fix builds.
- [x] Add a handler regression with the observed prices and timestamps plus a compressed WebSocket browser test.
- [x] Implement the timestamp guard and repeat the deterministic ETH and BTC replays.
- [x] Check 24 live market and precision choices per build.
- [x] Profile CPU with controlled feeds and reversible browser-only interventions.
- [x] Verify the final tests and repository gates.

## Surprises & Discoveries

At exchange time 1797819553789 both snapshot feeds sent 20 bids from 1517 through 1498 and 20 asks from 1518 through 1537. The next fast delta carried the same timestamp and no removals. It updated bids 1510, 1480, 1360, 1330 and ask 1520. Every price passed the four-digit grouping check. Applying this delta left 23 bids while preserving the best bid and ask. Regular snapshots briefly restored 20 bids, then another delta brought back the extra levels. Quantities were absent from the capture, so tests use distinct synthetic sizes.

## Decision Log

- Keep the most recent accepted fast snapshot time for each active coin alongside its indexed sides. Invalidate it with those sides on selection changes or quarantine. Socket and generation checks precede the guard. An accepted replacement fast snapshot sets its own timestamp.
- Ignore every delta at the current seed timestamp before checking prices, mutating levels, publishing, crediting freshness or sending recovery messages. A second duplicate is equally unsafe. The regular snapshot feed does not establish the fast index base.
- Retain the existing strictly-older check. At a later timestamp, multiple deltas can be valid. Same-time replacement snapshots also remain valid. The wire lacks a grouping ID for each delta. Prioritizing a complete snapshot at its own timestamp is supported by the recorded prices, with a residual risk if the provider changes levels again within that same millisecond.

## Validation and acceptance

Run `npm run setup:worktree`, `npm run test:websocket`, and the focused `tools/playwright/test/market-updates.spec.mjs` test before broadening to the market suite, smoke tests and `npm run gates`. Use `npx shadow-cljs --force-spawn compile app` and `npx shadow-cljs --force-spawn release app` on matching source. Replay the ETH frames in both message formats and verify complete bid and ask ladders through later updates. Use read-only live market data for the switch run, checking both subscription acknowledgements and rendered depth after each change. Use local fixtures for the CPU comparison to control update frequency and rendering work.

## Outcomes & Retrospective

The original browser builds both reproduced the extra bids. The guarded builds passed 240 ETH checks across both builds and 216 BTC checkpoints per build across 17,280 BTC price cells. Both builds passed all 24 live BTC, ETH and GMX selections, covering 35,880 settled prices. All 110 independently reconstructed price ladders matched same-time snapshots. Seven samples during selection briefly retained the previous prices. Live GMX data reproduced the same risk as ETH. Replaying that stream without the guard yielded a 21st bid.

The initial run overlapped other live browser tests and stopped after 17 HTTP 429 responses. The isolated ten-minute rerun saw none. Each build still recorded ten HTTP 500 responses on outcome book requests, seven rejected outcome subscriptions and three socket closures near those rejections. Investigate the selector and retry behavior separately.

On a controlled grouped BTC feed the optimized branch used 58.9% of one logical core before the guard and 58.4% after it. Full precision was similar on main and the branch. Main applied fewer grouped changes. Replaying recorded grouped updates with the existing animation setting off halved browser CPU. Shortening the 500 ms row flash to 120 ms in a temporary style reduced CPU about 26%. Review shorter flashes and eliminating bar transitions as a separate visual change. The market update cadence and production styles are unchanged.

All 38 gates passed, including 12,212 tests and 63,818 assertions. Three runs of the focused market browser suite passed 21/21 cases. Smoke tests passed 49/49 with local market fixtures.
