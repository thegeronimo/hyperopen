# Port the market update fixes to current main

## Purpose

Port the market data fixes from `e7c81a8f8` onto the latest main, resolve conflicts, and compare performance with an unmodified build of that same base. The GitHub main ref, local main and the new branch's base all matched `df782f894` at the start. Work took place on `fix/market-update-latency` in a new worktree. The prior detached worktree and the main checkout were left alone.

## Context References

Direct maintainer request on 2026-12-19. See [the original investigation](2026-12-19-market-update-delays.md) for the earlier diagnosis and measurements on `3e71ffcfc`. The results below use the newer base.

## Progress

- [x] Verify the base and create an independent worktree.
- [x] Resolve the four conflicts, retain newer trading behavior and reproduce the four browser failures on the base.
- [x] Record the live and paused-frame comparisons and check network traffic.
- [x] Complete the optimized replays and full validation.

## Decision Log

Keep the existing five-second warning threshold. A grouped book now requests matching incremental depth alongside the existing snapshot subscription. Preserve the receipt time and subscription identity across decoding. Check the socket, seed generation, grouping and timestamp before publishing a fast update. Credit successfully applied fast updates when evaluating book health, while keeping the raw snapshot count separate.

Queue projections with a microtask so a withheld animation callback cannot delay a state change. Shorten the trade buffer to 16 ms. Keep the current connection watchdog, startup metadata requests and subscription recovery policy unchanged. No periodic REST fallback was added.

## Surprises & Discoveries

The conflicts affected `active_asset_ctx.cljs`, `orderbook.cljs`, `orderbook_l2_test.cljs` and `orderbook_test.cljs`. Main had already removed the obsolete comment in the active asset context. Keep its implementation and the newer book formatting, level highlighting and outcome handling. The current lint rules also required removing explanatory test comments carried over by the port.

The first application test run exposed one more dependency on the previous scheduler. The spot buy affordability property captured an animation callback to simulate a book tick. It now captures and invokes the microtask and retains all price, commitment and affordability assertions.

## Validation

Build independent copies of the base and staged application with `npm run setup:worktree`, `npm run build-id:refresh`, `npm run css:build` and `npx shadow-cljs --force-spawn compile app` or `npx shadow-cljs --force-spawn release app`. Serve each build using `PLAYWRIGHT_WEB_PORT=<port> node tools/playwright/static_server.mjs`. Point Playwright at that server with `PLAYWRIGHT_BASE_URL` and `PLAYWRIGHT_REUSE_EXISTING_SERVER=true`. Use fresh 1440 × 900 Chromium contexts for measurements.

Run `npx playwright test tools/playwright/test/market-updates.spec.mjs --workers=1` on the base, then repeat on the port with `--repeat-each=3`. Check the trade desktop and mobile roots and footer diagnostics with `npx playwright test tools/playwright/test/connection-diagnostics.spec.mjs tools/playwright/test/routes.smoke.spec.mjs --workers=1 --grep 'trade (desktop|mobile) root renders|footer connection diagnostics'`. Run `npm run gates` for the full checks, application tests and WebSocket suite.

## Outcomes & Retrospective

### Live BTC

Observe the visible development trade page after startup. For the grouped case, switch to three significant figures before measuring. Count changes to the store's exchange timestamp and transitions into delayed market health. Clip each series to its specified window. Use the nearest rank for percentiles. Live windows used different traffic, so the counts describe these recordings only.

| Measurement | Main, full precision | Port, full precision | Main, 3 figures | Port, 3 figures |
| --- | ---: | ---: | ---: | ---: |
| Window | 300 s | 300 s | 100 s | 100 s |
| Delayed episodes | 17 | 0 | 6 | 0 |
| Approximate time marked delayed | 214.7 s | 0 s | 69 s | 0 s |
| Book timestamp changes | 546 | 555 | 6 | 186 |
| Median gap | 541 ms | 538 ms | 18,244 ms | 538 ms |
| Longest gap | 1,167 ms | 1,067 ms | 18,508 ms | 778 ms |
| Sampled book age p95 | 886 ms | 854 ms | 17,860 ms | 861 ms |
| Projection flushes | 854 | 865 | 104 | 289 |
| Queue wait p95 | 8 ms | 1 ms | 9 ms | 1 ms |
| Flush duration p95 | 2 ms | 2 ms | 2 ms | 2 ms |
| Outbound WebSocket messages including startup | 8 | 8 | 11 | 12 |

Only the snapshot feed triggered the baseline warnings. The full-precision book kept advancing despite those warnings. The grouped book actually stalled between snapshots on main. At health observations after the first book change, age is the local observation time minus the applied exchange timestamp. This depends on clock synchronization and can miss short spikes. No book timestamps moved backwards. Each capture used one socket, 17 public info requests, zero REST book requests and zero observed HTTP 429 responses. The grouping switch added one subscription message. Other users and applications sharing the IP can still use the same budget.

### Controlled replay

Replay 120 snapshots at 100 ms intervals with 20 levels per side. Hold animation callbacks for the last 60 snapshots, then release them. On main no book changes reached the store during the hold and 59 pending entries were replaced. The port applied all 60 during the hold with zero replacements. Before the hold, p95 socket-to-store time fell from 34.2 to 20.7 ms. With a trade every sixth snapshot, p95 time to candle state fell from 529.8 to 44.0 ms over 20 trades per build. The multi-second queue delay was reproducible during the controlled pause. Ordinary foreground queue wait was much shorter.

In an additional check of the newer outcome feed, deliver 100 changing best bids to the real handler using the default scheduler. Both builds respected the 250 ms batching interval within timer and frame variation and converged to the last bid of 0.399.

### Optimized build

Send a seed followed by 110 compressed BTC changes at 100 ms intervals. Exclude the first ten updates. Measure socket receipt to the matching best bid text mutation. Use the same public metadata fixture and mocked WebSocket in every run. This measures frontend work and excludes network transit, physical display latency and order execution.

| WebSocket to best bid text | Main | Port |
| --- | ---: | ---: |
| First three pairs, main first, p95 | 31.0 ms | 51.1 ms |
| Next three pairs, port first, p95 | 59.9 ms | 26.2 ms |
| All six runs per build, median | 28.8 ms | 23.0 ms |
| All six runs per build, p95 | 57.4 ms | 49.7 ms |
| Two separate CPU-profiled trials per build, p95 | 27.7 ms | 19.2 ms |

The six unprofiled per-trial p95 values were 30.7, 30.6, 31.2, 69.3, 35.4 and 35.4 ms for main and 22.3, 51.5, 51.8, 26.7, 26.2 and 25.8 ms for the port. Both builds had slow trials. The first series overlapped live collection. The reverse series ran after collection and compilation stopped. Across all 600 measured changes per build, the port had a lower median and p95. The spread makes the size of that improvement uncertain. CPU-profiling results are separate because instrumentation can affect timing. The clearest changes are still the update rate for grouped books and the behavior under paused animation frames.

### Validation results

The base failed all four new browser cases. The port passed all 12 runs of the same four cases, plus the three targeted smoke cases. The corruption and silence case confirms a genuine delay remains visible. A static review found no merge blockers. The desktop and mobile checks exercised the trade route. No application layout, controls or visual styles changed.

The final `npm run gates` passed 38 of 38 checks, including all `npm run check` steps, `npm test` (11,104 tests and 59,610 assertions), and `npm run test:websocket` (743 tests and 3,680 assertions). Five compiler warnings came from unchanged portfolio and trading chart tests. Both application builds compiled without warnings. All benchmark browser processes exited and the four temporary servers were stopped.

The local comparison, raw captures and replay scripts are under `tmp/market-bench/` in the new worktree. The interactive report is `market-timing.html`. The local files are ignored by Git. The tables above preserve the results independently of those artifacts.

### Files in the port

| Directory | Files |
| --- | --- |
| `src/hyperopen/websocket/` | `market_projection_runtime.cljs`, `trades.cljs`, `orderbook.cljs`, `orderbook_l2.cljs`, `health.cljs` |
| `src/hyperopen/websocket/application/` | `runtime.cljs`, `runtime/subscriptions.cljs`, `runtime_reducer.cljs` |
| `src/hyperopen/websocket/domain/` | `model.cljs` |
| `test/hyperopen/websocket/` | `active_asset_ctx_test.cljs`, `market_projection_runtime_test.cljs`, `orderbook_test.cljs`, `orderbook_l2_test.cljs`, `orderbook_level_changes_test.cljs`, `trades_test.cljs`, `application/runtime_reducer_subscription_rejected_test.cljs` |
| `test/hyperopen/trading/` | `order_form_context_sync_regression_properties_test.cljs` |
| `tools/playwright/test/` | `market-updates.spec.mjs` |
| `docs/exec-plans/completed/` | `2026-12-19-market-update-delays.md`, `2026-12-19-market-latency-port.md` |
