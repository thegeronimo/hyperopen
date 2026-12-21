# Keep selector subscriptions current

## Purpose and context

Keep price outcomes subscribed only while they are tradable, stop unnecessary book reads, and send one copy of each desired subscription when opening a socket. This follows the [order book motion and selector investigation](2026-12-20-order-book-motion-and-selector.md) and the 120 ms flash commit `ad9bd46f9`. The changes affect public market data.

## Progress

- [x] Reproduced expired selector requests, retries after close, and duplicate subscriptions.
- [x] Added deterministic ClojureScript, transport model, and browser regressions.
- [x] Added expiry and catalog guards, cancellation checks and single replay of desired subscriptions.
- [x] Verified the gates, both WebSocket models and the browser scenarios.
- [x] Compared development and optimized builds against current main for 90 minutes. Repeated grouped GMX separately for 15 minutes and isolated a pre-existing catalog race.

## Surprises & Discoveries

Two selector opens against a cached, expired price contract produced ten failed book requests and two rejected context subscriptions before the fix. Four startup subscriptions were sent twice. A failed seed for a live row retried four times after close. A selector left open across settlement retained both subscriptions until close and re-added them on reopen.

The passive metadata cache can outlive a contract. Checking a seed generation only when it resolves leaves its retries running. The connecting socket previously stored subscription commands in the queue as well as the desired set.

## Decision Log

- Use shared eligibility rules in `asset_selector/outcome_subscriptions.cljs` for known price settlements, including individual question options. Sports start times stay eligible. One cancellable timer in the selector effect adapter rechecks the next deadline. The WebSocket adapter also cleans up the active expired market.
- Preserve valid quotes while revalidating stale outcome metadata. Reuse a refresh across rapid close and reopen, bound repeated refreshes for an unchanged catalog and expired set to one per 30 seconds, and ignore results for older catalog versions.
- Pass a live subscription and generation check to seed requests in `websocket/outcome_bbo.cljs`. A removed row, replacement generation or newer live quote stops future retries. Already transmitted requests can finish but cannot replace the newer quote.
- Use the desired map as the only source of subscription replay in `websocket/application/runtime_reducer.cljs`. Keep the bounded FIFO for other messages. Mirror that distinction in `spec/tla/websocket_runtime.tla` and its conformance fixtures.

## Validation and acceptance

- Ran `npm run setup:worktree`, `npm run build-id:refresh`, `npm run css:build` and `npm run gates`. All 38 gates passed, including `npm run check`, `npm test` and `npm run test:websocket`. Totals were 12,225 tests and 63,874 assertions.
- Both `npm run tla:verify -- --spec websocket-runtime` and the corresponding `websocket-runtime-liveness` check passed. The five focused test namespaces passed 49 tests with 214 assertions.
- Ran `npx playwright test tools/playwright/test/market-updates.spec.mjs tools/playwright/test/outcome-markets.spec.mjs --workers=1` with 27 passes. Repeated the two new browser checks three times with six passes. The fixture-backed `npm run test:playwright:smoke -- --workers=2` run passed 49 tests.
- Both builds passed four offline replay cases covering expiry, cancellation, crossing settlement and a simulated HTTP 429. A valid control retained its quote. There were zero expired requests or retries after close.
- The read-only live comparison used isolated Chromium processes, matching inputs, and verified development and optimized bundles for `df782f894` and the working tree based on `ad9bd46f9` with source digest prefix `3428824e85ee`. Each run included full BTC, grouped BTC and ETH, GMX, switching, held books, paused animation frames, disconnect and offline recovery. Public catalog reads were shared briefly across clients. Each client had its own socket and book reads.

## Outcomes & Retrospective

In the 90-minute comparison each main build issued 46 expired operations, received 20 failed book responses and 17 subscription errors, including four duplicates. Each candidate recorded zero in those categories. No client saw a live HTTP 429. Metadata revalidation increased estimated total REST weight by 4.0% in development and 2.7% optimized. The one-minute peak was 346 per client. Four simultaneous cold starts without the harness cache could exceed the published 1,200 per-IP limit.

In development the p95 queue wait fell from 8 ms to 1 ms. Grouped BTC and ETH accepted book age at p95 dropped from about 17.8 s to under one second. BTC best-bid receipt to DOM p95 improved from 40 to 34 ms in development and 30 to 25 ms optimized. End-of-run post-GC heap was 735 versus 127 MiB in development and 42 versus 40 MiB optimized. Average CPU increased 0.79 and 1.99 percentage points respectively. Grouped BTC processed substantially more updates.

All four clients completed 22 of 24 rapid switches. The initial GMX grouping and two rapid GMX changes were unavailable. The 15-minute GMX phase therefore ran at full precision. A separate verified 15-minute grouped run measured p95 accepted book age of 17.79 s on main and 15.57 s on the branch in development. Quiet intervals still occurred. Book age and health flags alone cannot distinguish an unchanged market from a missed update.

A controlled delayed ETH catalog response left GMX selected while replacing its active market with ETH in both development builds. Two GMX grouping choices disappeared. This is a separate pre-existing issue in `api/projections/asset_selector.cljs`. Hold the merge until catalog completion respects the current selection, including side aliases, and the delayed response and live switching tests pass.

## Idempotence and recovery

The deterministic checks can be repeated with local fixtures. Repeat the live test using isolated profiles and public read-only feeds. Verify the selected grouping before starting a timed segment. Keep client-level request totals separate from the upstream rate estimate. No orders, account actions or remote repository changes are required.

## Revision note

Opened 2026-12-20 following the selector investigation. Completed 2026-12-21 with validation results and the separate GMX follow-up.
