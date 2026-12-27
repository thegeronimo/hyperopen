# Portfolio page: open faster, stop rebuilding for nothing

## Purpose and scope

This direct maintainer request follows a measurement of the Portfolio page on December 22. Build three fixes on top of `092014ab0`: load the optimizer only when it is opened, build the page again only when something on it changed, and ask for the account's data first. Repair the nine optimizer browser tests that already failed on main, so the new work can be checked at all.

Pausing the order book and trades feeds on pages that do not show them was measured too and stays out. It changes feeds that trading depends on.

`docs/exec-plans/completed/2026-12-23-portfolio-open-risks.md` has since settled what is marked "Settled since" below.

## Progress

- [x] The nine failing optimizer browser tests run and pass again.
- [x] The optimizer has its own file. Portfolio no longer downloads it.
- [x] Portfolio keeps its last build while nothing on it changed.
- [x] The closed benchmark picker no longer ranks every market each second.
- [x] The account's own requests go first on Portfolio, before the WebSocket connects.
- [x] Five independent reviews, the last three of the fixes that the earlier ones led to. Their findings are fixed, or listed below with the reason to leave them.
- [x] Browser checks on the finished code, on development and release builds.
- [x] Gates and measurements against `092014ab0`.

## Surprises & Discoveries

- The Portfolio file held the whole optimizer. Without it the file is 80 KB instead of 411 KB (gzip).
- On an idle Portfolio page about nine store writes a second come from data the page does not show: the selected market's order book and context, the chart's open candle, stream health and the send time of account snapshots. Each one built the whole page again.
- The market list changes about once a second, and positions and balances are priced from it. That rebuild is needed.
- A plain list of ignored state would have frozen outcome prices, freshness hints and the last point of the benchmark line. Outcome shares are priced from their own books. The benchmark line can read the very candle the chart keeps writing.
- Every request for the account waited for the WebSocket, although nothing the page itself shows needs one.
- A random test of account, page and connection changes broke three earlier versions of the early start: data stayed when an account was left on another page, and an answer that arrived late stayed as well.
- The same test found a mix-up at `092014ab0` that this change leaves alone. Switch between two accounts four times while the connection is down, and a late answer for one can stay under the other. Settled since: the account is loaded anew once the connection is back.
- Five optimizer specs named the market type as text, which the asset search ignores. They passed only when the live market list arrived after the test's own and replaced it. With the optimizer in its own file it arrives before.
- Portfolio's own totals leave out outcome shares. Only the Outcomes tab prices them.
- Asking for vault equity early made a wrong first Total Equity easier to see. The total counted a missing spot or perps balance as zero, and an account of unknown type as classic. A unified account read $275,290 for a moment where $175,618 was right.
- The price of a coin comes with the full market list, and the browser's saved list has no prices. So the first total leaves out every coin but USDC for a second or more, before and after this change alike.
- The code loader reports a failed file only to whoever asked for that file by name. With the optimizer in a file below Portfolio, a Portfolio file that could not be fetched left a direct optimizer link loading for ever, without its Retry button. `account_surfaces`, `charts_shared` and `vol_range` have been in that position all along.
- The loader fetches one file at a time, in the order they were asked for. Asking for the optimizer's file only once the Portfolio file had arrived let the files of two other pages in between, and a direct optimizer link opened 0.3 to 0.5 seconds later than before. The last measurement showed it, no test did.
- Asking for both files at once first had a flaw of its own, which the last review found. Whoever asked while the Portfolio file was still on its way was answered after those who asked later. Reload on one saved scenario, go Back to another in that moment, and the second one stayed on "Loading Scenario" for good. A browser showed it 3 times out of 3.
- The effect that restores a draft waits for the optimizer's file first and then took whatever account was shown by then. Left in time for a trader's page, it could fill the user's own new scenario with that trader's assets. That is old, but Back is now one more way to start it.
- The clock of a running TWAP counts seconds. A page kept for 1.5 seconds skipped some of them.
- A new optimizer scenario fills in the holdings when the page is opened by a click, or when they arrive while it is open. Back did neither. Whoever opened an optimizer link, left within the first moments and came back found no assets, for good. That is old, but the optimizer's own file made the time in which it can happen longer, from about half a second to more than one.
- On a direct visit the optimizer fills in the holdings before the account type is known. For a unified account it then derives the leverage limits from the wrong account value: 7.88 times where 5.00 is right, on every one of 18 visits, before and after this change. Which market stands for a held asset, spot or perp, varied the same way. Settled since.
- With the total unknown more often, the Monte Carlo tab showed an ending equity of $0.
- One test counts every timer that is cleared while it runs. Two optimizer execution tests leave requests with retries behind, at `092014ab0` too, and once in about eight full runs such a retry fell into that moment. Settled since.
- Eighteen tests of the benchmark picker and the metrics table had not run since March. A missing parenthesis nested them inside the first test of the file. Six had gone stale unnoticed. `runtime/effect_adapters` has the same slip in `vaults_test`, `funding_test` and `staking_test`, eight tests in all. Settled since.

## Decision Log

- Give the optimizer its own module below the Portfolio module. They share much code, and a module beside Portfolio would push that shared code into the startup file.
- `tools/release-assets/lazy_route_boundaries.test.mjs` fails when any other code file requires the optimizer's views or its runtime again. A stray import had put them in the Portfolio file without anyone noticing.
- Ask for the Portfolio file and the optimizer file by name in the same moment. A failure of either one then ends in the error page with Retry, and the two stay next to each other in the queue. Callers take the same path whether or not the Portfolio file is there already, so they are answered in the order they asked. The loader tries a file three times over about 25 seconds first. That wait is the price of any file loaded on demand.
- Decide in one pure function whether a write can change the page (`views/portfolio/page_inputs.cljs`). Every part of the state counts unless it is listed there, so state added later is covered without a change.
- Build the page from the whole state, never from a reduced copy. A forgotten input then shows late, not wrong.
- Build again after 1.5 seconds whatever changed. That bounds how late a forgotten input can show and keeps countdowns and "updated" labels moving. While a running TWAP shows its clock the limit is 0.25 seconds, so that no second is skipped.
- Leave two popovers that may follow their button up to 1.5 seconds late when the page moves under them. Settled since.
- Leave the once-a-second rebuild as it is. Narrowing the market list to the markets on the page would save more, at the price of a second list of inputs to keep right.
- Ask for the eight things Portfolio shows as soon as the address is known, before the first connection. Whatever the streams also deliver still waits.
- Accept that a connection which opens late repeats a few requests. Answers are cached for 5 to 60 seconds, so after a longer wait the route refresh reads the balances and the account type once more.
- Show Total Equity only when the balances and the account type are known, on Portfolio and in the strip above it. Until then it shows dashes. A failed read of the type counts as an answer, and the account is then taken as classic, as before.
- Do not hold the total back until every held coin has a price. That was built and measured. The list is fifteen more requests. With slow answers the first total came after 10.5 seconds instead of 3.3, for every account that holds a coin besides USDC. A request for coin prices alone would be the better way, and is left for later.
- Let Back and Forward restore the draft or fill in the holdings, as a click does. The first page load stays as it was, because the watchers cover it. Changed since: it restores as well.
- Restore a draft, or fill in the holdings, only while an optimizer page is open and still shows the account that the draft was read for. Any optimizer page counts, because `/portfolio/optimize/draft` shows the same draft.
- Do not make a unified account with USDC wait for its perps balances. Its total comes from the spot balances alone, and a failed perps read would otherwise hide a total that is known.
- Leave one rare case: the answers about the account are lost when the connection drops, another account is shown meanwhile and the first one is back before the connection. The total then shows dashes until the next change of account or a reload. Settled since.
- Leave another: on a trader's page the perps balances have no stream. When their request fails for good, the total of a classic account shows dashes until a reload, and the strip says they are loading. Before, the total silently lacked them. Settled since: the request is repeated until it is answered.
- Do not start early for a wallet whose browser remembers a subaccount. That subaccount replaces the wallet's own account soon after the connection, and the early requests would be for nothing.
- Keep the mark of an early start when an account is left by signing out. Answers can still arrive for it.
- Store history rows only while the account they belong to is shown. A request number alone does not change with the account. The answer always ends the wait of the tab that asked, whatever account is shown.
- Let a failed lending request fail as a whole, after both of its parts are done, so that the connection repeats it.
- Only before the first connection. In a later outage a page keeps the last account until the connection returns, as before.
- Only on Portfolio, the page this work is about. Other pages ask for the account when they did before.
- Remember which early requests failed and repeat just those when the connection opens. Before, the open connection showed that the network was there.
- After an early start, every account change before the connection clears the account data on every page, because an answer can still arrive for the account that was left.
- Starting even earlier, in the route handler, gave no clear gain at normal speed or on a four times slower CPU. Left out.
- Ask for the chart first, then for the parts of Total Equity: spot, perps, account type, vaults, lending. Four requests run at a time, so the chart and the first three parts go out together.
- While the benchmark picker is closed, keep its options until a market's name changes, compared market by market. An equal number of markets is not proof that they are the same.
- Move the account part of `startup/runtime.cljs` and the picker's market list checks into files of their own. Both files had outgrown the size limit, and an exception would only have postponed the split.

## Validation and acceptance

Run `npm run gates`. Run the portfolio, optimizer, account and routing browser suites with one worker on a development build of this change. Compare text and chart lines of 34 page states of a release build with `092014ab0` on recorded data. Compare idle work, page load and first click with `092014ab0` on release builds with recorded data. Watch the first Total Equity a page shows: only coins that still wait for a price may be missing from it. Count the requests for one account when the WebSocket opens at once, after 7 seconds and after 20 seconds.

## Outcomes & Retrospective

Built on `092014ab0` and not landed. All times are medians from release builds of both, side by side on recorded data at 10 Mbit/s, on a Mac that other work shared. Ratios say more than single values.

Opening Portfolio, before and after. The first two rows are 7 runs each on the finished code while the Mac was calmer. The others are 9 runs each from before the last fixes, which do not touch the Portfolio page:

| Case | Chart | First total | Full total |
| --- | --- | --- | --- |
| Shared link, classic account | 2.41 → 1.87 s | 2.57 → 2.28 s | 3.97 → 3.80 s |
| Own wallet, unified account | 2.21 → 1.72 s | 2.34 → 1.96 s | 3.77 → 3.55 s |
| Shared link, busy Mac | 2.87 → 1.96 s | 3.19 → 2.56 s | 4.69 → 4.41 s |
| Own wallet, busy Mac | 3.13 → 2.06 s | 3.47 → 2.58 s | 5.33 → 5.48 s |
| Shared link, processor four times slower | 3.62 → 2.46 s | 3.95 → 2.72 s | 6.28 → 5.75 s |
| Shared link, connection open after 3 s | 5.11 → 1.84 s | 5.31 → 2.18 s | 5.31 → 3.38 s |

The first total lacks coins that still wait for their price, and the full total has them. The chart and the first total are what got faster. The full total is as early as before, unless the connection is slow. If that takes 7 or 20 seconds to open, the page no longer waits for it: the chart shows after 1.9 instead of 9.6 or 22.5 seconds. In exchange the late connection repeats one or two requests.

- An idle Portfolio page keeps the processor busy for 85 instead of 150 ms per second. With a processor four times slower it is 271 instead of 546 ms, with 11 instead of 44 long tasks in 12 seconds.
- The first click from Trade to Portfolio takes 316 instead of 623 ms and fetches 151 instead of 482 KB.
- The first click on Optimize from Portfolio takes 410 instead of 90 ms, because the optimizer's 325 KB come only then. That is the price of the split. From Trade it is 635 instead of 594 ms, over a direct link 2.36 instead of 2.26 seconds.
- The startup files grew by 2 KB to 831 KB (gzip).
- Text and chart lines of 34 page states match `092014ab0`, six times out of six, once both pages are sent the same last price.

Checks on the finished code:

- `npm run gates`: 38 of 38, with 12,390 tests and 65,052 assertions.
- Browser suites, all of them on a development build with one worker: 367 tests pass, 2 are skipped, 48 fail. 38 of those fail on `092014ab0` as well: 25 of the HyperEVM transfers, 4 of a classic account on a named dex, 3 of the vault screener, 3 of the optimizer (return views, vault funding), 2 of the custom chart range on the vault page and one Vol Range test. The other ten ran while the exchange refused requests. Each of them passes alone, on both builds.
- On the release build: Back after leaving the optimizer early, a blocked optimizer file and a blocked Portfolio file with Retry.
- On development builds only, because it needs saved scenarios: Back from one scenario to another between the two files.

A next step could fetch the optimizer's file once Portfolio has settled. The click would be instant again, and everyone who never opens the optimizer would download it as before.
