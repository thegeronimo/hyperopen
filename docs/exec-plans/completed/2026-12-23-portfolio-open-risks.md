# Portfolio and optimizer: open risks and older problems

## Purpose and scope

Direct maintainer request of December 23: "Commit and address the open risks and older problems". These are the six that were named when the work of `docs/exec-plans/completed/2026-12-22-portfolio-page-performance.md` (`83de36ee3`) was handed over:

1. Two popovers follow their button up to 1.5 seconds late.
2. On another trader's page Total Equity stays "--" until a reload when the request for the perps balances fails for good.
3. One click on Portfolio hung for 30 seconds, once, without a known cause.
4. A direct visit to the optimizer derives the leverage limits from the wrong account value: 7.88 times where 5.00 is right.
5. Eight tests of vaults, funding and staking never ran, because they were nested inside others.
6. One test fails at random, about once in eight full runs.

## Progress

- [x] The two popovers follow their button at once.
- [x] A request about the shown account that failed for good is repeated until it is answered.
- [x] The optimizer fills in the holdings, and derives limits from them, once the value of the account is known.
- [x] The eight tests run. `npm run check` now finds tests nested inside others.
- [x] The random failure is gone at both ends: the test counts its own timers only, and the two tests that left requests behind no longer do.
- [x] Searched for the cause of the one hang. Not found.
- [x] A finished calculation, and the orders planned from it, belong to the account they were made for.
- [x] A calculation waits for the holdings of the account shown.
- [x] Orders, and what follows from them, are only sent for the account that was charged and whose holdings sized them.
- [x] Seven independent reviews, and a check of what the last one led to. Their findings are fixed, or listed below with the reason to leave them.
- [x] A Rerun that gives up because the holdings are not there says so on the page of results.
- [x] Browser checks on the finished code, on development and release builds, and gates.

## Surprises & Discoveries

- The info client tries every request four times, but within about six seconds. The exchange counts requests by the minute. What failed in a rate limit or a short outage failed for good, unless a stream brought it later. A trader's page has no streams for the account, so there it stayed empty: balances, positions of each venue, open orders, fills.
- When the venue list itself failed, no venue was asked for at all.
- What an account is worth takes more answers than its balances. The account type decides how to add up, and every spot token needs a price. Prices come with the full market list. Without one the token counts as nothing, the account looks smaller, and the limits come out higher.
- A token whose own market is not known yet takes the price of a perp of the same name, if there is one. A token called like a big coin then makes the account look far richer than it is.
- The market list is stored in two writes, the token names first. The first version of the watcher did not look at the names. If they were the last thing missing, nothing was filled in for good. The second review found it, no test did.
- One failing venue fails the whole market list, and nothing asked for the list again while an optimizer page was open.
- A watched account's draft (`?spectate=`) came back only once all its holdings were there. An edit made before that would have been saved over it.
- A wallet that had a subaccount selected is shown with its own account until its subaccounts are loaded. If the wallet's own draft came back in that time, it stayed, because only an untouched draft is replaced. The subaccount's draft did not come back, and the next edit was saved over it. That was so at `092014ab0` too, but restoring on the first page load would have made it more frequent. The third review found it.
- Waiting for the subaccounts, the first answer to that, had gaps of its own, which the fourth review found. The page looked like an empty new draft and took edits, and an edit was saved over the wallet's draft, which nobody had seen. Nobody asked for the subaccounts when the shown address did not change, for example from your own trader page to the optimizer, so the page stayed empty. When the subaccounts failed to load at first and came later, the wallet's draft stayed in view for the subaccount.
- The first version of the last fix started the workspace over whenever a subaccount came into view, also after an ordinary switch by hand, and threw a finished calculation away with it. A calculation that was still loading history at that moment went on and finished in the emptied workspace. The fifth review found both.
- That review also made visible what had been so all along: a finished calculation and a staged plan counted for whatever account was shown. Switch the wallet or select a subaccount, and the orders sized from the first account's holdings could be confirmed for the second, without a word. A click-through on `83de36ee3` with a stand-in exchange posts both orders.
- A staged plan that is armed is not rebuilt when a new calculation finishes. A check of the calculation alone would therefore let an old plan through after the new account's own run. The plan has to know its account itself.
- The first version of that check was invisible. The Execution tab shows the message of a refused step only on a halted run, so Confirm looked like a dead button. A click-through showed it, no test did. The tab now says why in every phase, and Arm is disabled with the reason.
- Nor did a calculation ask whether the account had arrived. A saved scenario opened by its link was calculated anew after a second, and a saved draft whenever Run was clicked, from what was there by then. The result then counted as current. With the perps balances 4 seconds late the old build plans to buy BTC for 397 thousand dollars where selling for 79 thousand is right, and the orders can be sent.
- The hook that starts the recalculation of a stale scenario fires when its banner appears or changes, not on every render. A recalculation that is held back has to change the banner when it may start.
- Dropping a late answer about the subaccounts left the Sub-Accounts page loading for good, when the page of that wallet had been left while it was loading.
- Orders are charged to the trading account, and that need not be the account shown. The first check of a plan compared the account shown. Plan with the wallet's own account, select a subaccount, then watch the wallet's own account in Spectate Mode: the plan belongs to the account shown again, and its orders went out for the subaccount. Nothing further down refuses an order in Spectate Mode. The sixth review found this and the next five points.
- The report of a run did not say whose orders it holds. Change the account while orders go out, and the other account's tab showed them. Resume, revert and update then acted on them for that account. The orders of a time-weighted run counted as canceled for the other account and were forgotten, while they went on.
- While the connection is down the data of the account before stay in place, and a calculation took them for those of the account shown now. Its orders could be sent.
- A balance asked for after an order or a referral claim was stored for whichever account was shown by the time it came, and so were the positions of a venue.
- A calculation whose asset list had been cleared since was not judged at all, so its orders could go out for another account.
- A choice to close a holding, made in one account's plan, was carried into the plan of another.
- While the connection is down, changes of account wait, and only the last one was kept. The stream handler and the account handler watch different values. Go from your own account to another one and on to its trader page during an outage, and the last change concerned only the streams: the page kept your own positions. Go through two accounts, and the streams of the first one were never signed off.
- During an outage, answers for an account that was left could stay under another one after switching back and forth. The random account test shows it once it also drops connections.
- The note about whose data the store holds was not enough. While the connection is down, answers that are asked for by ordinary requests still come, and they are stored for whoever is shown. Calculate for your own account, lose the connection, watch another account, open its Execution tab, go back and press Rerun: the note still named your account, and the positions were partly the other one's. In the build of `83de36ee3` the page then buys 300 SOL and sells 355 thousand DOGE, where selling 38 SOL and 45 thousand DOGE is right. The seventh review found it.
- After a run the app asks for the list of open orders. If the account was switched in the meantime, the other account's list was stored for the one shown, and its working orders looked gone. The next run would not have canceled them.
- A plan of another account still offered to close holdings that the plan leaves alone. The buttons did nothing.
- A Rerun that gives up after 20 seconds was silent. The reason was in the state, but only the setup page shows it. Playing the outage in a browser showed it, no test did.
- The note above another account's orders sent the user to the Execution tab once more. That drops the report of the run, and with it Resume and Revert. The check of the last changes found it, and two smaller points in the same changes. The note now sends the user back to that account, where both still work.
- One browser test of the Sub-Accounts page puts its own list of tokens into the page. The live list of the exchange replaced it when it came later, which a busy machine is enough for. The test answers that request itself now.
- The eight nested tests all passed once they ran.
- One browser test clicked "My holdings" for an address whose account data came half from the test and half from the live exchange. When the exchange refused, the test failed. It has all of its own answers now.

## Decision Log

- Repeat in `account/surface_service.cljs`, not in the info client. Only the service knows whether the account is still shown and whether a stream has delivered meanwhile.
- Wait 5, 15, 30 and 60 seconds, then 2 minutes each time, without an end. The first wait covers a short outage, the later ones keep a rate limit from being fed. A hidden page does not ask.
- A change of account stops all repeats.
- Do not repeat the staking summary while the Staking page is open. That page asks for the wallet's own account, and a repeat for a selected subaccount would replace its answer.
- Leave three requests without a repeat: the deposits and withdrawals of Account Activity, funding history and order history. They end as answered with an error in the store. Opening their tab asks again for the last two.
- Keep the rule for the optimizer in one place, `portfolio/optimizer/application/holdings_readiness.cljs`: whether the holdings have arrived, whether they are on their way, and whether a draft can take them over. The watcher, the action, the readiness panel and the universe panel all ask it.
- Always wait for what decides the value of the account: its type, its spot balances, its perps balances and a price for each spot token. Wrong limits that look right are worse than waiting.
- Wait at most 20 seconds, from the moment the account itself has answered, for what only makes the list of assets complete: venues and the names of markets. A venue that never answers would otherwise hold up everything else.
- What the full market list lacks will not come, so it is not waited for.
- An untouched draft is filled once, so it waits for everything. A click on "Load my holdings" in a draft with changes takes what is there as soon as the value is known. Until then the button is dimmed and its tooltip says why. It keeps its label: a saved draft is back half a second after a reload, the account takes one to three, and a button that reads "Loading holdings…" beside it looked as if the draft were about to be replaced.
- Until the full market list is there, only a token's own market tells its price, and only if it has one. An account with a token other than USDC therefore waits for the full list, unless the browser still has one from an earlier visit.
- Ask for the full market list again while an optimizer page is open, with the same waits. A list that had failed before the page was opened counts as well.
- Restore a draft on the first page load as well, as a click does. This replaces the decision of the plan before to leave the first load as it was.
- Restore nothing for a wallet's own account while a saved subaccount may still replace it. Restore once that is settled, also when the subaccounts could not be loaded. That takes 7 seconds when the exchange refuses the request, and about 75 when it never answers. The rule is in `subaccounts/saved_selection.cljs`. The early account requests of the plan before use it too.
- While that is open the page counts as loading and takes no input. Any edit would replace a saved draft that nobody has seen. The wait is noted in the state, because only effects can ask the browser what it remembers, and it asks for the subaccounts itself.
- When the subaccounts could only be loaded after the wallet's own draft was back, that draft makes way for the one of the subaccount, provided it is saved as it is. The scenario and the last calculation go with it, as with "New scenario". An unsaved draft stays: an edit younger than 0.8 seconds goes to the subaccount then, as before.
- That holds only for a list that comes late, for the wallet's own trading account, and on every page except the one that shows a scenario or a result. On any other change of account the workspace stays.
- A subaccount or wallet chosen by hand takes the draft in view along, as before, and the next edit is saved for the account now shown. Whether the draft should change with the account is for the maintainer to decide.
- A finished calculation is current, can be saved with a scenario and can be executed only while the account is shown that it was made for. The rule is in `application/run_identity.cljs`. The page says so in a banner of its own and does not calculate anew by itself, so that the result is still there when its account comes back. Without a shown account nothing is judged.
- Plan, report and every order still working note the account they belong to. One function, `send-refusal` in `application/execution_account.cljs`, decides for confirm, arm, resume, revert, update and "Re-stage smaller" whether anything may be sent: changes are allowed now, the orders followed up were charged to the account traded now, and the plan was sized from its holdings. A plan notes the account its calculation was made for, not the one shown. What notes no account is not judged.
- Revert, resume and update do not ask whether the recommendation is out of date. Unwinding must stay possible.
- "Re-stage smaller" is refused for another account's orders too, although it sends nothing. The smaller plan could not be sent either. The tab says why, above the buttons.
- Orders still working of another account stay remembered, and are canceled before the next run of their own account.
- Opening the Execution tab again plans from the last calculation. Until a Rerun that is still the one for the first account, and Arm stays disabled. No choice made in one account's plan passes to another's: neither which holding to close nor which type of order to use.
- The store notes whose account data are on their way or there (`:account-data-for`), from the moment the data of the account before are cleared. Data of another account count as not there. The numbers on the pages stay as they were during an outage.
- When the account shown changes while the connection is down, the store notes that its data belong to nobody known. Nothing counts as there until the connection is back and the account is loaded anew, not even after going back to the first account. The alternative, to empty the account's data on every switch during an outage, would blank the pages for as long as it lasts.
- An answer about balances, positions or open orders is stored only while its account is the one shown.
- A holding can only be closed in a plan of the account shown. The box that closes all that the allocation leaves out is off as well, with the reason. Its setting would contradict the plan on screen otherwise.
- A calculation that has loaded its history goes on only while it is still the one in the progress state.
- A calculation waits until the holdings of the account shown are there, whoever started it. The rule sits in `application/pipeline_workflow.cljs` in front of every step that leads to the worker, so a change of account while the history is loading is covered as well.
- After 20 seconds it goes on without the venues and names that are still missing, as it always did, and later runs do not wait for them again. It does not go on while the value of the account is unknown, or a venue has not answered that an asset of the draft belongs to: its orders would be wrong. It ends with "Holdings are still loading for this account." instead. A venue that is no longer listed does not count, since nobody asks for it.
- The recalculation of a stale scenario does not start before that is known. The banner says so and starts it once it is.
- A Rerun that ended for want of the holdings leaves a banner on the page of its scenario until they are there. Other failures of a Rerun stay as they were on that page: it says nothing about them.
- Ask for the subaccounts of such a wallet as soon as its address is known, on every page. The restore would otherwise wait for the WebSocket, for good when that never connects. The answer is kept for five seconds, so the request on connection usually costs nothing more. On the Portfolio page the subaccount's own requests now start before the connection too, as they do for a wallet.
- Drop an answer about the subaccounts of a wallet that is no longer shown, and note with a failure whose list it was. The rule above could otherwise take one wallet's failure for the other's. A dropped answer ends the loading state, so that the page asks again.
- After an outage tell each handler one change, from the value it last heard to the latest, and load the shown account anew. Both can be the same account. Its streams then stay as they are.
- Drafts already saved with wrong limits are restored as they are. "Load my holdings" sets them right, except that the largest weight of one asset only ever goes up.
- Leave a limit of the same kind: a subaccount's scenario opened by its link can be calculated for the wallet's own account, while the list of subaccounts is not there yet. The page then says that the result is not for this account, and Rerun calculates it anew.
- Leave an older limit, which the third review confirmed: when the account is switched after an automatic fill, the draft keeps the assets and limits of the account before.
- Leave another older limit: a token that has no market in the full list still takes the price of a perp of the same name.
- Leave these older problems of the optimizer, which the sixth review found, for the maintainer to decide:
  - After a finished run the Execution tab, opened again, plans the same orders once more. Confirming them buys everything twice.
  - An asset removed from the draft while a calculation runs is still in its result, and its orders are bought.
  - Leave a saved scenario while its calculation runs, and the answer is dropped. "Running" then stays, and Rerun is disabled until a new scenario or a reload.
  - Open a saved scenario while a new draft is being calculated, and the draft's result counts as the scenario's.
  - A recalculation that starts by itself and fails starts again with every price move.
  - When the list of subaccounts fails on Refresh and an edit follows, the subaccount's draft is saved over the wallet's.
- And these, from the seventh:
  - Open the Execution tab again while orders are going out, then press Arm and Confirm: the orders already sent are planned and sent once more.
  - A saved scenario that finishes while another draft is open puts its list of assets into that draft.
  - Fills that arrive late after a switch are merged into the next account's list.
  - After a switch while orders go out, the first account's Resume and Revert are gone once the other account's Execution tab was opened. A cancel of an order can go out for the wrong account, and the exchange refuses it.
  - Orders planned for a subaccount could go out without their own Arm and Confirm, when the trading key is unlocked for the orders of another account. Whether the dialog for that prevents it has not been checked.
- Two things nobody has checked: the USDC shown as available for a deposit into a vault is not tied to an account, and the automatic top-up of a position's margin finds the position by market and size, not by account.

## Validation and acceptance

Run `npm run gates`. Run the portfolio, optimizer, account and routing browser suites with one worker on a development build. On release builds with recorded data, beside `83de36ee3`: open the optimizer by a direct link with each part of the account late, refused or never answering; open a trader's page during an outage; reload a watched account's draft; compare the text and chart lines of 34 page states. With a stand-in exchange: plan orders, then change the account before confirming them, while they go out, and after one was refused.

## Outcomes & Retrospective

Release builds side by side with recorded data, `83de36ee3` against this work:

| Direct link to the optimizer | Gross limit before | after | Filled in before | after |
|---|---|---|---|---|
| nothing late | 7.88 | 5.00 | 0.7 s | 1.1 s |
| account type 3 s late | 7.88 | 5.00 | 0.6 s | 3.6 s |
| spot balances 3 s late | 7.88 | 5.00 | 0.6 s | 3.4 s |
| perps balances 3 s late | 2.00, one asset of three | 5.00 | 0.7 s | 3.4 s |
| one venue 4 s late | 6.66, two assets | 5.00 | 0.6 s | 4.9 s |
| one venue never | 6.66, two assets | 4.21, two assets | 0.6 s | 20.6 s |
| account type refused for 9 s | 7.88 | 5.00 | 0.7 s | 11.8 s |
| market lists refused for 14 s | 7.88 | 5.00 | 0.7 s | 27.9 s |

A saved scenario opened by its link, one part of the account 4 seconds late, and the orders planned from it:

| Late | Orders before | Orders after |
|---|---|---|
| nothing | buy CRCL $278k, buy ZEC $237k, sell BTC $79k, limit 7.89 | sell BTC $225k, buy CRCL $133k, buy ZEC $92k, limit 5.00 |
| perps balances | buy BTC $397k, buy ZEC $397k, buy CRCL $278k | the same |
| one venue | buy CRCL $397k, buy ZEC $237k, sell BTC $79k | the same |

Orders planned with account A, clicked through with a stand-in exchange:

| Then | Posted before | Posted after |
|---|---|---|
| the wallet switches to B, Arm and Confirm | both, for B | nothing, Arm is disabled with the reason |
| B also watches A in Spectate Mode, Arm and Confirm | both, for B | nothing, Arm is disabled with the reason |
| one of two orders was refused, the wallet switches to B, Resume | the refused one, for B | nothing. Back on A the button sends it |
| the connection drops, A watches B and comes back, Rerun, Arm and Confirm | buy 300 SOL and sell 355k DOGE, for A | sell 38 SOL and 45k DOGE, for A, which is right |
| no switch | both, for A | both, for A |

- The price is time. With answers after 60 ms the holdings appear after 0.85 s instead of 0.41 s, with answers after 250 ms after 2.3 s instead of 0.46 s. Live, seven first visits took 3.6 to 4.3 s. An eighth fell into a rate limit and had filled in nothing after 15 s. While the exchange refuses the market lists, an account with tokens waits.
- The repeats cost requests while the exchange refuses everything. An open Portfolio page then sends 501 in five minutes instead of 375, a trader's page 540 instead of 380. The difference falls into the first four minutes, after that the rate is the same. Most of them are the market list, which was asked for without a pause before, too, and alone comes to more than the exchange allows per minute. Pages do recover from a refusal, which suggests that refused requests hardly count. That has not been checked. A click on Order History waits as long as before for its turn (11 and 3 seconds in two runs of each build). The deposits and withdrawals of Account Activity wait for longer than two and a half minutes, in every build.
- A trader's page opened during an outage of 12 seconds: before, "--" for good and incomplete tables. Now the right total 13 seconds after the start, and all four tables as on a normal load.
- A wallet with a selected subaccount and a draft for each: before, the page showed the wallet's draft, and one edit replaced the subaccount's. Now each account keeps its own, on a first visit, after a reload, and when the subaccount is gone or its list is refused. That is about drafts that come back by themselves. A switch by hand takes the draft in view along, as before, and the next edit replaces the one of the account now shown.
- The same in three rarer orders. Clicks and typing while the list was five seconds late changed nothing. With the list refused for nine seconds the page showed the wallet's draft after 6.7 seconds and the subaccount's after 10.6. From the own trader page to the optimizer the subaccount's draft was there after 0.2 seconds. In the first two the old build saved the next edit over the subaccount's draft. In the third it stayed on the wallet's own account and draft.
- 34 of 34 recorded states of the Portfolio page are the same as before. The start-up files grow by 1.5 KB to 832 KB compressed, the optimizer's own file by 2.7 KB to 335 KB.
- 259 mistakes planted one at a time in the new rules, 40 of them by the reviewer: the tests notice every one. Fourteen were not noticed at first and have a test now. Most were planted before the last small changes to the Execution tab and the page of results. In 19,000 random orders of connecting, disconnecting and changing the account, no account waited for good, and no data of another one counted.
- The hang: 116 random walks with 812 clicks and page changes on the finished `83de36ee3`, and about 125 repeats of the original steps, none stuck. The longest pause was half a second. The system logs of that minute show a locked Mac with the display off, no memory pressure, no crash. A search of about 200 loops found none that can run for ever on these two pages. Functions that call themselves were only checked roughly, and `wallet`, `vaults`, `asset_selector` and `api` only glanced at. The cause stays unknown.
- Browser suites, one worker, on a development build: 377 of 415 tests pass. The other 38 fail on `092014ab0` too and are listed in the plan before. Six of the 377 failed while the exchange was refusing requests and passed when repeated alone, one of them only the second time. The optimizer group ran on the finished code, the others before the last small changes, which touch only the Execution tab and the page of results.
- `npm run gates`: 40 of 40 pass, with 12,496 tests, 66,430 assertions and 185 node tests.
