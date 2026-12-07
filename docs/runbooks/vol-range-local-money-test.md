# Vol Range local real-money test runbook

A first, small, real-money test of Vol Range placement from a local dev build, and what to collect
afterwards. The review screen lists any market, account-mode or minimum-size problem; the
`hyperopen.vol-range.infrastructure.execution-gate` docstring explains how to turn placement off or cap a
ladder in this browser.

## Before you start

- Use a wallet or subaccount holding only a small test amount. With no cap, a ladder can use everything
  the account holds.
- Pick a liquid USDC spot market.
- Run `npm run dev` from this checkout. Stop any other HyperOpen dev server first: only one can hold
  port 8080.

## Test steps

1. Connect your wallet and press Enable Trading.
2. In the order form choose Scale, then Volatility range. Keep the ladder small.
3. Review, then Place.
4. Compare the Vol ladders tab with Open Orders: same prices and sizes, all post-only.
5. Optional: watch a fill arrive live. Then toggle DevTools → Network → Offline and back; a fill made
   while offline must show exactly once.
6. Optional: repair a partially deployed ladder, or update a live one. Open Orders should show each
   order once.
7. Cancel the ladder and check that Open Orders no longer lists its orders.
8. Optional: reload while a ladder is live and confirm the ladder is restored.
9. Optional: after the next full hour, open Portfolio → Vol Range and compare its activity with Trade
   History (fill count, sizes, prices, fees).

## Save protocol fixtures

Capture real `userFills` and `openOrders` WS frames (DevTools → Network → WS → Messages → Copy message),
and the `userNonFundingLedgerUpdates` and `userFillsByTime` REST responses. Replace your address with
`0x1234567890abcdef1234567890abcdef12345678` and send them back; they become fixtures in
`test/hyperopen/vol_range/live_fixtures.cljs`. They answer the open questions: whether `userFills`
frames carry `data.user` and `cloid`, whether default-dex `openOrders` include spot orders, whether
`time` and `tid` are numbers, whether a reconnect replays an `isSnapshot` frame, and the ledger page size
and retention.

## What to send back

- Screenshots of anything wrong or confusing, with the time, and the exact status text shown.
- Both Vol Range report exports, if a report figure or coverage state looked wrong.
- The journal rows, if an exchange reply was unexpected. Run in the console:

```js
const db = await new Promise((ok, err) => { const r = indexedDB.open('hyperopen-persistence'); r.onsuccess = () => ok(r.result); r.onerror = () => err(r.error); });
const rows = await new Promise((ok, err) => { const q = db.transaction('vol-range-journal').objectStore('vol-range-journal').getAll(); q.onsuccess = () => ok(q.result); q.onerror = () => err(q.error); });
copy(JSON.stringify(rows, null, 2));
```

## Known limits

- With order-book price grouping, review uses the grouped best bid/ask but pre-send uses the exact book,
  so a review may be refused as changed. Review again.
- An order the exchange reports as unknown stays Checking and keeps that market blocked for new
  ladders. Report it with the journal rows; clearing it safely is open work.
