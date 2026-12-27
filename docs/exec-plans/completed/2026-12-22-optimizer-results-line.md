# A movable line on the optimizer results page

## Purpose and context

On the optimizer's results page the allocations table had a fixed width: 420 px in windows from 1280 px, and 500 px from 1536 px. It needed up to 484 px for a result with the efficient frontier, and 646 px for an Equal Risk or risk-weighted result. Such a result had Current, Target and Change cut off in the narrower windows and Change in the wider ones, so they had to be scrolled to inside the table. The charts beside it took all the room that was left.

After this change the line between the table and the charts can be dragged, and the width is kept on the device. The table starts at 500 px in all these windows, and there no column is cut off for any goal, however long a name is. It reuses the lines of the trade page, see `2026-12-22-resizable-trade-panes.md`.

## Context References

Public refs:

- Direct maintainer request on 2026-12-22: "Are there other places in the app that can benefit from component resizing", answered with "a movable line between the two, and a wider table to start with", then "Build the optimizer results line".

Repo artifacts:

- Sizing rules: `src/hyperopen/portfolio/optimizer/pane_layout.cljs`. View: `src/hyperopen/views/portfolio/optimize/results_pane_line.cljs`. Actions: `src/hyperopen/portfolio/optimizer/actions/results_panes.cljs`. Styles: `src/styles/surfaces/optimizer/results-panes.css`.
- Shared with the trade page: `src/hyperopen/views/ui/pane_line_drag.cljs` (dragging, keys, menus), `src/hyperopen/views/ui/pane_line.cljs` (the parts drawn), `src/hyperopen/ui/pane_line_steps.cljs` (snapping and key steps), `src/styles/surfaces/pane-lines.css`.
- Browser spec: `tools/playwright/test/optimizer-results-panes.spec.mjs`.

## Progress

- [x] (2026-12-22) The trade page's drag code and parts moved to shared files, with no change on the trade page.
- [x] (2026-12-22) Sizing rules, storage, actions, restore at startup, with unit tests.
- [x] (2026-12-22) The line, its label, guides and menu; 500 px to start with.
- [x] (2026-12-22) Table and charts readable at every width the line allows.
- [x] (2026-12-22) Browser spec, and a check of every result view for three goals at five window sizes and five chart widths.
- [x] (2026-12-22) Independent review of the whole diff; its six findings are fixed.
- [x] (2026-12-22) `npm run gates`, 38 of 38, and a release build used with real prices.
- [x] (2026-12-23) A second look at the fixes; its three findings are fixed as well. All 38 gates passed again afterwards.
- [x] (2026-12-23) Committed on the feature branch, as the owner asked.
- [x] (2026-12-27) The owner tried it in the running app. Merged into local `main`, not pushed.

## Sizing rules

| Window | Table | Charts |
| --- | --- | --- |
| 1536 px and wider | 420 px up to the width that leaves the charts 560 px | The rest, less 320 px for the panel at the right |
| 1280 to 1535 px | The same | The rest; the third panel is underneath |
| Under 1280 px | Above the charts, full width, as before | Full width, as before |

The menu offers Narrow (420 px), Default (500 px) and Wide (640 px), as far as they fit. A drag catches within 8 px of the last two. Below 493 px the table leaves out its bars of the change; the numbers stay. The width is saved under `hyperopen:optimizer-panes:v1` and fitted when drawn, so a small window does not overwrite it.

## Decision Log

- Decision: one shared drag driver, and each page passes in its own rules.
  Rationale: How a drag ends when its line disappears, slow double clicks and focus were settled for the trade page in three rounds of review. A copy would have to be kept right twice.

- Decision: the line has its own storage key and is not part of "Reset" in Trading Settings.
  Rationale: That row is about the trade page. The line's menu and a double click go back to the default.

- Decision: the grip, the menu, the label and the guides stick to the middle of the window.
  Rationale: The results are two to three windows tall. A grip in the middle of the line would be out of view.

- Decision: the table and the charts are CSS containers, and their contents adapt to the width of the column and not of the window.
  Rationale: With a movable line the window says nothing about the room a panel has. Down to 560 px the tabs and labels wrap, and the diversification table goes to one column in a chart column under 716 px. Before, that depended on a window under 720 px, so below 1280 px that table looks different in windows of 716 to 731 px, and nowhere else. A container's width leaves out the column's 24 px margins: 667 px in the style sheet is a chart column of 715 px.

- Decision: the "correlation" line under each asset uses the page's normal font and may take two lines.
  Rationale: In grouped rows it had inherited the monospace font, which made it the widest thing in the table: 646 px. Leg rows already used the normal font. This is the one change that also shows below 1280 px.

- Decision: in the table the names give way, the numbers do not.
  Rationale: A vault can be called anything. At 500 px one long word such as "HyperTwinGrowthStrategies" pushed the last column out by 71 px. A name now breaks inside a word when there is no other way, and the correlation line wraps further, so the numbers always show in full.

- Decision: the column of names never gets narrower than 4.75rem.
  Rationale: With larger browser text the numbers took all the room, and at 24 px a long name broke into 42 lines of one letter. Now at least five letters stay together at any text size, and the table scrolls sideways when that does not fit, as it did before. At the normal text size this changes nothing: the narrowest column measured is 77 px, in Safari's engine with percentages of four digits. A larger minimum would cut off columns there.

- Decision: a box that is measured again with the same result is not reported.
  Rationale: The results get taller or shorter whenever a new result arrives. Each of those reports closed an open size menu, although the width had not changed.

- Decision: the strip of key figures wraps and its last tiles stretch.
  Rationale: At 1536 px it had left a grey block and cut the label "Negative contributors". With a narrower chart column more windows would have shown that.

## Surprises & Discoveries

- An earlier answer to the owner said that the table needs 471 to 484 px. That was measured on results with the efficient frontier only.
- This plan and an answer to the owner first said that the table had 420 px on every screen. From 1536 px it already had 500 px, which came out when the diff was read once more before the commit. In those windows the table starts as wide as before, and what is new is that Equal Risk and risk-weighted results fit.
- The browser spec was not offline at first. The app fetched real price history, took the seeded result for outdated and ran again, so the table showed other names and numbers than the spec had put there. The spec now cuts off everything but its own stand-ins, and fails without the two decisions above.
- A container that is a parent of fixed elements would capture them. Only the table's scroll box and the chart column are containers, and nothing fixed is drawn inside either.
- The tips of the leverage panel are 22rem wide. In a 560 px column they ran past the window's edge by up to 70 px, so there they are 17rem.
- Chrome keeps the row in view in place when rows above it change height, so moving the line can scroll the page a little. Safari does not do this.
- From 1536 px on the third panel stands beside the charts, so the table can grow less at 1536 px (656 px) than at 1440 px (880 px).
- In windows under 1536 px the document could be scrolled past the end of the app, into empty black. The hidden radio buttons of the tabs were placed against the document. In Safari the extra scroll bar also moved the width at which the layout changes by 17 px. The grid is their positioned box now.

## Validation and acceptance

- Unit tests cover the rules at 1280, 1440, 1536 and 1920 px, malformed storage, every key, the actions, the restore at startup and the parts that are drawn.
- The browser spec checks that no column is cut off at the default in four windows, with long names and percentages of three digits, and that larger browser text does not break names into single letters. It drags the line and finds the same width after a reload, cancels with Escape, stops at both limits, uses the keys and the menu in a scrolled page, has a new result arrive while the menu is open and while the line is held, leaves the results at both moments, and taps the grip on a touch screen.
- In Chrome and in Safari's engine nothing in the table is cut off at 500, 493 and 420 px for six kinds of names, with percentages of two to four digits, with and without the correlation line.
- With browser text of 20 and 24 px, names keep at least five letters on a line in both engines. The browser spec checks this at 24 px.
- Below 1280 px the results are pixel for pixel what they were at 1279, 1024, 768 and 390 px, apart from the font of the correlation line.
- No view cuts off more than before at the default sizes, and most cut off less. At the narrowest charts one thing is still shortened: long names above the correlation matrix, such as FARTCOIN.
- In Safari's engine: dragging, cancelling at the limit, the menu in a scrolled page, a new result while the menu is open, a double click, and the width after a reload.
- In a release build with real prices: a run, a drag, and the same width after loading the page again and running again.
- The trade page was compared with the build before this change in 37 states: no element differs.

## Idempotence and recovery

One versioned localStorage key; damaged values fall back to the default. Reverting leaves an unused key behind.

## Outcomes & Retrospective

The line does what was asked for in Chrome, in Safari's engine and in a release build with real prices. The files loaded at startup grew by 1.5 kB compressed, the optimizer's own file by 2.5 kB. Not tried: Firefox and a real touch screen.

The review found nothing wrong on the trade page. On the results page it found a size menu that closed by itself, names that still pushed columns out, a workbench scene whose panels had swapped places, and three small leftovers. The first two have tests now that fail without the fix.

A second look at those fixes found that one of them broke names into single letters for people who use larger browser text, and that two checks in the browser spec could have passed by accident. All three are settled.

What to do differently: the need for room was measured on one kind of result and with short tickers, twice. Start with every goal, the longest names, the largest numbers and larger browser text.

The other optimizer browser specs, compared with the build before this change:

- Four tests fail on both builds: `optimizer-black-litterman-views` at line 378, `optimizer-vault-funding` at 137 and 195, `optimizer-universe-duplicate-guard` at 118.
- `optimizer-view-model-routes.smoke` at line 896 needs 21 to 34 s on both builds, side by side, and is stopped after 45 s. On a busy machine it runs out of time on both.
- Seven tests pass or fail by timing on both builds: those in `optimizer-proxy-loading-ux`, `optimizer-history-cache-swr`, `optimizer-history-assumptions-queue` and `optimizer-history-assumptions-recommended`. They seed the market type as text, which the asset search ignores, so they pass only when the exchange's own list arrives after the seed. With the seed corrected in a scratch copy, all seven pass on both builds. The specs themselves are left as they were.

## Revision note

2026-12-22: first version, written once the line worked. Later that day: the findings of the review, the gates and the release build. 2026-12-23: the second look, and the other browser specs compared on both builds. Before the commit: the widths that the table had until now, measured again in both builds.
