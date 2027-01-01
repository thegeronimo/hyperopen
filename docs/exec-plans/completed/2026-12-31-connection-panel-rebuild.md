# Rebuild the footer connection panel around what a trader needs to know

## Purpose

The panel behind the footer's connection label listed every feed, badge and counter at the same weight. A trader could not tell whether their prices, orders and balances were current, and support data was mixed in with the answer. The panel now answers that question first and keeps support data in a closed section.

Context: direct maintainer request on 2026-12-31, after a design critique of the panel. It follows `docs/exec-plans/completed/2026-04-17-connection-diagnostics-popover-followups.md`.

## Progress

- [x] (2026-12-31) One connection status for the footer label, the footer colour and the panel.
- [x] (2026-12-31) Panel model and view rebuilt: headline and Reconnect, three rows, closed "Support details".
- [x] (2026-12-31) "Show freshness labels" moved to the settings menu and saved on the device.
- [x] (2026-12-31) A quiet market reads "Online".
- [x] (2026-12-31) Unit, property and browser tests, independent review, checks in the running app.
- [x] (2027-01-01) Combined with the release badge and the exposure map fix, and merged into local main.

## Surprises & Discoveries

- Feed groups never take the offline or reconnecting status. Only the transport does.
- Order and account feeds have no stale threshold, so on a connection that goes quiet they look healthy for up to about 50 seconds, until the watchdog closes the socket.
- Hyperliquid's order book feeds only send changes, apart from a full copy that arrived every 18 seconds on 2026-12-31 (every 5 seconds in August). A separate script applied three simplified rules to 45 live markets for 50 seconds. The old rule read "Delayed" 71% of the time, excusing late trades alone left 28%, and also comparing the book with the last trade left 0%. In the app, the final rule read "Online" in all 289 updates over 69 seconds on CRV, ICP, AAVE and PONS.
- State written into the store by a browser test is replaced by live data within a second. A test built that way passed once and then failed 8 times out of 8.

## Decision Log

- A lost connection outranks the feeds. Feeds only turn late when their own data ages, so for the first seconds of an outage the footer used to say "Online".
- A connection that goes quiet without closing is reported as a whole ("No data for 14s"). Order and account feeds have no stale threshold and never turn late, so they cannot vouch for themselves. The panel says "Orders and balances are still connected." only when something arrived in the last 5 seconds.
- The footer colour follows the status. The bars alone show signal strength. Before, a refused feed read "Delayed" in green.
- A refused feed counts as delayed, not as a lost connection.
- (2026-12-31, maintainer decision) A quiet market is Online. Late trades do not count against a market whose order book is current.
- (2027-01-01, extends that decision; the maintainer approved the merge with the 30-second limit stated) A late order book does not count either when no trade arrived clearly (5 seconds) after its last update, because a trade normally changes the book. A busy market's stuck book is still reported after about 6 seconds. Three limits keep real problems visible: the book is at most 30 seconds old, the same market's trades feed has delivered, and the connection received something in the last 5 seconds. A longer wait for every book was rejected, because it would hide a stuck book on a busy market.
- A trade can arrive before its book update, mostly by less than half a second (14 of 44 cases, plus two spot outliers of 1.5 and 8.7 seconds). After a pause in trading the book therefore gets up to 2 seconds to follow. A market that trades steadily gets no such allowance, because there it would hide a stuck book.
- Feeds excused this way do not affect the label, the colour or the bars, and the row says "No trades for 45s" without a warning colour. The rule lives in the diagnostics policy, so the footer and the panel share it. The feed statuses are unchanged, because the candle fallback, automatic recovery, the freshness labels and the copied diagnostics read them.
- Rows show data age instead of LIVE badges, and colour is used only for problems.
- The panel no longer says open orders are safe on the exchange. With Open order safety on, Hyperliquid cancels them once the page stops renewing, and another device can have it on. When it is on here, the panel warns about it.
- "Connecting..." is only for the first connection. Opening a socket clears the last-received time, so the session's events decide whether there was a connection before.
- Counters appear only once they have counted something. Reset and auto-recover counts and raw event details stay in the copied diagnostics, whose format is unchanged. The rate limit counter is now labelled "Rate limits hit".
- "Support details" is a native `<details>` whose open state the app never sets, so updates cannot close it while someone is reading.
- The freshness setting has its own storage key and keeps its place in the state, because five views and their render caches read it there.
- The release badge's popover shares the panel's `hx-` styles. Its header, message, button spacing and height sit under `.release-pop`, so each popover keeps its own look.

## Outcomes & Retrospective

The healthy panel went from 485 px to 200 px tall and stays inside a 560 px high window with everything open. The lowest text contrast went from 2.8:1 to 5:1.

Left as is:

- If a market's order book stops while no trades arrive for that market and other feeds keep arriving, nothing shows a missed update. The footer then says "Online" until the book is 30 seconds old. If only the trades feed stops, it stays "Online".
- With 7 to 12 seconds between trades, a trade that arrives before its book update can show "Delayed" for about a second. The live measurements never caught this, but they held few such trades. Avoiding it needs a new field in the websocket runtime.
- A market whose trades feed has never delivered anything, such as an outcome side that never traded, gets no quiet-market allowance.
- With "Show freshness labels" on, the chart and order book labels still say "Stale 45s" in a quiet market. They describe data age and read the feed statuses directly.
- If Hyperliquid refused only the fast `l2` book channel while `l2Book` stays live, the panel would report "Order book changes" as unavailable although the book is current. This has not been seen.
- The headline does not name the market. Support details do.
- The footer banner about order feeds being offline or reconnecting reads group statuses that never take those values, so it never shows. This was already the case.

## Validation

`npm run gates`, and `npx playwright test connection-diagnostics --workers=1`. The browser spec uses the simulated Hyperliquid socket, because live data replaces any state written into the store within a second.
