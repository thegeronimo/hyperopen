# Keep market freshness checks independent and reject stale recovery

## Purpose and scope

Correct the two warning defects identified during the [market latency port](2026-12-19-market-latency-port.md) follow-up. Preserve the fast feed, price grouping, queue scheduling and network policy. Leave the original worktree alone.

## Progress

- [x] Reproduce both failures with the compiled reducer and a controlled Chromium feed.
- [x] Correct observation counting and book age. Retain the existing subscription, socket, precision and seed checks.
- [x] Cover both sides of the periodic check, delayed backlog, first receipt, clock differences and genuine silence.
- [x] Compare development and optimized builds against the same main revision. Verify the live sessions, controlled interruptions and repository gates.

## Decision log

A raw WebSocket message updates the transport receipt and schedules decoding. The decoded message supplies the health observation. Successfully applying a fast book update advances only the matching book. An ignored application leaves the counters alone. A trade stream that just crossed its timeout therefore has one pending check and can be confirmed by the next independent tick.

Both snapshot and incremental paths bound freshness by exchange time. The first local receipt establishes subscription eligibility. For timestamps within one second of receipt, use receipt time to allow for ordinary delivery lag and clock differences. Use the actual exchange time for older updates. Cap future timestamps at receipt and retain receipt fallback for legacy inputs without a numeric timestamp. Keep the most recent effective time across the two feeds and count raw provider messages independently. The existing five-second threshold and confirmation count still apply. There are no new requests, subscription types or timers.

## Surprises and discoveries

- When a periodic refresh was due, receipt and decode could double-count one message even before application. Skipping all checks on decode then lost a valid observation between ticks. The tests now cover both timings.
- Using an old exchange time as the first receipt could leave a resubscribed fast-only book idle. Subscription eligibility now uses local time.
- Adding a second to every timestamp incorrectly cleared a warning at 5,001 ms of age. The final policy passed replays at 5,001, 5,500, 5,999, 7,000 and 15,000 ms. In each case the book stayed delayed and then recovered on current data.

## Outcomes and retrospective

The control was main `df782f894`. The candidate was `4247a5ed1` plus this change on `fix/market-update-latency`. Both used Chromium at 1440 × 900. Six optimized trials per build, alternating run order after three pairs, measured 600 changes per build after warmup. The time to best bid text excludes network transit, physical paint and order execution.

| Controlled measure | Main | Fixed |
| --- | ---: | ---: |
| Optimized best bid text, median | 24.5 ms | 15.9 ms |
| Optimized best bid text, p95 | 29.6 ms | 21.1 ms |
| Optimized best bid text, p99 | 31.4 ms | 24.6 ms |
| Optimized best bid text, maximum | 33.4 ms | 97.6 ms |
| Socket to book state, p95 | 31.7 ms | 20.0 ms |
| Trade to candle state, p95 | 526.9 ms | 47.9 ms |
| Book changes while frames were held | 0 of 60 | 60 of 60 |
| Pending updates replaced during the hold | 59 | 0 |

The fixed build had one update over 50 ms. In a separate 72-second replay, full-precision CPU was 44.2% versus 43.2% of one logical core. Grouped CPU was 18.6% versus 41.7%. The candidate processed 144 extra incremental changes in grouped mode.

## Live comparison

The two development builds followed the same public markets for 90 minutes starting at 9:39 p.m. Eastern on December 19, 2026. The first 70 minutes cover ordinary activity. Book delays count transitions in application health. Age is the elapsed time since the accepted exchange timestamp, including when levels stayed identical. During selection changes, the harness read the active symbol directly to avoid the earlier diagnostic dump overhead.

| Market | Time | Book delays, main → fixed | Book changes, main → fixed | Book age p95, main → fixed |
| --- | ---: | ---: | ---: | ---: |
| BTC full | 20 min | 66 → 0 | 2,206 → 2,211 | 1,067 → 995 ms |
| BTC grouped | 20 min | 66 → 0 | 65 → 2,216 | 17,882 → 1,019 ms |
| ETH grouped | 15 min | 49 → 0 | 50 → 1,658 | 17,769 → 1,002 ms |
| GMX grouped | 15 min | 49 → 22 | 50 → 817 | 17,809 → 10,512 ms |

Queue wait at p95 dropped from 8 to 1 ms. Processing at p95 was 3 ms on both. Full-precision BTC best bid text took 39 versus 37 ms at p95. Both builds settled correctly on all 24 switches. The median time from sending the final subscription to a matching fresh book was 266 versus 249 ms.

Two 15-second interruptions held only book messages. During the full-precision interruption both builds buffered 28 messages. Main reported live with a 15,388 ms old book. The candidate reported live at 4,086 ms and reached a book under two seconds old 27 ms later. During the grouped interruption the candidate held 27 messages and recovered at 4,051 ms. Main received no book messages during that hold. Both candidate recoveries were inside the unchanged five-second limit.

With animation frames and visibility simulated as paused for 45 and 30 seconds, the candidate applied 83 and 56 book changes, while main applied none. Following a socket close, time to a book under two seconds old was 1.58 versus 1.49 seconds. Following a 20-second offline period it was 0.80 versus 0.75 seconds.

The candidate replaced zero queued projections across the 90 minutes. Main replaced 153, all in the controlled interruption phase. Neither build had timestamp reversals or missing projection sequence numbers. Each build made 38 public info requests, with no REST book requests or HTTP 429 responses. Peak outbound WebSocket volume in a minute was 28 versus 36 messages.

ETH had two trade gaps over ten seconds. Both triggered trade warnings on the candidate while its book stayed current. GMX remained marked delayed for 879 of 900 seconds on the candidate with just two trade messages. From the first to the last five minutes, the minimum sampled JS heap increased from 84 to 391 MiB on main and from 101 to 546 MiB on the candidate. Development logging and instrumentation prevent inferring production retention from this run. Quiet-market messaging, history retention and the four duplicate startup subscriptions on both builds remain separate follow-ups.

## Validation and reproduction

Run `npm run setup:worktree`, `npm run test:websocket`, `npx shadow-cljs --force-spawn compile app`, and `npm run gates`. Use `npx playwright test tools/playwright/test/market-updates.spec.mjs --workers=1 --repeat-each=3` and `npm run test:playwright:smoke -- --workers=2` against the development build using a local static server. Before the fix the new reducer cases reproduced both defects. The browser regression failed on an old incremental update on the original branch and an old snapshot on main.

All 38 gates passed, including 11,107 application tests and 746 WebSocket tests. All 15 repeated market cases, three targeted desktop, mobile and diagnostics checks and 49 smoke tests passed. The five compiler warnings were in unchanged portfolio and trading chart tests. Both app builds compiled without warnings.
