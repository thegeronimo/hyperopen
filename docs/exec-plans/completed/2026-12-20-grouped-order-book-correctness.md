# Keep grouped order books at the selected precision

## Purpose and scope

This direct maintainer request covers committing the completed memory work and fixing the grouped order book defect found in the [memory soak](../completed/2026-12-20-market-memory-retention.md). Keep the fast path for valid grouped books and preserve full precision, freshness rules and the existing request budget.

## Progress

- [x] Commit the prior memory work as 9c1dd70b8 and verify a clean worktree.
- [x] Repeat the optimized reproduction against main and the performance branch.
- [x] Add regression tests and show they catch the defect before changing production code.
- [x] Protect the displayed book and the cached levels used by fast updates.
- [x] Validate development and optimized builds, run the required gates and review the result.

## Surprises & Discoveries

With BTC at three significant figures, seed both channels at 46,800 bid and 46,900 ask. Replace bid index zero with 46,877 in a compressed fast update. Send a correct 46,800 regular snapshot, then update only bid index one to 46,700 on the fast channel. The pre-fix optimized branch shows 46,800 → 46,877 → 46,800 → 46,877. Main stays at 46,800 using its regular snapshots. The prior live run captured the wrong displayed prices without recording the contents of every compressed update.

In a 115-second public BTC capture, the socket sent 22 subscription control messages across full → 3 → 4 → 2 → full → 3 significant figures. All 187 grouped fast changes were aligned. Independently reconstructing the two sides by index and price agreed with all ten grouped snapshots at equal exchange times. Each grouped window had only two or three regular snapshots. The capture does not identify the source of the first bad update in the earlier live run.

A separate reconnect replay exposed stale indexed levels. After a 46,800 seed, reconnect and send a valid removal of the first bid before any new fast snapshot. Both original builds moved to 46,700 using the previous socket’s levels. After the fix each waits for its own seed.

The first recovery implementation required the replacement fast snapshot to be as recent as the most recent regular snapshot. That blocked the fast feed if the regular snapshot got ahead. Replaying an invalid fast change at time 20, a valid fallback at 50, then a clean fast snapshot at 40 and an edit at 80 reproduced this in both builds. The final policy checks 40 against the fast rejection at 20. It keeps the displayed book at 50 and accepts the edit at 80. A fast snapshot at 15 cannot revive the rejected base.

## Decision log

Keep the investigation local to order book integrity. Do not change the selected grouping or round incompatible prices into invented depth.

Preserve valid fast grouped updates because regular snapshots alone can leave the book unchanged for many seconds. An incremental update has no per-frame grouping identifier. The latest acknowledgement describes the subscription, so the client also needs to check the prices. Validate both sides, including levels outside the visible best bid and ask. Reject an incompatible update atomically, including any removals. The next removal is indexed against the provider’s previous book and cannot be trusted after a missed change.

On a fast mismatch, retain the last good book while allowing valid regular snapshots to update it. Require a clean fast snapshot before applying indexed changes again. The regular feed is coalesced separately, so using a regular snapshot to restart the incremental sequence risks dropping or duplicating an update. Allow one fast unsubscribe and subscribe per active selection and socket. No polling, timer, REST traffic or full reconnect.

A recovery request is a single unsubscribe and subscribe pair for the fast feed. The budget stays spent even after a successful replacement seed to prevent an endless cycle of good seeds and incompatible changes. If the stream fails again, use valid regular snapshots until a clean fast seed, a change of selection or a new connection. Keep the existing delay threshold and count rejected regular frames as provider messages without giving them freshness credit.

## Validation

- Ran `npm run setup:worktree`, `npm run test:websocket` and `npx shadow-cljs --force-spawn compile app`. The four new tests failed 12 assertions on a frozen copy of 9c1dd70b8. The fixed WebSocket suite passed 756 tests and 3,761 assertions. The fixtures use real grouped levels for healthy snapshots. Coverage includes fractional and full prices, both sides, delayed health, stale and replacement seeds, connection changes and recovery ordering.
- Ran `npx playwright test tools/playwright/test/market-updates.spec.mjs --workers=1 --grep 'grouped fast corruption'` against both versions. The frozen version failed to request recovery. The fix passed. The whole file passed 18 of 18 cases with `--repeat-each=3`. The new browser test uses a compressed update, checks the retained price and delayed status, then verifies regular fallback, recovery and the request limit.
- Built the optimized bundle separately with `npx shadow-cljs --force-spawn release app`. Verified source equality for 1,495 candidate files and 1,494 on main (df782f894). The original optimized replay held 46,800 at every failure checkpoint on main and the fix. Only the fixed branch consumed a subsequent fast update to 46,700 after a clean seed.
- Replayed the public capture offline in Chromium, including five precision changes. Independently reconstructing the expected level prices gave zero mismatches in 216 checkpoints per build, totaling 17,280 displayed cells across development and optimized builds. Both made exactly the same 24 BTC book subscription messages as before the patch, including startup.
- Injected three corruptions per connection across two simulated connections per build, with valid recovery snapshots between failures. Each connection issued exactly one fast unsubscribe and subscribe pair. No recovery request touched the regular feed. Both builds passed the reconnect and out-of-order recovery cases. A separate instrumented replay counted zero outbound info calls during the injected failures, after startup and subscription setup.

- The three targeted desktop, mobile and diagnostics cases passed. The first `npm run test:playwright:smoke -- --workers=2` run overlapped compilation and timed out in strategy reconciliation and simulated subaccount routing. Both passed on their own and the entire suite passed 49/49 on repeat without compilation. No product or test changes were made for those timeouts.
- The first `npm run gates` passed 37 of 38 gates, including the full and WebSocket suites. The active plan needed an explicit direct maintainer request reference. After the wording correction, `npm run lint:docs` and `git diff --check` passed. The final isolated `npm run gates` passed all 38 gates, including the check commands, `npm test` and `npm run test:websocket`. The matrix counted 12,210 tests and 63,802 assertions.

### Optimized timing check

The temporary Chromium harness replayed controlled BTC updates at two per second for 72 seconds per mode after warmup. Separate browser instances ran main, the pre-fix memory commit and the fix together. The metric is the time from the browser receiving the book message to a best-bid DOM mutation. It excludes upstream transmission, actual painting and order execution. All builds used the same public metadata fixture and matched their source revisions.

| Build | Full changes | Full p95 | Grouped changes | Grouped p95 |
| --- | ---: | ---: | ---: | ---: |
| Main df782f894 | 144 | 34.0 ms | 0 | — |
| Before 9c1dd70b8 | 144 | 27.3 ms | 144 | 28.7 ms |
| Grouped correction | 144 | 27.2 ms | 144 | 28.4 ms |

The grouped benchmark alternated between 49,900 and 50,000. Snapshots came every 18 seconds at the same bid, so snapshot-only main saw no grouped bid changes. Both performance builds followed all incremental changes. Sub-millisecond differences in one trial do not establish a speedup. No long tasks or page errors were observed in the measured windows.

### Changed files

- `src/hyperopen/websocket/orderbook_l2.cljs` validates grouped prices on both sides.
- `src/hyperopen/websocket/orderbook.cljs` protects publication and the fast base, bounds recovery and isolates connections.
- `src/hyperopen/websocket/application/runtime/subscriptions.cljs` gates freshness credit.
- `test/hyperopen/websocket/orderbook_l2_test.cljs` covers precision, recovery and socket changes.
- `test/hyperopen/websocket/application/runtime_reducer_subscription_rejected_test.cljs` covers delayed health and raw counts.
- `tools/playwright/test/market-updates.spec.mjs` exercises the compressed path and counts recovery messages.
- This execution plan records the investigation and validation.

## Outcomes & Retrospective

The controlled failure no longer contaminates the ladder. A wire delta carries no independent subscription ID. Price validation alone cannot attribute an otherwise plausible update from an earlier grouping, including a removals-only change. The exact trigger in the prior soak remains unconfirmed. These targeted checks do not measure the long-run recurrence rate.
