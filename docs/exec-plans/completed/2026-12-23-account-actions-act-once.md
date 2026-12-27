# Account actions act once

## Purpose and scope

Direct maintainer request of December 23: "addressed the older bug that can send order twice. In fact, audit the whole code base. Actions regarding accounts should be idempotent."

A user decides something once. It must then happen at most once, and on the account it was decided for, whatever else happens: a second click, a dialog closed and opened again, an answer that never arrives, a tab opened again, a switch of account in between.

Covered: every request that changes an account. Orders, closing, margin, take profit and stop loss, the optimizer's execution and vault funding, Vol Range and strategies, deposits, withdrawals, transfers, sends, repay, vaults, staking, subaccounts, Earn, outcome merge, referrals, API wallets and the open-order safety timer.

## Progress

- [x] Audit of every place that sends. Three independent readers and the main session, findings below.
- [x] The repeats played in a browser against a stand-in exchange that keeps the nonce rule.
- [x] Sending itself is safe to repeat: the same signed request is posted again, never a new one.
- [x] One guard around every effect that acts without a wallet prompt, and a test that fails when a new sending effect is not classified.
- [x] The optimizer sends a recommendation once.
- [x] Ticket, close, margin, take profit and stop loss.
- [x] Vaults, staking, subaccounts, outcome merge.
- [x] Funding and Earn.
- [x] Replay after unlocking, and the question before an order.
- [x] Automatic and batch margin top-ups.
- [x] Strategies: the exit closes only what the run opened, on the account of the run.
- [x] A test for each repeat, planted mistakes, independent review.
- [x] Browser click-throughs and gates.

## How sending works now

The exchange remembers the 100 highest nonces of each signer and refuses one it has seen: "Invalid nonce: duplicate nonce N". The same signed request can therefore be posted again without acting twice. A request that is signed again gets a new nonce and acts again.

1. An answer is definite or it is not. A first post has a definite answer when it is JSON with a 2xx status, or a 4xx refusal. Not definite: a failed fetch, a 5xx, an unreadable body, no answer in time, "duplicate nonce". Once a post was lost, only "ok" is definite: every refusal of a later post may be the exchange refusing the repeat of a request that it carried out.
2. Without a definite answer the same signed request is posted again. Orders carry an expiry and are repeated until it has passed, requests signed by the wallet carry none and are repeated for 15 seconds.
3. A new signature is only made when the first and only post was refused for a nonce that is not a duplicate. Cancels and the open-order safety timer do no harm when they arrive twice, so they are signed again after a duplicate nonce too.
4. What is still not known at the end is reported as such, "may have gone through", and the account is read again.
5. Of two requests that set the same value, leverage, the name of a subaccount or the open-order safety timer, only the newer one is repeated.
6. The wallet may show two prompts for the same request. The first signature that is approved is sent, every other one is dropped. A request without a clear answer keeps its signature, and the same request pressed again posts that one.
7. Effects that act without a wallet prompt pass one guard (`runtime/account_requests.cljs`). It notes in the store, outside any dialog, that a request of this kind about this subject is on its way for this account. Until its own answer comes, or for 120 seconds without one, a second one does nothing. Where the form stays filled in, the note is kept after the answer (rule 8). An effect that breaks off while it shows the answer counts as one whose outcome nobody knows. The longest chain, leverage, margin mode and order, takes 105.
8. The ticket, the close dialog, the TP/SL dialog and the Repay button can stay filled in after an answer. For them clicks that follow each other within half a second are one press, however long they go on and also when the answer comes in between. At the third click after the answer the page says how to send another one like the last, unless it still has to say what the answer was. After a refusal only the half second after the answer counts: nothing was carried out, and nobody may be locked out of closing a position. An order whose take profit and stop loss would only wait for it counts as refused when it was itself. Whoever has changed the order in the ticket or the close dialog, its size, price, side, kind, leverage or margin mode, asks for another one, and that goes out at once.
9. After an order, a TP/SL or a margin change whose outcome nobody knows, the next press for the same asset and direction says so and sends nothing. The first press after a pause of half a second sends, whatever the form says by then. Nobody is locked out of closing a position.
10. A dialog, a question ("Submit this order?") and a request that waits for the passkey carry the account they were opened for. After a switch of account they send nothing and say why. A dialog opened before a wallet was connected belongs to the first account it is used with, for good. A deposit dialog belongs to the wallet, because a deposit goes from the wallet to its main account whichever subaccount is selected.
11. An answer is shown in the ticket or dialog that asked, as long as that one still shows the same market or position and the same account. A dialog that shows another asset by then is left alone. What no dialog shows any more, and every outcome that nobody knows, is told by a notice that stays until it is closed.
12. A wallet has one deposit at a time. Only a rejection, a transaction undone on chain, or one of the codes 4001, 4100, 4200, -32601 and -32602 says that nothing was sent. What a wallet answers without the user is waited for for 15 seconds, a quote for 20, a question to the user without a limit.
13. After a transfer to a subaccount or a new subaccount the next one waits until the list has been read again, for 5 seconds at most.
14. While the wallet or the passkey is asked for the trading key or an API wallet, the same button does nothing more. Only the answer to the latest question counts. One that comes after a switch of account changes nothing for the other account, and one about an API wallet changes no other dialog than the one that asked.
15. A key that is held down is one press. The page drops the repeats of a held Enter key before any dialog or button hears them (`ui/held_key.cljs`), except where text with several lines is written.
16. A cancelled row leaves its list, and the next one moves under the pointer. For half a second after the cancel of an order a click on "Cancel" of another order does nothing, so a double click cancels one order, and whoever clicks on sees one after the other go. A TWAP and a Vol Range ladder stay in their list until the exchange tells that they are gone, and people click until they go. There the time counts from the moment the rows move (`account/moved_rows.cljs`), whoever tells it: the live list, the answer to a cancel, a background check or another tab. The card of a ladder also moves when one needs attention and goes to the top. A click within half a second of it may have been meant for the row that left, and so may every further one in the same place. A click on yet another row is meant for that one, and while no row has moved each click counts. The first row of a list that was empty has moved nothing and can be cancelled at once. The focus goes with the row that leaves and does not pass to the next one.

## Surprises & Discoveries

Played in a browser on `9905ef8b8`:

| What was done | What went out |
|---|---|
| Place Order pressed twice before the page is redrawn | two orders |
| Close Short pressed twice | two closes of the full size |
| Take profit pressed twice, or the dialog closed and opened again | two orders |
| Answer lost, page says "Failed to fetch", pressed again | two orders |
| One press, answer "duplicate nonce" because the browser delivered the request twice | two orders |
| Optimizer: Execution opened again after a finished run, Arm, Confirm | the whole plan a second time |

Played with the other dialogs, requests that the exchange would have carried out:

| Dialog | Pressed twice | Closed, opened, pressed again | Answer lost, pressed again |
|---|---|---|---|
| Earn supply | 2 | 2 | 2 |
| Transfer to a subaccount | 2 | 2 | 1 |
| Vault deposit | 2 | 2 | 2 |
| Vault withdrawal | 2 | not played | 2 |
| Transfer to staking | 2 | 1 | 2 |
| Perps to spot | 1 | 2 | 2 |
| Withdrawal to the wallet | 2 | 2 | 2 |
| Margin | 2 | 2 | 2 |

Found by reading:

- Everywhere the flag "being sent" is saved, and in most places nobody looks at it. A button that is drawn as disabled does not stop a click that comes before the redraw.
- The flag lives in the dialog. Closing and opening the dialog replaces it.
- A lost answer, a 502 and a 429 look like a refusal. The form stays filled in and ready.
- The answer of one request closes or frees the dialog of another.
- The transfer between subaccounts has no flag at all. Two clicks at any speed move the amount twice.
- The vault transfer never tells how it ended: the running app registers it without a message.
- "Fix liq. risks" can be applied again until the account's next update, also for positions that were unticked.
- After a confirmed swap a failed bridge step of a USDT deposit starts over with a new swap.
- A deposit whose transaction is slow is reported as failed, and its hash is thrown away.
- The Sunday exit of a strategy closes every position that the account holds in the strategy's markets, also when the strategy never opened one, and also in builds where placing is switched off.
- A strategy whose account is changed during a run closes positions on the new account and leaves those on the old one open.
- With a subaccount selected, Send, Withdraw and the vault transfer show the balance of the subaccount and spend the one of the main account.
- A swap from USDT that brings less than 5 USDC sent that to the bridge, which keeps such deposits without crediting them.

Found by the independent review of the finished order path and optimizer, each shown with a failing test:

1. After a reload the open orders of the account are unknown for a while. The optimizer took that for "none" and sent the plan on top of its own resting orders. A running TWAP of an earlier run was not asked about either.
2. Trading was locked, or the signing code could not be loaded: nothing left the page, yet the orders of the optimizer counted as "may have been placed" and could not be resumed.
3. A double click got past the question that follows an unconfirmed request, because the first click asked and the second one was the answer.
4. The guard held the optimizer's run until its scenario was written. A press in the meantime was lost and the tab went on saying that it sends. A write that never ended stopped every later run of the page.
5. While the connection is broken a cancelled order stayed hidden for up to 20 seconds although it was live.
6. A cancel that went through, lost its answer and was repeated was reported as failed, and the order stayed in the list.
7. A TP/SL of which one leg was refused stayed filled in, and the second click sent the accepted leg again.
8. A late refusal of a trading key that had been replaced deleted the new key.
9. A late answer closed a reopened dialog in which other values had been typed. A copy of a scenario did not know that its recommendation had been sent.

Found by the review of the other dialogs, the margin top-ups, the strategies and the optimizer's vault funding:

1. An order of a strategy without an answer was counted as filled in full, a close without one as not made. The Sunday exit could then sell the user's own positions.
2. Entry orders of a strategy still left after a pause that was not stored yet, and after a switch to paper mode. Flatten could end a run while an entry order was on its way. A trim could sell slightly more than was bought.
3. The guard kept notes per selected subaccount, also for requests that the main account makes. Selecting another subaccount let the same vault transfer out again.
4. "Plan again" in the optimizer's vault funding deposited the same new cash a second time. A withdrawal whose outcome nobody knows did not hold back the deposits that need its cash. Transfers that never left were called unknown, and an error in the reload afterwards turned a finished run into a failed one.
5. A refused top-up hid its position from the panel. Switching automatic top-ups off did not stop the one that was pending.
6. The next transfer to the same subaccount waited for the list for up to 80 seconds.
7. An older name of a subaccount could win over a newer one, and an old staking failure was shown in a form that was opened since.

Found by the review of funding and Earn:

1. A dialog opened before a wallet was connected belonged to nobody. Filled in with one account and used after a switch, it acted on the other one.
2. The HYPE top-up for gas was offered and sent again after the dialog was closed and opened.
3. A wallet that never answered a read, or a quote that never came, blocked every later deposit until the page was reloaded.
4. Refusals that a wallet gives before it asks the user counted as unclear and blocked transfers from HyperEVM until a reload. A rejection in the wallet was headed "not confirmed".
5. A late answer landed in the same dialog while it showed another asset.
6. A double click on Repay sent two requests. A tab pressed in the Earn dialog while the wallet was locked took the account off it.
7. A deposit dialog that was opened before the saved subaccount was selected refused to send.

Found by the third review, which read every part again in its final form and played it with random users:

Dialogs, cancels and funding:

1. A double click on "Cancel" in the list of open orders cancelled the order below as well, because the rows move up. On the chart the label of a neighbour did the same.
2. The "x" of an order on the chart worked once. After a press that could not cancel, because trading was not enabled or was locked, it was dead and said nothing.
3. The question "Cancel all" stayed open while the app selected the saved subaccount. The cancels then went out for the other account, and the page said that the orders were gone.
4. A TP/SL or margin dialog in which a value was changed while its request was on the way stayed open after a success, ready to send all of it again.
5. A transfer opened before the wallet was connected showed the balance of the saved subaccount and moved money of the main account.
6. A balance that could not be read before a swap counted as 0, so USDC that was in the wallet before was deposited too. 5 USDT could be swapped but not deposited afterwards.

Optimizer:

7. A token that the account holds is "HYPE" in the plan and "@107" at the exchange. Its open orders, TWAPs and fills were not recognised, and its order was priced from the book of the perp with the same name. Without its market in the catalogue it would have been sent as that perp.
8. After a reload a running TWAP of an earlier run was overlooked when the new plan had no order for its asset.
9. After a Resume the notice and the counters told of the last attempt only: "all orders filled" while an order was resting or had no answer. Revert was gone when the Resume sent nothing, and otherwise undid only what the last attempt filled.
10. A browser that refuses to give a lock could not send a plan at all.
11. A plan that was staged in Spectate Mode stayed blocked after it had ended.

Strategies:

12. Flatten stopped with positions still open and said that it was done, when the part of the run was closed before the rest.
13. The result of a weekend was wrong when the account had 2,000 or more fills since its start.

The optimizer's vault funding:

14. A plan went out by holdings that could be minutes old. After the same transfers had been made in a second tab or on the vault page, the money moved twice.
15. After a withdrawal without an answer "Plan again" took out more than wanted. The amount was empty, and nothing said that the cash of that withdrawal had still to be put in.
16. An amount typed while the passkey was asked for went out without another press.
17. Found with random users in one and two tabs: "Send" worked on the screen of a finished run and sent a new plan, and "Plan again" did not notice that another tab had carried out the plan.

Found only in the running app:

- The check of the vault holdings right before the first transfer failed every time, so vault funding would have sent nothing at all. Its request carried a bare JavaScript symbol as its key, and the request client writes keys as text, which a symbol refuses. Every unit test replaced that read. `api/fresh_reads_test` now runs all reads that decide about sending through the app's own request client.
- The deposits and the weekend of a strategy had only been played with stand-ins for the wallet, the storage and the locks. Played in a browser they do what they should, the table is under Validation.
- 25 of the 27 browser tests of the HyperEVM transfers had failed since `25e78e0d5`, whatever the page did, because their data did not answer one read that was new then (`activeAssetData`). With its recorded answer they pass on `9905ef8b8` and now. Two of them and one of a Vol Range ladder expected what has been changed on purpose since: an amount without separators, a longer page, a longer note.

Found by the last check of the corrections, by the reviewer of the third part, and by the full test run:

1. A Flatten that was interrupted, by closing the page or by a computer that sleeps, went on whenever the page was opened again. A day later it closed what the user had bought in between.
2. When somebody made a smaller deposit into a vault of the plan by hand, the sheet took it for the planned one. A retry that was stopped denied the transfers that had gone out before: "Not sent" above rows that were done.
3. The amount that "Plan again" had filled in vanished every minute, while the vault holdings were read again. A retry that followed the unlocking showed an error when its run had been left in the meantime.
4. The exchange keeps the latest 10,000 fills of an account. On a busier account the fills of a strategy's orders could be missing without a sign, and an order without a fill counts as one that did nothing.
5. The card of a cancelled Vol Range ladder leaves the list and the next one takes its place. With a quick answer the second click of a double click cancelled that ladder too.
6. Eight older unit tests took their stand-in for the request client away only after the next test had begun, which then kept it for the rest of the run.

Found by the same reviewer, who then let the computer sleep in the middle of each action:

1. Requests that one press sends one after another went on after a night asleep, although the account had only been read before the first of them. The second order of an optimizer run went out although its trader had made that trade on another device, 6 ETH instead of 3. The last deposit of the vault funding was made again, 4,000 instead of 2,000. The order behind a change of leverage in the ticket did the same.
2. So did the closing passes of a strategy. A Flatten closed on the next day what had been opened since, and Sunday's exit skipped the question that is due after a day.
3. "Press Flatten again to close what is still open." stayed in the mailbox after everything was closed.
4. A press on Flatten right after waking did nothing, because the request from before still counted.
5. With 10,000 or more fills since an unanswered order the exit tried again every 20 seconds without an end, and the mailbox offered nothing that helps.
6. After a withdrawal without an answer that was never made, one made by hand counted as the planned one in full. "Plan again" then offered more cash than had come out.

Found while reading the list of all effects once more, and then played in a browser:

1. A double click on "Enable Trading" or on the confirmation of an API wallet asked the wallet twice and approved two keys.
2. A double click on a referral code or on "Claim rewards" sent two requests. The exchange refused the second one, so the success was followed by "Claim rewards failed". Renaming a subaccount did the same. A repeat does no harm there, which is why the audit had passed them.
3. The questions to the wallet were counted anew for each account. When the account was switched while the wallet still asked about the trading key, a late approval for the first account passed for the one that the second account was waiting for. Trading then counted as enabled for the second account, whose key nobody had approved.
4. The removal of a trading key that was answered after a switch disabled trading of the other account.

Found by the last check, of everything that was new by then:

1. When a wallet reported the same account again while it asked about the trading key, the answer was dropped. After a second press on "Connect" it asked twice, and the first approval was lost.
2. Changing "Lock trading with passkey" while the wallet asked for the approval left trading blocked until a reload.
3. A late answer about an API wallet closed the dialog that was open by then and wiped the key it showed.
4. A computer that slept after an update had cancelled the old order: the new one was held back, and the page did not say that the old one was gone.
5. An entry of a strategy that had been slept through went on as "Holding" and ended on Sunday as a weekend with a result of 0, without a message.
6. Three or more replays at once could hold up the closing of a strategy's positions for half an hour, because they share its budget of requests and it is served in order. With the limit of five minutes its passes were then turned away one after the other.
7. An order that was pressed while trading was locked went out however late the passkey was answered.
8. "Pause new orders", pressed while an update cancelled the old order, held the new one back and did not say that the old one was gone.

Found at the very end, first by a story in which a vault dialog was opened again and sent twice, then by a review of the rule about clicks:

1. The half second in which a second click belongs to the first began with the press. When the answer took longer, it was over by then. Somebody who clicked every 0.3 seconds until the answer showed sent a second order from the ticket or the close dialog 0.2 seconds after the first answer.
2. A key that is held down clicks the focused button about 30 times a second. Enter held for three seconds on "Close Short" sent 70 closes on `9905ef8b8`. Held on "Send" of a transfer to a subaccount it sent 23.
3. An order at another price or size that was pressed within half a second of the answer was dropped without a word. The first form of the new rule did that.
4. A click on "Cancel" every 0.3 seconds, or Enter held there, cancelled 7 of 8 orders in about 2.5 seconds, because each time the next row moved up. A click on "Terminate" every 0.3 seconds ended all of five TWAPs within four seconds.
5. When showing an answer failed, a carried out order was taken for a refused one, and a repayment was called failed.

Found by the looks at those last corrections. None of it let one press send two orders:

1. The row of a TWAP goes when the live list says so. When that took longer than half a second, a click just after it ended the next TWAP.
2. The same order at another leverage or with isolated margin was dropped when it was pressed within half a second of the answer.
3. Clicks on several TWAPs or ladders one after the other ended only the first, also when no row had moved. A TWAP that the exchange refused to end could not be tried again while somebody clicked on.
4. The hint about sending another order took the place of the reason why a take profit had been refused. It also appeared after a refusal, when the legs of the refused order were reported as waiting.
5. After a repayment without an answer, clicking on signed a new one every half second.
6. The card of a ladder can leave long after its cancel, when that one got no answer and a background check finds the ladder closed. A click just after it cancelled the next one. Now every write of ladders to the store passes one function, which notes when the cards or their order change.
7. A TWAP that the list still names, but as finished, leaves the table too. That did not count as a move of the rows.
8. A refused order was called "partially placed" when its take profit and stop loss were reported as waiting for it.
9. The first ladder or TWAP of an empty list counted as a move of the rows, so a cancel within half a second of placing it was dropped. The browser suite found this one.
10. A ladder of another account counted as a card of the list, so an answer about it, or the first ladder after a switch of account, held up a click for half a second. The page and the rule now ask the same function which ladders are shown.

## Decision Log

- Post the same signed request again instead of asking the exchange whether it arrived. The nonce rule makes it exact, and it needs no client order id on manual orders.
- After a lost post any refusal counts as not known, not only a nonce error. A random test of all scripts of answers found a request that was carried out, lost its answer and was then refused for lack of margin, because it had used the margin up itself.
- Of two wallet prompts for one request the first approved signature counts, not the newest prompt. The user approves what is on top, and which one that is depends on the wallet.
- The guard sits where effects are registered, not in each dialog. Dialogs come and go. Two tests keep the list complete: one compares it with the registered effects, the other searches the source for every place that sends.
- The sending path of Vol Range and strategies writes each attempt to its journal and never repeats on its own. It stays as it is, with one change: "duplicate nonce" was taken as proof that nothing was placed and now counts as not known.
- A press is told apart by asset, side and reduce-only, not by price and size: pressing again computes those anew, so a repeat of a market order never looks identical.
- Clicks that follow each other within half a second are one press. The time counts from the answer, and once something was carried out every click that was held back moves it along. A longer fixed rest was rejected: it would swallow quick deliberate orders.
- Whether a click asks for another order is read from what the user has filled in, not from the request. A size in percent, a size in dollars and the price of a market order follow the market, so two requests of the same press differ.
- The account is pinned where the request is kept (the stored question, the unlock effect), not in the request, whose exact keys a contract fixes.
- Top-ups from the batch panel and automatic ones do not ask again. They wait until the account data are newer than the last moment at which the earlier request could be carried out, and work the amount out from those data.
- The optimizer compares the held sizes with the ones the plan was worked out from, on the page and once more with a fresh read right before the first order. Resting, time-weighted and unanswered orders leave the held size unchanged, so the note that a recommendation was sent stays the first line of defense.
- After a margin request whose outcome nobody knows only the dialog asks. Whoever adds margin from outside it is held back by the note of the top-up, which is more exact: it ends once the account data are newer.
- An automatic top-up follows only an order that has made the position larger, on the account that sent the order. Without the size before the order or the account none is sent.
- A run of a strategy keeps the account on which its entry was approved. Its exit closes at most what the run opened, at most what is there, and nothing when the position runs the other way. Flatten still closes everything in the strategy's markets, and its text says so.
- A strategy writes only the fields it changed and reads the stored settings again before an entry leaves, because a second tab may have paused or removed it in between.
- Right before the first order the optimizer asks the exchange for the open orders and running TWAPs of the account, cancels what earlier runs left, and only then checks the holdings. It sends nothing when an answer is missing, or when there are orders on the plan's assets that the tab had not shown when the trader confirmed.
- The question after an unconfirmed request is asked once and stays. Clicks within half a second of it, or of each other, belong to the press that was asked, the first one after a pause sends. It has no age limit: whether the request went through is as unknown after an hour as after a second.
- Every step before the first post is marked as not sent where it fails. Nothing after the post is, so an error while the answer is being processed never makes an accepted order look unsent.
- A run of the optimizer is over when its orders are settled. Its scenario is written after that, one run after the other, so that no write overwrites the ledger of another.
- Runs of the optimizer on one account are held apart between tabs with a lock. The tab that comes second asks the exchange after the first one is done, sees its orders and sends nothing on top.
- A replacement and a revert do not ask for the open orders. The first cancels the order it replaces and stops when that one is gone. The second only undoes fills.
- A copy of a scenario starts without the runs of the original, as before. The question about open orders and the comparison of the holdings protect it.
- Requests that the main account makes, vault transfers, transfers to subaccounts, new subaccounts and deposits, are noted for the main account. All others are noted for the account they act on.
- What an unanswered strategy order did is read from the fills of the account once its time limit has passed. A fill names the client order id of its order: checked on 2,615 fills of public accounts. When the fills cannot be read in full nothing is closed, and the mailbox says so.
- Flatten waits as long as an entry order could still be carried out. Waiting does not use up one of its passes.
- An order that had left the book before its cancel arrived is reported as gone, not as cancelled and not as a failure, because it may have been filled. A cancel without an answer shows the order again after 2.5 seconds.
- When the exchange takes one leg of a TP/SL and refuses the other, the dialog keeps only the refused one.
- A top-up is noted when it is sent and nowhere before. The note is taken back when it is certain that nothing was added, and the note of the top-up before it comes back.
- Switching automatic top-ups off ends the pending ones. Switching them on again does not make up for them.
- Vault funding sends for one account from one tab at a time. Right before the first transfer it reads the holdings again and compares them with those the plan was worked out from. When they differ it sends nothing and shows a new plan. Without the holdings nothing can be sent.
- What a position is worth moves with the market, so holdings are compared with a tolerance of 1% of the position or half the transfer, whichever is larger. A deposit shows exactly, because it restarts the lock-up. A repeated withdrawal of less than 1% of a position is not recognised.
- "Plan again" fills in the cash that the last plan has not put into a vault yet: its new cash and what its own withdrawals took out, less what is in the vaults since, whoever deposited it. What cannot be told is counted so that rather too little is filled in than too much, and the sheet names it. Nobody knows what the cash of a withdrawal made elsewhere was meant for, so that is not counted.
- A deposit made elsewhere counts as the planned one unless it was clearly smaller. A smaller one counts with the most that it can have brought. The market may have moved the position by up to 5% in that time.
- While the holdings are read again, which happens every minute, the ones on hand count. Only after the end of a run they do not, until they have been read since.
- "Done" and a reload forget what the last plan had left.
- After the passkey only the plan that was pressed goes out. When the amount or the plan has changed by then, the sheet asks for another press.
- What a run of the optimizer did is judged over all its attempts. An order that an earlier attempt dealt with keeps its data after a Resume, so the notice, the counters, the list of working orders and Revert speak of the whole run. Revert undoes everything the run filled.
- An asset is named as the exchange names it, a token by its pair. A token never falls back to the market or the book of the perp with the same name.
- A browser that refuses a lock counts as one without locks: the optimizer then holds runs apart within the tab only, and the question about open orders and the comparison of the holdings remain. Vol Range goes on refusing, because it has no such second safeguard.
- Whether a view is read-only is judged when something is to be sent, not when the plan was staged.
- A Flatten that has begun goes on until everything in the strategy's markets is closed. For a run that holds nothing it does not begin, and the run says that nothing was closed.
- A Flatten goes on by itself for ten minutes after its press or its last pass. Later the mailbox says that it was interrupted and offers "Flatten again". A run that holds nothing is still ended by an old press, because that closes nothing.
- The fills of an account are read page by page, from the first order without an answer to the present. The list counts as incomplete with 2,000 fills of one single moment, or with 10,000 in all, because the exchange keeps no more. Then nothing is closed, as with a failed read.
- Requests that one press sends one after another each have to begin within five minutes of the one before. What comes later is not sent: the row or the ticket says "This was interrupted for more than five minutes and not sent.", and Resume, Retry or another press sends it after a new look at the account. No step takes five minutes: with all its repeats one takes 35 seconds, in a hidden tab, whose timers run once a minute, about 100. It holds for the ticket, for every request of an optimizer run, for the vault funding and for what goes on after unlocking. Vol Range and the batch top-ups send everything at once, and in the flows with a wallet the user approves each request.
- A closing pass of a strategy is judged by when it was due, before it waits for another tab, and its next pass begins anew. An entry is judged by when it read its prices, because a refused entry is not tried again and its window limits it anyway.
- When the exchange no longer keeps the fills of an unanswered order, the exit gives up: it closes nothing, reads nothing more, asks no confirmation, and the mailbox offers Flatten. The tab only remembers this until it is reloaded, then the exit tries once more.
- A press on a Flatten that has lapsed counts as a new one, also before the page has noticed the lapse.
- A withdrawal without an answer brought at most what the position has lost since.
- "Cancel" on another row within half a second of the last one does nothing, because the rows have moved under the pointer. The order stays in the list. The same row, "Cancel all" and the cancels of the optimizer are not held back.
- TWAPs and ladders are not judged by the time of the last press, because their rows move when the list says so, which may be seconds later. Judged by the press, a click just after a slow answer ended the next TWAP, and clicks on several TWAPs one after the other were dropped. Which row stood where is not known to the rule, so the first click after the rows have moved is held back wherever it lands. A new TWAP or ladder is listed on top and moves the others down, so it counts as a move too.
- The "x" on the chart counts a press once, however many events it arrives as, and works again half a second later.
- When the signing code of the page cannot be loaded, the message says that nothing was sent and that pressing again helps.
- Referral requests and new names of subaccounts pass the guard too, although a repeat changes nothing. Its refusal would hide the success.
- The questions about the trading key are counted on when a wallet connects again, when the key is reset, and when it is removed, so that no two of them have the same number.
- While an account is asked about its trading key, another report of the same account leaves the question open. One that is never answered ends with Disconnect or a reload.
- An entry order of which it is certain that it never left does not count as sent. When it was the only one, the run ends as skipped and the mailbox says so.
- The prices that an order of a strategy waits for are read before those for replays and new snapshots. A run that cannot get flat for days can thereby hold up the snapshot of another strategy, which then misses its entry at worst. Closing matters more than opening.
- When an update has cancelled the old order and certainly placed no new one, the page and the notice say so. Resume finishes the update.
- The smallest USDT deposit is 5.1, so that at least 5 USDC reach the bridge.
- The unit of a deposit is the wallet's transaction. The note about it ends with the receipt, a certain refusal, or 120 seconds after the last hash. It is not kept over a reload: the wallet asks for every transaction.
- A USDT deposit never sends less than 5 USDC to the bridge. The USDC stays in the wallet and the notice says why.

## Validation and acceptance

`npm run gates`. `tools/playwright/test/account-actions-once.spec.mjs` plays the double click, the reopened dialog and the lost answer in six dialogs of the running app, the double click and the reopened dialog in a USDC deposit, a held Enter key on a close, on "Cancel" of an order and on a transfer to a subaccount, clicking on in the ticket, and an order at another price right after an answer. On `9905ef8b8` each of its tests fails.

Everything in the tables was played in a browser against a stand-in exchange and a stand-in wallet on the same machine. No real order, transfer or signature was made.

Requests that the exchange carried out, before and now:

| What | Pressed twice | Answer lost, pressed again | One press, answer "duplicate nonce" | Closed and opened while sending |
|---|---|---|---|---|
| Ticket | 2, now 1 | 2, now 1 | 2, now 1 | |
| Close | 2, now 1 | 2, now 1 | 2, now 1 | |
| Take profit, stop loss | 2, now 1 | 2, now 1 | 2, now 1 | 2, now 1 |
| Margin | 2, now 1 | 2, now 1 | 2, now 1 | 2, now 1 |
| Earn supply | 2, now 1 | 2, now 1 | | 2, now 1 |
| Transfer to a subaccount | 2, now 1 | 1, now 1 | | 2, now 1 |
| Vault deposit | 2, now 1 | 2, now 1 | | 2, now 1 |
| Vault withdrawal | 2, now 1 | 2, now 1 | | not played, now 1 |
| Transfer to staking | 2, now 1 | 2, now 1 | | 1, now 1 |
| Perps to spot | 1, now 1 | 2, now 1 | | 2, now 1 |
| Withdrawal to the wallet | 2, now 1 | 2, now 1 | | 2, now 1 |

A vault dialog that is opened again while its transfer is on the way stays locked until the answer and is empty after it.

Pressed on without a pause, with an answer after about a second:

| What | A click every 0.3 seconds until the answer shows | Enter held for 3 to 4 seconds |
|---|---|---|
| Ticket | 2, now 1 | 1, now 1 |
| Close | 5, now 1 | 70, now 1 |
| Take profit, margin | 1, now 1 | 1, now 1 |
| Transfer to a subaccount | 4, now 1 | 23, now 1 |
| Earn supply, vault deposit and withdrawal, transfer to staking, perps to spot, withdrawal to the wallet | 1, now 1 | 1, now 1 |
| Claim rewards, referral code, Enable Trading, API wallet | 1, now 1 | not played |
| "Cancel" of one of 8 orders | 7, now 5, one every half second | 7, now 1 |
| "Terminate" of one of 5 TWAPs | 5, now 1 | 5, now 1 |
| "Cancel ladder" of one of 3 ladders | 3, now 1 | 1, now 1 |

One click on "Cancel ladder" and one more in the same place just after its card has gone, three seconds later, cancelled two ladders and now cancels one. One click on each of the three still cancels all three.

Now it also stays at 1 with clicks that go on for 2.5 seconds after the answer, with answers after 0.3 and 3 seconds, and with a click every 0.2 and 0.45 seconds. On the Execution tab Enter held on "Arm" does not run on into "Confirm", and held on "Confirm" it sends the plan once. Held on "Cancel All" it opens the question and does not answer it.

Where a repeat changes nothing at the exchange:

| Pressed twice | Before | Now |
|---|---|---|
| Enable Trading, authorize an API wallet | 2 questions in the wallet, 2 approvals | 1 and 1 |
| Claim rewards, enter a referral code | 2 requests, a success and then a failure | 1 request, the success |

Deposits of 1,000:

| Deposit | Before | Now |
|---|---|---|
| USDC, pressed twice, reopened, slow, or answer lost and pressed again | 2 transactions, 2,000 deposited | 1 transaction, 1,000 deposited |
| USDT, pressed twice or reopened | 6 transactions, 2,000 swapped, 2,997 deposited | 3 transactions, 1,000 swapped, 999 deposited |

The optimizer's Execution tab, opened again after a finished run, Arm, Confirm: the whole plan went out a second time, now nothing does. The same holds after a refused order, after a switch of account and back, for another account, in Spectate Mode, and when the positions have changed since the recommendation.

One weekend of a strategy with ten markets:

| Story | Entry orders | Closing orders | Held at the end |
|---|---|---|---|
| One press, two presses, two tabs, answer of the entry lost, answer of the exit lost, reload while sending | 10 | 10 | nothing |
| Flatten pressed twice | 10 | 10 | nothing |
| With own positions in three of the markets, also with a lost answer or two tabs | 10 | 10 | exactly the own positions, before nothing |

The computer sleeps in the middle: the order behind a change of leverage, the second order of the Execution tab and the last deposit of the vault funding are not sent, the page says why, and the next press sends them once.

Planted mistakes, small changes of the source that a test has to notice: 758 in eighteen rounds. 60 went unnoticed at first. They got a test, led to a correction, or showed that a line was not needed.

Independent review: helpers who had not written the changes read every part in its final form, most parts three times, and played them with random users: 12,000 runs of the optimizer with 61,000 orders, 5,500 in Spectate Mode, 4,500 stories of the vault funding in one and two tabs, 800 weekends, 200,000 accounts with deposits made by hand. In these no run placed more than its recommendation, and no weekend touched the user's own positions outside of Flatten. Three of the 4,500 vault stories left cash of the last plan uninvested, which is accepted and listed below. The corrections after that were read and played twice more. What these looks found is listed above and closed: the next TWAP or ladder could be hit when the rows moved late, and some clicks that asked for something else were dropped. In 46,700 random clicks on the ticket, the dialogs, TWAPs and ladders, with answers that came late, were lost or refused, no press acted twice. A last helper then looked at the final small corrections alone. It found number 10, corrected with a test and read by nobody else since, and three smaller things that are left as they are and named under the limits. Not covered by any of it: the real exchange, a real wallet, Safari, Firefox and a phone.

The start-up files grow from 831,541 to 853,689 bytes compressed.

`npm run gates`: 40 of 40 pass, with 11,927 unit tests, 67,638 assertions, and 780 WebSocket tests, 3,880 assertions. `npm run test:vol-range`: 1,918 tests, 14,830 assertions, no failure.

Browser suites on development builds of December 24: 436 tests, 423 pass, 2 only run on request, and 11 fail. Ten of them fail on `9905ef8b8` in the same way and are not about account actions: `account-equity-classic-named-dex` (4), `vault-screener` (3), `chart-custom-range` for a vault (2) and `optimizer-black-litterman-views:378`. The eleventh, `portfolio-regressions:2815`, passes with live market data. The suites ran side by side with recorded answers in its place, because the public address turns requests away after a few minutes.

These numbers are put together from three states of the source, which differ only in the last corrections above:

| Source of | Differs from the final one in | Played on it |
|---|---|---|
| 08:49 | numbers 9 and 10 | the whole suite of 418 tests, in which one more failed because of number 9; the optimizer's stories on a release build |
| 09:10 | number 10 | 73 tests of Vol Range, 78 of the ticket, TWAPs and transfers; the stories of orders, dialogs, deposits, vault funding, rows and ladders; orders and rows on a release build |
| 09:28, final | | 73 tests of Vol Range, the 18 of `account-actions-once`, ladders, `portfolio-regressions:2815`; rows on a release build |

The strategies' weekends were played on builds of the same morning, before the rules about clicks were finished.

## Outcomes & Retrospective

One decision is carried out once, and only on the account it was made for. A request without an answer is posted again with the same signature, which cannot act twice. What stays unknown is called unknown, the account is read again, and the next press asks first. Nothing was tried on the real exchange.

Limits that remain:

- After a reload and in another tab the page has forgotten kept signatures, a deposit under way, a gas top-up, a margin top-up, and the question after an unconfirmed request. Transfers, deposits and withdrawals need an approval in the wallet each time. The optimizer asks the exchange for open orders, TWAPs and holdings before it sends.
- A browser without Web Locks holds nothing apart between tabs.
- A press after a pause of half a second is a new decision, also right after a success. Whoever clicks more slowly than that and goes on after the answer sends again. After an unknown outcome one more press sends, so that nobody is locked out of closing a position.
- A computer that sleeps for less than five minutes in the middle of a run still sends the rest. When it sleeps for five to ten minutes in the middle of a strategy's entry, that weekend is skipped.
- A transfer or staking dialog that is opened again while its wallet prompt is open can lead to a second prompt. When both ask for the same, only one is sent.
- When a TWAP or ladder leaves or arrives, the first click within half a second does nothing, also on a row that has stayed where it was. A second click works.
- When such a list empties and another row appears in it, the half second counts from the moment it emptied. A click just after the new row has appeared then counts for that one.
- The ticket of another market waits for the answer of the old one, for 35 seconds at most and only on a broken connection.
- Vault funding does not recognise a repeated withdrawal of less than 1% of a position. "Done" and a reload forget what the last plan had left. Cash that another tab took out of a vault stays uninvested.
- A remainder of less than $10 beside the user's own position in the same market stays open after a weekend. A tab that still shows a strategy as armed goes on closing after a pause in another tab.
- A clock that runs ahead holds margin top-ups back for longer.

Not settled without the real exchange: its exact answer to a repeated nonce, whether it honours the expiry of margin requests, how long its reads lag behind, how far back `twapHistory` reaches, and whether it ever names running TWAPs in another form than pairs of number and state. The table would show some other forms that the rule about moved rows does not read.

Decided by the maintainer on 24 December, and built in a commit of its own:

- With a subaccount selected, Send, Withdraw and the vault transfer are refused with "Switch to your main account". Reason: they spend the money of the main account while the dialog shows the subaccount's. `account.context/main-account-only-message` holds the rule. The dialogs show it as soon as they are opened, and the effects ask again right before signing. Transfers and deposits go on as before.
- The open-order safety timer goes on for every account that was used since the page was opened, until it is switched off. Each account has its own renewal, so one without an answer holds up no other. A change of account, wallet key or setting begins a new round, and an answer to an older round starts nothing. A request that failed is repeated after four seconds, six times, and then ever more rarely: one lost renewal must not use up the 60 seconds of "Strict", and a time that was not taken back after "Off" must not stay forgotten. It is off by default.
- "Merge pairs" opens on the Trade page. The order form now gets the ticket's state, and the fee rates of the account, which the tickets for Buy and Cash out also lacked: they counted with the base rate. The state is handed over only on outcome markets, so other markets are not drawn more often.
- A token without a label keeps its pair number on the Execution tab only when the pair is unknown. `@107` is "HYPE" there, not "RANK".

What this leaves open:

- The accounts that were used are remembered in memory only. After a reload nobody renews or takes back the time of a subaccount other than the selected one, and its orders are cancelled then. The main account is told again while the saved subaccount is still loading, unless the trading key has to be unlocked first. The accounts of a wallet that is no longer connected are not renewed either, nor any account while trading is locked.
- An account that was used while the timer was off gets no time when it is switched on, until it is selected again.
- A merge was tried on a stand-in for the exchange only. The request has the form that the exchange documents.

Noticed and not changed, because it does not send anything twice:

- Funding: a deposit is credited to the main account whichever subaccount is selected, and the dialog does not say so. A deposit does not fix the chain in its transaction. Hyperliquid calls the Arbitrum bridge that is used here deprecated in favour of CCTP.
- Subaccounts: a refusal throws away what was typed. A late answer to a rename empties a newer name.
- Margin: an automatic top-up that falls due while trading is locked is lost. The panel says nothing when it is used while a passkey question from elsewhere is open.
- Ticket: an order whose outcome never comes back leaves the button disabled until the market is changed. A locked ticket sends after the passkey without the question "Submit this order?". An answer "ok" that names no order counts as a success. A spot ticket whose size was typed in USDC keeps the size that was worked out at the market price after a switch from Market to Limit, until the next change.
- Trading key: "Lock trading with passkey" pressed twice asks for the passkey twice. The ticket goes on saying "Awaiting passkey before submitting orders." after the unlocking, until the next change.
- Optimizer: with "Count my existing vault deposits" off, "Plan again" spreads the cash that is left over all vaults. One unreadable row in the list of holdings leaves "Loading your vault holdings…" for good. Closing the sheet while the passkey is asked for does not take the press back. The exposure pad changes its scale while a point is dragged along its upper edge.
- Strategies: a weekend on which the exchange refuses every entry order counts as one with a result of 0. With an allocated capital of 0 during a run the exit never runs. A tab that was opened before the strategy was armed closes nothing on Sunday. "Retry now" does nothing for a paused strategy and hides "Flatten". Five passes of Flatten can run out while trading is locked. The start page says that strategies run in paper mode only. The backstop worker closes all configured positions of its account.
- Vol Range: a ladder of which nobody knows whether it arrived blocks new ladders, on purpose.
- TWAP: the tab does not show running TWAPs of named venues, and the page of a vault lists finished ones as running.
