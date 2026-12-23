# Fixes and speedups after the performance review

## Purpose and scope

This direct maintainer request follows a review of eight performance commits on local main, `4247a5ed1` to `85f91629e`. Repair what those commits broke and carry out the review's recommendations: two lookup caches, a market selector that does not draw every row at once, a header animation that stops, a trades list that shows every trade, and a smaller startup download. The work builds on local main `a01a0b7e8`, which already contains the position risk, net size and flash changes merged after the review.

Two items stay out. The 200 ms depth bar transition stays, on by default. The [motion plan](2026-12-20-order-book-motion-and-selector.md) had left it as a separate visual choice, and on December 22 the maintainer decided to keep it. The "Animate order book" setting turns it off. The strategies runtime stays in the startup download because it closes real positions on a timer.

## Progress

- [x] Grouped order books follow the exchange's price step across a power of ten.
- [x] Pages other than Trade load the full market list when they need it, also after a wallet connects, a page change or a failed startup request.
- [x] The startup list no longer replaces a fuller saved list.
- [x] Coin lookups in the market list and fill labels are cached per list.
- [x] The market selector mounts its first rows at once and the rest while idle.
- [x] The header animation rests after 12 seconds and plays again on hover or keyboard focus.
- [x] Every trade in a burst reaches the Trades list, in development and released builds.
- [x] Quiet grouped books stay live in released builds.
- [x] The position risk runtime and the account calculations behind the HyperDegen decor load after startup.
- [x] Final gates and browser checks on the finished code.

## Surprises & Discoveries

- Released builds hand market messages to the reducer as unparsed text, because message validation is off there. The first version of the trades fix merged parsed messages only. It passed its unit tests and a development browser check and did nothing in a released build, where the first of two trades sent together was shown 0 times out of 10. Any change to market message handling needs a check on a released build.
- The same difference made grouped books read as delayed in released builds since `1513acfe1`. A grouped snapshot has no parsed levels when freshness is judged, so it never counted. On a quiet market the footer showed "Delayed" after about eight seconds although a snapshot had arrived every 2.5 seconds.
- The exchange sets one price step for a whole grouped book, from the price it trades at. At 89 a two-figure book steps by 1 and still lists 100 and 101. The rule from `1513acfe1` counted the figures of each level and rejected such books. On December 22 it affected 23 of the 100 largest perpetual markets at the coarsest grouping and 3 at the next.
- The two startup requests share one network call. When it fails, one of them can still count as loading while the other has already failed.
- Hyperliquid's lending tokens keep fixed token numbers. Waiting for the whole market list only to learn five names kept loaded pools off the Earn page for as long as the slowest venue took to answer.
- The module loader tries a failing file three times over 25 seconds and loads nothing else meanwhile. The code that signs orders loads through the same queue, and the 15 second deadline of an order starts before that load. A background module that retries often would hold up all of it. Files queued behind a failed one that they depend on are dropped without an error callback.
- The position risk runtime reads 90 days of hourly candles for the selected market on every page, although only the Trade header shows the result. It now starts later, so three optimizer browser tests counted that read as one of the optimizer's own. They leave hourly candles out now. The read itself is unchanged.
- The TWAP browser test clicked the first button named TWAP. While the order type menu was opening, that was the account tab, on main as well. The test now looks inside the ticket.
- The optimizer search accepts a market only when its type is a keyword. Two history tests seeded the type as text, so they passed only when the real market list arrived after their seed, on main as well. They seed a keyword now.
- Trades reach the last candle 16 ms after a candle message of the same moment, so the volume of the open bar counts some trades twice until the next candle message. This is older than the reviewed commits. On live one-minute bars the average error was about the same before and after this change. Taking volume from candle messages only would leave it too low 65 to 73 percent of the time, so it stays as it is.
- The freshness rule based on exchange time from `e83fdd77e` is active only where messages are parsed on arrival, which is in development builds. In released builds freshness goes by arrival time. Enabling it there would mark books as delayed for visitors whose clock runs more than about six seconds fast, so this change leaves it alone.

## Decision Log

- Judge a grouped book as a whole. The step comes from the lower of the two best prices, and every level must be a whole number of steps. Check an update after applying it, not the changed levels alone.
- Parse `trades` messages on arrival and add them to the ones waiting for the same flush. All other market topics keep the latest message only. Their parsing stays deferred.
- An unparsed book counts toward freshness. Its levels are still checked before it is applied.
- Load the full market list on demand for a visitor, as `85f91629e` intended. The rule lives in `startup/route_refresh.cljs` and serves startup, page changes and wallet changes.
- Name the five lending tokens in the lending model for the time before the market list loads. Earn then shows its pools, positions, interest and buttons with the right names at once, and a failed list no longer brings back "Token 268". The loaded list still wins.
- Keep the selector's existing windowed mode above 1,000 rows. Finish the fill at once on the first wheel, touch or scroll, so scrolling never meets empty space. Phones still draw every row on first open.
- Split out only the position risk runtime. It has one entry point and no part in trading.
- Keep the HyperDegen decor in the startup download, but let it take the account figures from the account tables' module, as the rest of the Trade page does. That takes 12.7 KB off the startup download. Until that module has loaded, or when it fails, the strip shows "--", as the account panel does under the other themes. Nothing in the gates stops a later import from pulling those calculations back into the startup download. Only the size line at the end of `npm run build` shows it. A separate module for the decor would save another 5 KB and was tried first. The decor strip replaces the Account Equity panel, so every way that module could fail to load hid the account value, and reviews and browser checks kept finding new ones.
- Queue the position risk runtime behind the files the page asks for when it opens. Repeat a failed load only after five minutes, because the loader has already tried it three times.

## Validation and acceptance

Run `npm run gates`. Verify the formal surface with `bb tools/formal.clj verify --surface effect-order-contract`. Run `market-updates`, `earn-lending`, `position-risk` and the selector tests in `trade-regressions` with one worker. Compare released builds of `a01a0b7e8` and this change side by side with a recorded exchange: main-thread time per second, tasks over 50 ms, selector opening time and startup size. Check grouped books, Earn names and wallet connection against public market data without signing anything.

## Outcomes & Retrospective

All 38 gates pass and the `effect-order-contract` surface verifies. The startup download fell from 856,934 to 828,739 gzip bytes. It is still 188,739 over the advisory budget of 640,000.

Released builds of `a01a0b7e8` and this change ran side by side against a recorded exchange on a quiet machine, twice for 12 to 14 seconds each and once with the selector open. The table shows main-thread work per second and the tasks over 50 ms in a run.

| Trade page | Work before | Work after | Long tasks before | Long tasks after |
|---|---|---|---|---|
| Visitor | 108 ms | 95 ms | 0 | 0 |
| Account with 12 positions and 30 orders | 244 ms | 133 ms | 12 to 14, up to 99 ms | 0 |
| The same account in a busy market | 611 ms | 332 ms | 12 to 14, up to 122 ms | 0 |
| Market selector open | 314 ms | 180 ms | 12, up to 146 ms | 0 |

The selector opens in 52 to 74 ms instead of 119 to 124. The first search letter takes 128 to 136 ms instead of 328 to 360. In the Size box the slowest twentieth of key presses went from 56 ms to 32, and in a busy market from 80 ms to 32.

On released builds two trades sent together are both shown 10 times out of 10, where the first one never was. A grouped book on a quiet market reads Online for 30 seconds, where it read Delayed after nine. The AAVE book at its coarsest grouping shows 40 rows after 1.2 seconds, where main showed a spinner or a frozen book for the whole 24 second check.

The browser suites for market updates, Earn, position risk, chart trades, optimizer history, the Trade page, account tabs, the phone layout, TWAP, Strategies, connection state, volatility range and portfolio ran together with the smoke set. Of 209 tests, 200 pass. The other nine are optimizer tests in `portfolio-regressions` that fail with the same errors on `a01a0b7e8`. Eight of them open the browser database at version 7, while the app uses version 10. Seven of the 200 failed at first and passed when run again. Six had been refused by the live exchange, whose request limit another session was using at the same time. The seventh had the text seed described above.

Two things are left for later. Phones still draw every selector row on first open. The strategies runtime could leave the startup download as well, about 55 to 60 KB, once a released build proves that an armed sleeve still exits on schedule.
