# Measure and correct market update delays

This is the original investigation on `3e71ffcfc`. See [the port to main](2026-12-19-market-latency-port.md) for the current benchmark results and validation.

## Purpose / Big Picture

A trader reported three to four delays per minute, each lasting 5–15 seconds. The direct maintainer request on 2026-12-19 was to reproduce the issue and improve actual performance. The trader reported p95 queue wait changing from 3,905 to 1 ms, p95 processing from 13 to 9 ms and pending replacements from 67 to zero. Those figures came without a recording or workload. This plan measures the BTC book in the foreground, tests the effect of withholding animation frames, and checks the time to a visible price change on an optimized build.

## Context and Orientation

The starting revision is `3e71ffcfc`. The detached checkout contained unrelated local Vol Range differences and failed to compile before this investigation. Vol Range was already present on main at the time of the port. Use a temporary detached worktree of the same revision plus only the files in this plan to compare builds. Leave unrelated work intact.

`src/hyperopen/websocket/orderbook.cljs` merges two sources for a full-precision book. The `l2Book` channel sends occasional complete snapshots. A faster `l2` channel sends a seed followed by incremental changes. Their removals refer to positions in the previous fast book, so every valid change must be applied in order. On the starting revision, aggregated books used only the snapshot channel. The displayed book, the WebSocket transport and the two individual feeds can have different ages.

The maintainer supplied a second capture during the investigation and asked about recovery and rate limits. That capture showed an idle incremental feed, fresh trades and a book 13.229 seconds old. Check the effect of grouping separately and verify any alternative against the exchange before changing request frequency.

`src/hyperopen/websocket/market_projection_runtime.cljs` queues accepted book and asset changes before writing application state. The queue keeps the last update per key. A flush drains all pending keys in deterministic order. `HYPEROPEN_DEBUG.snapshot().websocket["market-projection-telemetry"]` exposes counts and 50-flush rolling percentiles. The wait measurement begins when the first change schedules the flush. It excludes network transit, decompression and painting. A long wait only enters the sample when the callback runs. The processing measurement covers applying the queued changes. A separate path in `src/hyperopen/websocket/trades.cljs` batches trades to update the current chart candle.

## Progress

- [x] 2026-12-19 18:57 UTC. Recorded the direct request, inspected the queue, the two book channels, the freshness rules and the trade buffer.
- [x] 2026-12-19 19:05 UTC. Completed the live foreground baseline, controlled replay and optimized browser baseline.
- [x] 2026-12-19 19:05 UTC. Reproduced both the stalled queue and the misleading market status in deterministic Playwright tests on the original code.
- [x] 2026-12-19 19:18 UTC. Implemented the microtask, 16 ms trade buffer, fast book health event and timestamp checks. Both browser regressions passed on three consecutive runs. The shared worktree passed the WebSocket tests.
- [x] 2026-12-19 19:23 UTC. Reproduced genuinely stale grouped books. Confirmed the exchange supports grouped incremental depth and added a failing browser regression for the missing subscription.
- [x] 2026-12-19 19:29 UTC. Verified matching group subscriptions, decoded prices and sizes, and the request load in a live comparison.
- [x] 2026-12-19 19:33 UTC. Verified the scheduler, trade buffer and book freshness changes in live runs and optimized replays.
- [x] 2026-12-19 19:35 UTC. Checked the boundary between an old subscription and the next seed in rapid grouping switches.
- [x] 2026-12-19 19:38 UTC. Prevented a packet received before a precision change from leaving the next subscription's raw status idle. The shared checkout passed 617 WebSocket tests.
- [x] 2026-12-19 19:40 UTC. Completed review, the final live comparison, repository gates, focused browser tests and smoke checks with a control build.

## Surprises & Discoveries

During 95 seconds of public BTC WebSocket traffic the median gap between fast frames was 549 ms, with 173 messages. The six full snapshots had gaps of 14.1–18.6 seconds. The existing 5-second threshold for the snapshot channel explains the repeated warning. The fast channel's receipt by itself says nothing about whether its compressed payload was successfully applied.

The five-minute foreground baseline used Chromium at 1440 × 900 with normal CPU speed, an empty profile and a local development build on `/trade`. A store observer collected changes to the BTC book timestamp and health transitions. The 555 gaps between book changes had median 539 ms, p95 659 ms and maximum 2,124 ms. Transport stayed live. Of 321 health observations, 226 were delayed, all due to the snapshot stream. There were 16 complete episodes lasting 12,639–13,656 ms and one still open at the end. The 871 projection flushes had median/p95/max wait of 4/8/25 ms and processing of 1/2/5 ms. Peak pending depth was two, with four same-key replacements.

With animation frames withheld for about six seconds the browser still received 60 snapshots. Zero reached application state during the pause and 59 replaced a pending update. The next flush recorded 6,103 ms of queue wait. This is a controlled scheduling failure. The baseline foreground run did not show spontaneous multi-second queue waits.

After the scheduler and freshness changes, selecting BTC at three significant figures still reproduced actual book stalls. During a 100-second run the app unsubscribed from `l2` and received occasional `l2Book` snapshots. Five book gaps had a median of 18,265 ms and a maximum of 18,471 ms. There were six warnings, including one open at the end. One delayed sample had book receipt age 12,524 ms and trade receipt age 109 ms. Queue wait p95 was 1 ms.

The previous code assumed that grouping was unavailable on the fast feed. The [exchange subscription reference](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/websocket/subscriptions) documents a different field name for each feed and two forms of incremental update. A public WebSocket probe compared all bid and ask price and size pairs reconstructed from incremental updates with full snapshots at identical exchange timestamps. All 17 pairs matched, including the initial seeds. These were BTC with 2, 3 and 5 significant figures and ETH with 4. For BTC at 3, the median interval across 193 fast messages was 541 ms. The seven snapshots had a median interval of 18,266 ms.

Rapid switching showed two more timing hazards. The old last change and the new seed sometimes shared an exchange timestamp. An old change could finish decompressing after the new seed and overwrite its prices. Also, the seed itself carries no precision. Subscription acknowledgements and book updates can reach separate handlers in different orders. A replay made both failures visible as an incorrect bid of 50,101 instead of 50,000. Associate the last acknowledged grouping on that socket with the incoming book envelope before the router separates topics. Invalidate pending changes on every accepted seed as well as on subscription changes.

One follow-up run recorded a raw `l2` status of idle even as its count reached 210 and the applied book kept changing. A reducer replay showed that recording a queued packet received before subscription as the first packet caused all later status checks to fail the start-time comparison. Ignore such receipts for order book diagnostics. A raw status alone is insufficient to establish the age of displayed prices.

## Decision Log

Use `{type: "l2", c: "BTC", s: 3}` with `{type: "l2Book", coin: "BTC", nSigFigs: 3}` for the three-figure book. Match the grouping in both channels and in the applied event. Keep a single active pair on the existing socket. Preserve the snapshot-only fallback where raw DEFLATE is unavailable. Accept both `c` compressed and `u` plain changes in arrival order. Discard a pending decode if its subscription was replaced.

The [exchange limits](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/rate-limits-and-user-limits) give a shared 1,200 REST weight units per IP per minute, two per book request. One tab continuously requesting every two seconds would use up to 60 units per minute before other REST traffic. Ten such tabs on one IP would spend half the budget. An additional active incremental subscription uses one subscription slot and a subscribe message. Incoming feed changes consume none of the outbound message allowance. Replacing a grouped subscription does not require reconnecting. Leave any exceptional recovery subject to observed outages and a shared request budget.

Keep the transport watchdog, existing 16 ms ingress window, connection inactivity limits and 5-second book threshold. A reconnect would disrupt a live connection. A 2.5-second REST fallback based on the snapshot channel would repeatedly fetch during normal snapshot gaps. The incremental channel already supplies depth while the fallback is quiet. The measurements gave no evidence of a lost subscription or a connection that needed to be restarted. Keep the existing handling for rejection, other delayed streams and a book that stops receiving valid fast data and full snapshots.

Use a microtask for the pending state write. It runs after synchronous work in the same turn and requires no paint. Keep actual rendering scheduled on animation frames, so a suspended display can resume with the latest state. Preserve the injected scheduler and public telemetry fields. Reduce the independent 500 ms trade buffer to 16 ms and keep its ordering and one outstanding timer.

Credit successful fast book data only for the corresponding current subscription. Carry local receipt time across asynchronous decoding, keep raw message counts, and use provider timestamps for ordering the book. Keep older indexed changes needed by the fast sequence separate from publishing an older price over a newer snapshot.

The implementation lives under `src/hyperopen/websocket/`. The scheduler and trade buffer are in `market_projection_runtime.cljs` and `trades.cljs`. The comments in `active_asset_ctx.cljs` and `orderbook_l2.cljs` describe the updated timing assumptions. The `orderbook.cljs` handler keeps an independent timestamp for the incremental sides. It reports an applied book using the original socket and receipt metadata supplied by `application/runtime.cljs` and `application/runtime_reducer.cljs`. The `domain/model.cljs` subscription key reads the short coin field on the incremental channel so two different coins cannot share a key. The checks in `application/runtime/subscriptions.cljs` and `health.cljs` combine accepted fast data with full snapshot receipts when determining the displayed age. The raw snapshot count and timestamp remain available in runtime state.

## Plan of Work

The first milestone is to replay a full snapshot, fast seed and compressed delta on the real trade route. The next milestone is for the projection to advance without a paint, for fast book evidence to keep market status current and for actual silence to continue to produce a warning. Verify these with both the real handlers and the pure reducer. The final milestone compares the optimized ladder and development telemetry using the same input shapes before and after.

## Validation and Acceptance

Run commands at the repository root. For an isolated comparison, use `git worktree add --detach <empty-directory> 3e71ffcfc`, then copy the relevant test files for the failing baseline and the changed production files for the corrected build. Use the following commands there.

    npm run setup:worktree
    npm run build-id:refresh
    npm run css:build
    npx shadow-cljs --force-spawn compile app
    PLAYWRIGHT_WEB_PORT=18963 node tools/playwright/static_server.mjs

In another terminal use the same root and run the following commands.

    export PLAYWRIGHT_BASE_URL=http://127.0.0.1:18963
    export PLAYWRIGHT_REUSE_EXISTING_SERVER=true
    npx playwright test tools/playwright/test/market-updates.spec.mjs --workers=1
    npm run test:websocket
    npm run test:playwright:smoke
    npm run gates

The guarded Playwright spec mocks the exchange WebSocket. Before the fix it timed out with the seed timestamp still in the store while frames were withheld. In the second test the painted bid advanced to 50,101 while health showed a 7,997 ms old, delayed book. Require the updated timestamp while painting is paused, the new visible bid on resume, and live health from a successful fast update followed by delayed health on silence despite corrupt input.

The ClojureScript tests under `test/hyperopen/websocket/` cover the scheduler and its consumers in `market_projection_runtime_test.cljs`, `active_asset_ctx_test.cljs` and `orderbook_level_changes_test.cljs`, trade batching in `trades_test.cljs`, subscription changes in `orderbook_test.cljs` and delayed decompression in `orderbook_l2_test.cljs`. The reducer cases in `application/runtime_reducer_subscription_rejected_test.cljs` check the original receipt time, raw counts, wrong sockets and coins, unsubscribed and aggregated books, and eventual expiry. The initial failing suite on the starting revision had 16 assertion failures and zero errors.

For the grouped browser run, start a fresh Chromium profile and select three significant figures on BTC. Confirm the active subscriptions in the debug snapshot. Observe changes and health for 100 seconds. To reproduce the exchange comparison separately, subscribe to both feeds for the same grouping on one public socket. Capture the initial seed and apply each incoming change in order, removing indices before inserting or replacing levels by price. At each shared exchange timestamp compare numeric prices and sizes in all available levels on both sides. Ignore order counts since the incremental feed omits them.

For the development replay, send a different 20-level BTC snapshot every 100 ms for 60 frames, then another 60 with animation callbacks held. Send a trade with a unique price every sixth message. Record elapsed time from the socket message to the matching book or candle in the store, and observe the best bid cell with a MutationObserver. Restore the frame scheduler and let the latest value render. Use the nearest-rank 95th percentile throughout.

For the optimized replay, compile `npx shadow-cljs --force-spawn release app` separately and serve its public directory. Confirm the debug bridge is absent. Seed a 20-level book and deliver 110 compressed BTC updates 100 ms apart. Each removes bid index zero and inserts one higher bid. In the browser measure from the WebSocket message event to the matching price text under `[data-role="orderbook-bids-pane"]`. Exclude ten warm-up updates per run and pool three runs. This measures a DOM change before display scan-out. The baseline median/p95/max was 25.9/31.7/35.6 ms over 300 updates, with no long tasks.

## Artifacts and Recovery

Local measurements and harnesses are under `tmp/multi-agent/market-delays/` and browser inspection notes under `tmp/browser-inspection/market-delay/`. The measured results in this plan and the regression tests are durable. Use a fresh browser context on each run, close it on exit, stop the static servers and stop only the inspection sessions created here. No account, wallet, trading action, persistent data migration or external deployment is involved.

## Outcomes & Retrospective

The full-precision runs used different live traffic. Five minutes of BTC produced 17 warnings before and zero after. Book changes arrived at similar median intervals of 539 and 543 ms. The p95 interval varied from 659 to 692 ms. No timestamps moved backwards. Across 871 and 876 projection flushes, p95 wait fell from 8 to 1 ms, p95 processing stayed at 2 ms, and the number of queued replacements fell from four to zero. The original 3,905 ms p95 queue delay did not occur in a normal foreground run.

The six-second controlled pause went from zero of 60 updates applied to 60 of 60, with 59 and zero replacements respectively. In the development replay, p95 trade-to-candle state time fell from 528.6 to 49.3 ms across 20 trades. On the optimized build, p95 socket-to-bid-text time fell from 31.7 to 22.2 ms across 300 measured updates per version. After the rapid-switch correction, repeating the same replays yielded 46.6 ms for candles and 20.5 ms for the best bid. The next animation callback arrived at p95 34.3 ms originally and 22.9 ms in this repeat. None of the optimized replays recorded long tasks. These timings exclude network transit and order execution. The subsequent guard for pre-subscription diagnostic receipts was checked separately.

The grouped comparison started with the scheduling correction already applied. Adding the matching fast subscription raised the number of BTC book changes in 100 seconds from 6 to 196 and took warnings from 6 to zero. The median interval dropped from 18,265 to 537 ms and the longest gap from 18,471 to 826 ms. Before the grouped change, an observed book exchange timestamp was 12,802 ms old while trades had arrived 109 ms earlier. At health observations after the first recorded book change, the p95 age of the book from the exchange timestamp fell from 17,643 to 948 ms. This last comparison depends on clock synchronization and excludes time before the first recorded book change. Some older frames arrived together during startup.

Two separate fresh profile captures of the first minute, including a switch from full precision to three figures, used one socket each. There were 11 and 12 outbound messages respectively. Both made 17 public info requests, including 11 metadata and asset context requests, and no REST book requests. Estimated weight was 346 in each case using 20 for each standard query plus six additional units for 331 returned candles. Actual server accounting was unavailable. Multiple cold tabs can exhaust the shared allowance even without polling. Staggering startup or sharing public metadata would be a separate improvement.

The browser inspection recorded no console or HTTP failures in the focused capture. Performance checks passed. The changes affect the WebSocket runtime and leave views, controls, interactions, styles and layout unchanged, so visual, native control, interaction and layout checks were out of scope. Of 46 broader smoke cases, 40 passed initially and two passed in focused retries. The three remaining optimizer checks and a market strip selector check also failed on an unmodified build of the starting revision. The selector case was intermittent on that build.

The final 100-second grouped confirmation with both ordering guards recorded 197 changes, median gap 542 ms, maximum gap 804 ms and zero warnings. The active raw stream continued counting normally. Across health observations after a book change the p95 exchange age was 913 ms. This statistic misses short bursts. For example, one buffered frame during startup was 7,028 ms old on application, followed by newer frames. A busy or suspended browser, a network outage, or an unavailable incremental feed can still delay the book. The five-second warning threshold is unchanged. No REST recovery or periodic resubscription was added.

Final validation used `npm run setup:worktree` in both checkouts. The isolated `npm run gates` passed all 34 checks, including `npm run check`, `npm test` and `npm run test:websocket`. Two existing portfolio test compiler warnings were unrelated. In the shared checkout, `npm run test:websocket` passed 617 tests and 3,425 assertions. The four market Playwright cases passed all twelve runs with `--workers=1 --repeat-each=3`. The broader smoke comparison above ran during the investigation. Static review found no remaining blockers. Live probes, browser inspection and local servers were stopped. No remote changes were made.
