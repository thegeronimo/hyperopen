# Another account's liquidation is shown as my own

I had a resting limit buy on HYPE that filled against another account's liquidation. Trade History shows it as a plain "Open Long". The chart, though, draws an "L" liquidation marker on that fill, and with the degen theme the live fill fired the REKT overlay. I was never liquidated.

Hyperliquid puts the same `liquidation` payload (`liquidatedUser`, `markPx`, `method`) on both sides of a liquidation: the liquidated account's fills and every counterparty fill. Only `liquidatedUser` says whose position was closed.

Expected, for chart markers, the Trade History direction label (including its Direction sort) and the live-fill REKT effect:

- A fill is the viewed account's liquidation only when `liquidatedUser` is that account, compared case-insensitively.
- The viewed account is the spectated address while spectating, otherwise the connected (or selected sub-) account.
- With no known account, a fill naming a liquidated user counts as the account's own only when it was the taker (`crossed` not false). A maker fill is always the counterparty.
- A payload without `liquidatedUser`, and a `Liquidated ...` dir, keep today's behaviour.

Interface:
- `trade-history-tab-content`'s state map accepts `:account-address`.
- `build-chart-trades` options accept `:account-address`.
- `chart-view-model` and `account-info-vm` resolve the viewed account from app state and keep their output shape.
- `show-user-fill-toast!` keeps its `[store rows]` signature and reads the viewed account from the store.

Done means: the fix is implemented with tests, and npm run check, npm test and npm run test:websocket pass.
