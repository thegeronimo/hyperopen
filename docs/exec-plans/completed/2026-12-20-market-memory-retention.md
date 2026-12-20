# Bound market histories and reclaim expired candle responses

## Purpose and scope

This direct maintainer request follows the [earlier comparison](../completed/2026-12-19-market-freshness.md). It calls for fixes and regressions after a 90-minute live comparison showed rising development heap on main and the performance branch. Repeat the benchmarks and compare main and the branch for 90 minutes in both development and optimized builds. Preserve public data shapes, order, replay, diagnostics, freshness, precision and request coalescing. Keep the existing chart history accessible. No exchange policy changes, merge or remote sync.

## Progress

- [x] Reproduce the failure using compiled helpers and paired Chromium sessions.
- [x] Demonstrate red regressions for storage, rolling results and cache lifetime.
- [x] Implement bounded retention and verify behavioral compatibility.
- [x] Run repository gates, Playwright, deterministic memory and latency benchmarks.
- [x] Repeat the live soak on four builds and inspect post-collection memory.
- [x] Release the detached selector render roots exposed by the switch phase. Cover repeated open, close, search and selection with a browser regression.
- [x] Rebuild, repeat benchmarks and validate the final branch against main.

## Surprises & Discoveries

A view over a vector hides older entries without releasing them. After 50,000 writes, histories exposing 4,000, 2,000 or 50 entries still referenced all 50,000. In Chromium, preserving just the visible entries reduced a development session from 197.9 to 92.8 MiB after 3,000 bid updates. The optimized timing windows also held earlier samples. Unique historical candle windows kept expired responses because the next lookup used a new key.

The seven initial regression cases reproduced 14 assertion failures with zero errors on the unchanged code. The trade-derived candle test starts with an existing candle because a missing series is intentionally left alone. An offline four-browser rehearsal exercised the same UI controls and subscription changes as the live run.

The first four-way run exposed additional retention on both builds during market changes. In an offline optimized browser, opening and dismissing the full selector 12 times grew JavaScript heap from 22.6 MiB to 271.4 MiB. With filtering before each selection, both native DOM events and Playwright clicks retained detached lists. Heap snapshots led to a registered asset-selector-list-body-host. Replicant removes the ancestor on close, without necessarily calling a descendant lifecycle hook. Each independently rendered list needs cleanup even if an ancestor is removed. Keep the same selector behavior, styling, keyboard handling and network policy.

## Decision log

Use a fixed-size structure for high-volume event histories and release obsolete backing data for ordered samples, the diagnostic timeline and rolling candles. Exercise repeated wraps and immutable snapshots. Remove expired response payloads, including historical candle pages, while preserving simultaneous request sharing and normal reuse. Keep measurements separate from market processing. Main is df782f894 and the performance baseline is e83fdd77e.

## Validation

The initial seven tests failed 14 assertions on the unchanged source. They passed all 55 after the storage changes. The eighth regression caught a registered, disconnected selector list after the first close. It verifies release after both dismissal and selection. The UI cleanup observes child removal on the open list’s ancestor chain and shares disposal with normal unmount. The observer disconnects when the list closes. The implementation leaves the existing public interfaces, visible chart history, network policy and subscription logic intact.

### Reproduction

- Run `npm run setup:worktree`, `npx shadow-cljs --force-spawn compile app` and `npm run gates`. Build the optimized app with `npx shadow-cljs --force-spawn release app` in a separate copy so the development JS remains available.
- Run `npx playwright test tools/playwright/test/trade-regressions.spec.mjs --grep 'asset selector releases' --workers=1`, broaden to the asset selector suite, run `npx playwright test tools/playwright/test/market-updates.spec.mjs --workers=1 --repeat-each=3`, exercise connection diagnostics and both trading layouts, then run `npm run test:playwright:smoke -- --workers=2`.
- Against a local fixture, alternate BTC, ETH and GMX. Separately, open and dismiss the full desktop list 12 times without filtering. Compare nodes, listeners, detached roots and JavaScript heap after two garbage collections. In a different run, feed 3,000 bids at 8 Hz with matching context and trade frames and sample every 250 bids. Test 50,003 writes to the recorder and timing histories. Issue 100 pairs of historical candle queries, each pair five seconds apart in simulated time.
- For live sessions, use isolated logged-out Chromium processes on the same host with a 1440 × 900 viewport and public data only. Record wire traffic, visible bids, active subscriptions and CPU. Sample after two explicit garbage collections at 0, 1 and 5 minutes and every five minutes thereafter. These points measure JavaScript heap in use and exclude native, GPU and overall browser memory. Development builds also expose projection counters and per-stream status. Compare BTC full and grouped for 20 minutes each, ETH and GMX grouped for 15 minutes each, then 10 minutes of switches and 10 minutes of interruptions.

### First comparison and follow-up

The first four-way 90-minute run included the bounded histories and cache changes. Main finished at 873.8 MiB versus 135.4 MiB in development and 47.6 versus 45.8 MiB optimized. The performance branch reported zero overwrites versus 139. The selector retained removed nodes across all four clients. The source, chronology and workload differ from the earlier two-client run, which used minimum sampled heap without explicit collections.

Each browser made seven unplanned reconnects after invalid outcome subscriptions. All REST book reads were for outcome symbols. The four browsers together sent 2,068 WebSocket messages in a rolling minute including 1,464 asset contexts and 504 best bid and offer subscriptions or unsubscriptions. Individual peaks were 512 on main and 522 on the branch. Shared traffic exceeded the [published per-IP WebSocket allowance](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/rate-limits-and-user-limits) in that window. A rough REST base-weight estimate across browsers also exceeded the published allowance. No explicit rate-limit response appeared. This is a shared selector risk, and client-side counts are not server enforcement measurements.

The final comparison retains independent live WebSocket streams and individual candle and book requests. The harness shares matching public catalogue reads within 34 seconds, spaces actual market changes 75 seconds apart with two grouping changes between them, and stops on explicit rate limiting. It keeps 24 UI selections in ten minutes while reducing shared-IP bursts. The two live runs are individual main-versus-branch comparisons. Their different switch schedules and market activity prevent attributing the entire difference between runs to the selector fix.

## Outcomes & Retrospective

### Final candidate

Both builds compiled without warnings. All 38 gates passed, with 12,202 tests and 63,754 assertions in total. All seven selector cases, 15 repeated market cases, three targeted checks and 49 smoke tests passed. One Strategies navigation timed out during a prior smoke run and passed alone and in a full rerun with the original timeout. The first gate runs found a documentation issue, an intermittent property-test timeout and a test expecting the old selector memory keys. After correcting the documentation and extending the exact key and cleanup tests, all gates passed with unchanged timeouts. The WebSocket suite ran 752 tests and the application suite ran 11,114.

| Controlled measurement | Main | Performance branch |
| --- | ---: | ---: |
| Last 1,500 of 3,000 bids, development heap change | +49.89 MiB | +0.48 MiB |
| Optimized heap at 3,000 bids | 34.31 MiB | 34.31 MiB |
| Optimized best bid text, median | 52.9 ms | 46.9 ms |
| Optimized best bid text, p95 | 70.1 ms | 57.3 ms |
| Optimized best bid text, p99 | 83.1 ms | 77.9 ms |
| Socket to book state, p95 | 38.4 ms | 21.6 ms |
| Trade to candle, p95 | 531.4 ms | 48.3 ms |
| Applied bids with frames held | 0 of 60 | 60 of 60 |
| Pending updates replaced with frames held | 59 | 0 |

The final six optimized trials recorded 600 out of 600 bid changes on each build. Before selector cleanup the comparable result was 28.8 vs 20.9 ms p95. Those earlier numbers include a paired rerun after one intermediate DOM update failed to appear on the branch. The initial sample had 600 vs 599 readings and p95 of 32.2 vs 21.3 ms. Absolute times varied on both builds. The branch stayed faster at p95. The 72-second replay used 53.7% versus 54.9% of one core at full precision. Grouped CPU was 25.2% versus 58.3% with zero versus 144 visible bid changes.

The simulated candle cache kept the last 330 rows instead of 33,000 with the same 100 fetches. Expired results are removed on the next lookup of their key or during subsequent writes. Generation markers survive when needed to guard against late responses.

### Second 90-minute comparison

All four Chromium sessions ran the full interval starting at 19:41 UTC on December 20, with 0 sampling gaps. Twenty forced-collection measurements per session showed bounded history storage on the branch. The flight recorder held 4,000 events after 140,522 writes. Main retained 98,942 while presenting only 4,000.

| Build | Minute 5 | Minute 90 | Rapid switches matched | Peak outgoing WebSocket messages/min |
| --- | ---: | ---: | ---: | ---: |
| Development main | 96.9 MiB | 715.7 MiB | 22 / 24 | 211 |
| Development branch | 88.2 MiB | 128.5 MiB | 24 / 24 | 218 |
| Optimized main | 31.2 MiB | 43.4 MiB | 22 / 24 | 212 |
| Optimized branch | 31.4 MiB | 40.0 MiB | 22 / 24 | 218 |

Steady queue wait p95 was 8 vs 1 ms. Processing p95 was 3 vs 2 ms. Across all 90 minutes the development builds replaced 146 vs 0 pending projections. After six seconds to settle each switch, BTC and ETH produced 181 vs 0 delayed-book episodes. These measure stream status, not visible banners. Both development builds continued reporting aggregate market health as rejected after unrelated outcome subscriptions failed.

The strict selection check failed. Three browsers missed grouped GMX at minute 55. Two more GMX actions missed the requested precision in three browsers during the switching phase. Whole-run memory totals include those samples, so the workloads differ. The grouped GMX freshness comparison excludes the mismatched interval. A separate 15-minute run verified the 0.01 menu label and three-significant-figure subscription before the clock started. GMX recorded 50 vs 38 book delays with p95 ages of 17.80 vs 11.42 seconds.

The final 90-minute run peaked at 859 outbound WebSocket messages per rolling minute across the four browsers. The harness shared 216 identical catalogue reads and forwarded about 380 of 596 info requests. The estimated peak was 464 REST weight before candle row surcharges, assuming weight 2 per book and 20 for other observed requests. No 429 or explicit WebSocket rate-limit response was observed. The initial unshared run shows the potential exposure for users with multiple tabs.

### Price correctness blocks merging

On the development branch, BTC at three significant figures displayed 46,877 in 132 of 238 settled UI samples. At 37 of 66 matching exchange timestamps, the published best bid was 46,877 while the grouped snapshot showed 46,800. The other 29 pairs agreed on 46,900. Both main sessions and the live optimized branch showed zero out-of-increment bids during that phase. The first run also showed none. The second development run repeated the problem with 46,590 in recovery. This makes the book delay count insufficient to judge correctness.

The existing branch enables fast data for grouped books. Its incremental handler checks socket, generation and exchange time but accepts price levels without verifying grouping. A regular snapshot updates the visible book separately from the base used by the next delta. The live recording includes snapshot prices and incremental timestamps, but no incremental prices. A separate single-socket BTC probe observed 125 grouped deltas without a misaligned upsert. This does not establish whether upstream data, local decoding or transition ordering caused the first discrepancy.

A separate offline replay on both optimized builds started with an aligned 46,800 bid. Injecting an incompatible 46,877 update on the branch’s grouped fast feed published it. A correct l2Book snapshot briefly restored 46,800. A valid 46,700 second-level change then brought the 46,877 best bid back. A new fast snapshot restored the base. Main stayed at 46,800 throughout because it does not use that feed for grouped books. This synthetic test demonstrates a failure mode in optimized code without establishing the exact origin of the live anomaly.

Before merging, validate grouped snapshot and incremental prices, invalidate a mismatched incremental base and require a clean snapshot before applying position-based removals again. Preserve per-stream error reporting, limit retries and rerun the transition and reconnection cases. This changes order book acceptance semantics and is outside the memory fix.

### Selector QA and remaining risks

The optimized 12-dismissal fixture now ends at 24.4 MiB, 1,467 nodes, 381 listeners and zero detached lists, down from 271.4 MiB, 314,655 nodes, 23,385 listeners and 12 lists. Repeated filtered selections also stop accumulating lists. On mobile, clicking Close kept one last list on both builds without per-cycle growth. Escape returned the counters to baseline. The precise owner of the last tree is unconfirmed.

| Non-regression check | 375 px | 768 px | 1280 px | 1440 px |
| --- | --- | --- | --- | --- |
| Selector appearance | PASS | PASS | PASS | PASS |
| Native controls | PASS | PASS | PASS | PASS |
| Styling | PASS | PASS | PASS | PASS |
| Interaction | PASS | PASS | PASS | PASS |
| Layout | PASS | PASS | PASS | PASS |
| Jank and responsiveness | FAIL | FAIL | FAIL | FAIL |

All four widths opened, closed, searched and selected ETH. Both builds had long main-thread tasks when opening the large selector fixture. Branch median readiness was 378–560 ms across widths. Existing overlaps in narrow market columns at 375 px and header navigation at 768 px also remain. The separate build copies differed in footer build-ID visibility. Scope the next investigation to selector rendering, GMX precision options, outcome request failures, excessive subscriptions, retries and inactive rejections affecting active-market health. No request throttling or UI redesign is included in this change.

### Changed source and test files

- `src/hyperopen/api/info_client/flow.cljs`
- `src/hyperopen/telemetry.cljs`
- `src/hyperopen/views/asset_selector/detachment.cljs`
- `src/hyperopen/views/asset_selector/runtime.cljs`
- `src/hyperopen/websocket/candles.cljs`
- `src/hyperopen/websocket/flight_recorder.cljs`
- `src/hyperopen/websocket/health_projection.cljs`
- `src/hyperopen/websocket/market_projection_runtime.cljs`
- `src/hyperopen/websocket/trades_policy.cljs`
- `test/hyperopen/api/info_client_cache_test.cljs`
- `test/hyperopen/telemetry_test.cljs`
- `test/hyperopen/views/asset_selector/runtime_test.cljs`
- `test/hyperopen/websocket/application/flight_recorder_test.cljs`
- `test/hyperopen/websocket/candles_test.cljs`
- `test/hyperopen/websocket/health_projection_test.cljs`
- `test/hyperopen/websocket/market_projection_runtime_test.cljs`
- `test/hyperopen/websocket/trades_policy_test.cljs`
- `tools/playwright/test/trade-regressions.spec.mjs`
