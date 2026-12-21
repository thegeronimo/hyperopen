# Order book animation cost and market selector errors

## Purpose and scope

This direct maintainer request follows the [timestamp guard](2026-12-20-order-book-seed-timestamp.md) on `fix/market-update-latency`. Shorten the changed-level flashes to 120 ms, evaluate the cost of the 200 ms depth transitions and investigate market selector failures and rate limits before a merge decision. The comparison uses local main `df782f894` and performance commit `44d4af3ee`. No merge, push or selector behavior change was requested.

## Progress

- [x] Commit the guard, ETH and browser regressions and prior plan as `44d4af3ee`.
- [x] Verify the regression fails for 500 ms, then check 120 ms on both sides and both alternating variants plus reduced motion.
- [x] Compare grouped BTC and ETH motion and replay captured BTC frames with and without depth transitions.
- [x] Reproduce the stale outcome with public reads across settlement and replay identical selector actions against main and the branch.
- [x] Check browser timing, UI behavior and repository gates.

## Surprises & Discoveries

The selector [synchronizes subscriptions](../../../src/hyperopen/asset_selector/actions.cljs#L243) from the loaded list before optionally requesting a fresh list. A full list under five minutes old can contain a price contract that has just settled. On December 21 UTC, outcome #808290 was listed and returned a book at 03:43. After its 03:45 settlement time it disappeared from the list and returned HTTP 500. The 04:00 control #808050 stayed valid. Separate public connections accepted the control. The first rejected the stale asset context and remained open for the five-second observation. The second disconnected 196 ms after the stale best-bid/offer subscription. The peer supplied no reason. This is consistent with the previous switching captures.

A local replay placed those contracts high in the list. It simulated the observed book failure and context rejection while leaving the connection open. Opening twice on either build sent ten failed reads, six after closing. The info client retried four times per open. Replacing only the stale list with the current set eliminated all requests for that contract. Six ordinary open and close cycles without outcome rows generated 416 outbound messages including startup per build. Each build sent the four initial BTC subscriptions twice. The socket-open path sends both desired subscriptions and queued intents.

## Decision Log

- Shorten only the two CSS animation durations. Preserve easing, colors, reduced-motion handling and the existing animation preference. Keep market application and feed cadence unchanged.
- Evaluate bar removal in temporary CSS. Retain the existing production behavior for this change. With transitions off, the bars jump directly to the new size. This saves additional CPU and merits a separate visual decision. The current view tests explicitly cover animated transforms.
- Address stale outcome eligibility on both selector feeds before merge. Revalidate only affected outcome metadata once when necessary. Expiration of a price contract differs from the scheduled start of an event. Stop retries when the requesting row is no longer active, accounting for shared requests. Deduplicate queued and desired subscription messages without losing non-subscription payloads. Test each fix separately.
- The earlier two-client switching capture peaked at 510 estimated REST weight with shared metadata and about 830 without sharing. Three similar independent clients could exceed the [documented per-IP REST weight of 1,200 per minute](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/rate-limits-and-user-limits). The earlier overlap with browser smoke hit 429s. Keep bulk tests on fixtures and reserve live checks for isolated, bounded reads.

## Validation and acceptance

The new Playwright test failed on both original 500 ms durations, then passed after the CSS change. Run `npm run setup:worktree`, `npm run css:build`, `npm run gates`, and `npx shadow-cljs --force-spawn release app`. Run the focused market specification with one worker and three repetitions, the desktop trade geometry test and `npm run test:playwright:smoke -- --workers=2` with fixture-backed market responses. Replay the captured ETH sequence in compressed and plain form and test BTC switching on both development and optimized builds.

For motion measurements, use two independent optimized Chromium processes at 1440 × 900. Deliver the same frames to both and reverse assignments. Change seven quantities twice per second for 18 seconds after warmup on each of BTC and ETH. Repeat with two recorded grouped BTC traces of about 30 seconds each, using their original cadence. Report CPU as a percentage of one logical core. For latency, rotate isolated runs of main, the 500 ms commit, the 120 ms build and that build without bar transitions. Send 110 compressed BTC updates 100 ms apart and measure time from browser receipt to the matching best bid after discarding ten warmup changes. These short runs do not establish long-session behavior.

## Outcomes & Retrospective

All 38 gates passed with 12,212 tests and 63,818 assertions. The repeated market suite passed 24/24. Both builds passed the captured ETH sequence with 240 comparisons overall and the BTC replay with 216 checkpoints per build. No changes in subscription traffic were required for the new duration.

The controlled BTC and ETH pairs used 52.35% of one core at 500 ms and 37.00% at 120 ms. Recorded BTC playback fell from 51.05% to 35.90%, about 30% lower. In separate recorded pairs at 120 ms, disabling depth transitions took 35.00% down to 28.75%, about 18% lower. All paired trials ended with the expected ladders. Timing and system load vary between runs.

The optimized best-bid time at p95 was 31.8 ms on main, 50.6 ms with the 500 ms guard commit, 23.9 ms with the new duration and 23.8 ms with bar transitions temporarily disabled. A single slow trial skewed the 500 ms result. Three of its four trials were near the candidate. Treat the CPU change as the most reliable effect of the CSS.

The seven-tab desktop geometry test passed. Smoke initially missed a portfolio optimizer banner under load. The isolated case and a second full 49/49 run passed on local market fixtures. The initial optimized check passed for visual presentation, native controls, styling, interaction, layout and long tasks at 375, 768, 1280 and 1440. The development build passed all except the desktop long-task checks. Reading the entire debug snapshot took about 100–126 ms alone. After switching the probe to observe rendered classes, desktop development still showed some tasks of 51–68 ms. The previous development build also showed long tasks at 1440.

In each of three development trials, main applied zero of the 60 updates during the frame stall and overwrote 59 queued entries. Both performance builds applied all 60 without overwrites. Pooled p95 time to state was 34.8 ms on main and 22.5 ms with the 120 ms flash. Best-bid text in development was slower, 55.2 ms on main, 75.0 ms on the guard commit and 75.3 ms with shorter flashes. Investigate development rendering independently of the CSS.

A separate repeat at 1440 px did not reproduce the long tasks in development with either flash duration, without depth transitions or with motion off. Of 316 non-idle JavaScript profile samples excluding program overhead, 238 included the app render function and 144 included Replicant rendering. The samples overlap. This makes rendering a useful target for follow-up, without pinpointing the intermittent stalls.

The longer, five-phase optimized 1440 px check saw 26 long tasks of 50–69 ms across motion settings, including six with motion disabled. Count the 1440 px optimized long-task check as failed overall despite its initial pass. The extra work appears intermittently and is not unique to the new CSS.

Four fresh optimized sessions with the CPU profiler disabled replayed 24 changes each on main, the prior commit and the candidate twice. No long tasks or long animation frames recurred. Capture a slow session before attributing the spikes to a specific rendering stage. The earlier failures remain recorded.
