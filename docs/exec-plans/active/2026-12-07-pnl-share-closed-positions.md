# Share cards for closed positions

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds. It must be maintained in accordance with `/hyperopen/.agents/PLANS.md` and the public planning contract in `/hyperopen/docs/PLANS.md`.

## Purpose / Big Picture

Today a P&L share card can only be made for an open position, from the PNL cell of the Positions tab. Once a position is closed its row disappears and there is no way to share the result. After this plan, every fill in the Trade History tab that closed part of a finished round trip carries the same share affordance on its Closed PNL cell. Clicking it opens the existing share modal with every card template, filled with the whole round trip: side, average entry, average exit, realized P&L, return and time held.

To see it: connect a wallet that has closed a perp position, open Trade History, click the Closed PNL cell of a Close Long or Close Short row, and press Save PNG.

## Context References

- Direct user request, 2026-12-06/07: "Is there a way to create one of those P&L cards for positions that have already been closed?" followed by "Yes, build it".
- `/hyperopen/docs/exec-plans/active/2026-08-21-pnl-share-cards.md` — the parent plan; it lists trade history as follow-on work that needs "a real episode-reconstruction engine".
- `/hyperopen/docs/exec-plans/active/2026-12-04-pnl-share-solar-cards.md` — the Solar templates this plan relabels for closed trades.
- `/hyperopen/docs/agent-guides/trading-ui-policy.md` — a public card shows no fake figure; a field with no honest value is omitted.

## Definitions

A **fill** is one execution row from Hyperliquid `userFills`: `:coin`, `:px`, `:sz`, `:side` (`"B"` buy, `"A"` sell), `:time`, `:startPosition` (signed position before the fill), `:closedPnl`, `:fee`, `:tid`.

A **round trip** is one coin's position from the fill that took it away from zero to the fill that brought it back to zero or flipped it through zero. A flip fill closes one round trip and opens the next at the same price.

## Plan of Work

1. `src/hyperopen/pnl_share/round_trips.cljs` (pure, outside `views` so actions may use it). Per coin, order fills by time and chain them: a fill belongs after the previous one only if its `startPosition` equals the running position. A mismatch is a gap, and any round trip spanning a gap is discarded. Each complete round trip yields `{:coin :side :opened-ms :closed-ms :entry-px :exit-px :size :realized-pnl :return-percent :close-fill-ids}`. Entry price is the size-weighted price of the opening fills; exit price is the size-weighted price of the closing portions; realized P&L is the sum of `closedPnl` on the closing fills; return is realized P&L divided by entry notional.
2. `views/pnl_share/card_data.cljs` gains `closed-trade-card-data`, built from that summary. Card maps gain `:realized?` and `:close-price-label`; templates read them instead of the literal MARK / UNREALIZED wording.
3. `pnl_share/actions.cljs`: `open-pnl-share-card` accepts a closed-trade snapshot `{:closed-trade summary :position {:coin coin} :dex dex}`. Icon key, file name side and the modal branch on `:closed-trade`. No new action, so no contract-surface change.
4. Trade History trigger in a new `views/account_info/tabs/trade_history/pnl_share.cljs`: a memoized index from row id to round trip, a desktop Closed PNL button and a separate mobile share button. Gated on `:pnl-share?` in the trade-history state, set by `views/account_info/vm.cljs` only for the Trade History tab of your own account (never in spectate, never in the TWAP fills table).
5. Fill source: the index is built from the deduplicated union of the table rows and `[:chart-trades :fills]` when that history belongs to the effective account. `[:orders :fills]` is cut to 200 rows on the first live fill; the chart history keeps up to 10000. `views/trade_view.cljs` adds `:chart-trades` to the account panel's memoized slice only while Trade History is selected.

## Progress

- [x] (2026-12-07) Mapped the card pipeline, the Trade History tab and both fill stores.
- [x] (2026-12-07) Round-trip reconstruction with node tests (chaining, flips, gaps, P&L identity, cross-store lookup).
- [x] (2026-12-07) Closed-trade card data and template relabelling (EXIT, REALIZED, no funding toggle).
- [x] (2026-12-07) Action and modal branch; exported file named for the close date.
- [x] (2026-12-07) Trade History trigger, own-account gating and the chart-history fill source.
- [x] (2026-12-07) `npm run gates` 34/34 before the `chain-head` fix; after it, the unit suite ran 8658 tests with 0 failures and `npm run gates` was 33/34, the one failure being `coordinated_signing_test` (`delivery-unknown-after-http-invocation-test`), whose order expiry is fixed at namespace load and lapses when the suite runs slowly. `pnl-share-card.spec.mjs` 17/17, the new regression 4/4 on repeat.
- [x] (2026-12-07) Real-data probe on public leaderboard accounts (see Surprises).
- [x] (2026-12-07) `npm run qa:pr-ui`: all six passes PASS at 375/768/1280/1440 (default states only); phone-layout Share button rendered and opened the card at 375 in a throwaway Playwright probe.
- [ ] Owner check on their own closed positions, including a liquidated round trip.

## Surprises & Discoveries

- `[:orders :fills]` is truncated to 200 rows by `upsert-seq` in `websocket/user_runtime/handlers.cljs` on every live fill, so reconstructing from the displayed rows alone would lose most older round trips.
- `[:chart-trades]` mixes REST pages aggregated by time with per-trade websocket rows, so a table row cannot always be found in it by id. `round-trip-for` falls back to matching a closing row by coin, side and time inside a round trip's open and close.
- Setting `[:wallet :address]` resets `[:orders :fills]` (the account-lifecycle invariant), so the Playwright regression seeds the wallet, waits for idle, then seeds the fills.
- After the share modal closes from a Trade History trigger, focus lands on `<body>` even though the trigger and the fills are still in the DOM and state. The modal relies on its unmount hook to restore focus; the funding modal calls `restore-remembered-focus!` explicitly on close, the share modal does not. Not verified for the Positions entry point, and not asserted here.
- Real-data probe (24 leaderboard accounts, `userFills` aggregated by time): accounts that went flat in the loaded window rebuild 13-254 round trips each, and closing rows find their trip (e.g. 1233/1233, 1535/1537). Σ closedPnl differs from (exit - entry) x size by far less than the closing fees and with either sign, so closedPnl is before fees. The largest gaps came in offsetting pairs on back-to-back trips: a flip inside one aggregated row, where the row's average price is split between the closing and opening parts.
- The oldest same-millisecond group per coin was chained in arrival order (stores are newest first); `chain-head` now starts that group from the fill no sibling leads into.
- In this worktree `node_modules/.bin/playwright` fails to load any spec ("did not expect test.describe() to be called here"); the runner from a sibling worktree loads them. Environmental, not caused by this change.

## Decision Log

- The return printed on a closed card is realized P&L over entry notional, not leveraged ROE. Fills carry no leverage, and the coin's current leverage setting may not be what the trade used. The chip reads LONG or SHORT without a multiplier.
- Dollar P&L is the sum of the Closed PNL cells, so the card agrees with the table. Like the table, it is before fees.
- A round trip whose opening fill is not loaded, or whose chain has a gap, gets no share button. A card that guessed its entry would be worse than none.
- Only perp fills qualify. Spot and outcome fills have no position to round-trip.
- Funding is not on a closed card: fills do not carry it, so the Funding toggle is hidden.
- Reuse `:actions/open-pnl-share-card` with a snapshot shaped like a position row (`{:closed-trade trip :position {:coin coin} :dex dex}`) instead of adding an action, so the contract surface is unchanged and the card survives the fill list being trimmed while the modal is open.
- Each fill store is walked separately and round trips are merged afterwards; mixing stores of different granularity would break the chain.

## Outcomes & Retrospective

Closed round trips are shareable from Trade History with every card template. Remaining risk: the reconstruction is verified on synthetic fills only; real-account checks (HIP-3 coins, liquidations, TWAP-sliced closes) are listed in Progress.

## Validation

`npm run gates` (check, test, test:websocket) and the PnL share Playwright spec.
