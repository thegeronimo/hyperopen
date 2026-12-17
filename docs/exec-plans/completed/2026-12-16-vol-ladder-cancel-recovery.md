# Close vol ladders after confirmed cancellations

## Purpose

This follows a direct user request on 2026-12-16. A four-order ladder showed zero live, three checking and four canceled after orders were canceled from Open Orders. The same ladder blocked new placement after a reload. Preserve the history in Closed once every order has a definitive outcome.

## Progress

- [x] Trace order status reads, cancellation delivery, journal merges, and the dock counts.
- [x] Reproduce the overlapping counts in the exchange simulator and test recovery of an already saved ladder.
- [x] Make a final order outcome settle its outstanding cancel on merge and reload. Keep live orders, in-flight operations, and inconclusive lookups safe.
- [x] Run `npm run test:vol-range`.
- [x] Run `npm run gates`.

## Surprises & Discoveries

The app already looks up missing orders by original ID after a complete account snapshot. It ignores further status responses for an order it considers terminal. The journal merge selects the order outcome and cancel response independently. A late cancel response can therefore leave an order both canceled and checking. The read-only venue history and individual status lookups confirmed all four cancellations. The precise timing of the local writes is unknown.

The cancel operation can remain unresolved even when all its legs already say confirmed. A test with earlier, equal and later reply times caught this case. Recheck the operation against its merged legs even if their cancel states need no changes.

## Decision log

Keep the existing exchange reads. A missing order alone cannot distinguish a fill from a cancellation. Use the same rule for fresh evidence and stored records. A final cancellation confirms the cancel, and a fill resolves it while preserving the fill. Use synthetic orders and journal records for regression tests.

## Validation

Run `npm run test:vol-range` and `npm run gates`. Verify both the dock status and placement blockers after a late reply or a reload. A missing order with an inconclusive lookup must still block a new ladder. Repeat the lookup for only that order.

## Outcomes & Retrospective

The original code failed seven assertions across the race and reload tests, including the exact counts from the screenshot. The final Vol Range run passed 1,901 tests with 14,757 assertions. Coverage includes both merge orders, a fill during cancel, manual cancellations on a named perp market, and a retry after an unknown order ID.

After correcting the plan headings and allowing the release tests to use a loopback server, the full rerun passed 38 of 38 gates. The main suite passed 11,095 tests and the WebSocket suite passed 734. No exchange writes or deployment were performed.
