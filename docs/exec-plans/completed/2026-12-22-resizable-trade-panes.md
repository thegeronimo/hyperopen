# Resizable trade panes that are remembered

## Purpose and context

The trade page's panes have fixed sizes: the order book is 280 px wide and the account panel is `clamp(12rem, 30vh, 23rem)` tall, whatever the screen or the trader. The chart's own price and volume line can be dragged, but the chart resets it every time it is created. The owner asked for panes that can be resized and that stay where they were put, approved a design on 2026-12-22 and asked for it to be built into the trade page.

After this change a trader can drag the line between the chart and the order book, the line above the account panel, or the corner where they meet. Sizes are kept on the device for every market and wallet and are in place on the first paint. A trader who never touches a line sees today's layout, with these differences: the chart starts with two thirds for the price, the line between the chart and the order book is thinner, the market bar keeps one height, the market list is taller, and the header of an outcome market keeps the event's name in windows of 1280 px and below.

Other pages were audited in the same design. Portfolio, Vault detail and Staking tables could use more height, and the optimizer results page could use one divider. They are separate changes and are not part of this plan.

## Context References

Public refs:

- Direct maintainer request on 2026-12-22: "come up with a design for the user to do that, and also audit the other components to see if they need to support resizing as well", then "Build it" on the approved design.

Repo artifacts:

- Sizing rules: `src/hyperopen/trade/pane_layout.cljs`. Lines, menus and dragging: `src/hyperopen/views/trade_view/pane_dividers.cljs`, `pane_marks.cljs` and `pane_resize.cljs`. Chart split: `src/hyperopen/views/trading_chart/pane_sizes.cljs`. Styles: `src/styles/surfaces/trading-layout.css`.
- Browser spec: `tools/playwright/test/trade-panes.spec.mjs`.

## Progress

- [x] (2026-12-22) Read the grid, panels, settings, storage, chart and Replicant code paths.
- [x] (2026-12-22) Sizing rules, storage and actions, with unit tests.
- [x] (2026-12-22) Lines, corner, label, guides and size menus.
- [x] (2026-12-22) Trades beside the ladder from 520 px; account panel down to its tabs.
- [x] (2026-12-22) Chart price and volume split starts at two thirds and is remembered.
- [x] (2026-12-22) Pane sizes row in Trading Settings.
- [x] (2026-12-22) Market bar stays 54 px tall; market list grows with the window.
- [x] (2026-12-22) Browser regression spec, and a check in the running app at 1024, 1100, 1280, 1440 and 1920 px, in all three themes and with emulated touch.
- [x] (2026-12-22) Independent review of the whole diff, a second round on the fixes and a third on what came after them. Eight findings, then three, then three; all settled. See the decisions on arriving from another page, on ending a drag, on slow double clicks, on what opens an account tab and on the header of an outcome market.
- [x] (2026-12-22) What a narrow chart does to the texts above and on it: the price line and the header of an outcome market.
- [x] (2026-12-22) `npm run gates` and a release build, with the pane spec run against both.
- [x] (2026-12-22) Trial merge with `main` at `a01a0b7e8` in a scratch copy, with the gates and the browser specs of both sides. See "Landing on `main`".
- [x] (2026-12-22) Committed on the feature branch, as the owner asked.
- [x] (2026-12-27) `main` at `066f8d035` merged into the feature branch, as the owner asked. See "Landing on `main`".
- [x] (2026-12-27) The owner tried it in the running app. Merged into local `main`, not pushed.

## Sizing rules

All widths and heights are fitted when drawn. The saved sizes never change because a window is small.

| Window | Lines | Order book | Account panel |
| --- | --- | --- | --- |
| 1280 px and wider | Two, plus the corner | 260 px up to the width that leaves the chart 500 px | 160 px up to the height that leaves the chart row 325 px, or tabs only at 50 px |
| 1024 to 1279 px | One, above the account panel and the order book beside it | Fixed at 320 px, under the ticket | 192 px up to the same maximum, never tabs only |
| Under 1024 px | None | Behind tabs, as today | As today |

Heights are for the browser's usual text size. The ones that hold text grow with it, as the page's own heights in `rem` always did.

The ticket stays 320 px. A drag starts after 3 px, snaps within 8 px of the defaults and of 520 px, and turns into tabs only below 96 px. From 520 px the trades list sits beside the ladder.

Saved per device under `hyperopen:trade-panes:v1`: the book width in pixels, the account panel height as a share of the grid height, whether the panel is down to its tabs (its last height is kept), and volume's share of the price and volume height.

## Decision Log

- Decision: `hyperopen.trade.pane-layout` holds every rule as a pure function: limits, fitting, snapping, key presses, label text, menu choices, grid CSS and storage normalisation. Actions, the settings row and the views all read it.
  Rationale: One place for the numbers, and the drag can be tested without a browser.

- Decision: CSS does the fitting. The grid's inline style carries only the saved sizes as variables, and the limits and the tabs-only height are `clamp()` rules in the stylesheet, by media query. With nothing saved the grid emits exactly the style it had before, and nothing is added to the default app state.
  Rationale: The existing layout tests keep describing the default, there is no first-paint jump, and a window resize needs no script.

- Decision: `xl:grid-cols-[minmax(0,1fr)_280px_320px]` stays on the grid and the stylesheet overrides it with a more specific selector.
  Rationale: Tests and tools find the grid by that class, and it is still the default.

- Decision: Lines are ordinary grid items placed on the seams, not absolutely positioned overlays.
  Rationale: They follow the tracks during a drag, a window resize or a restore without being measured.

- Decision: During a drag the pointer handler writes one extra CSS variable per axis on the grid and draws the label into its own small Replicant root. The store is written once, on release. Crossing 520 px, or into tabs only, writes a preview flag, because the trades list and the tables have to be rendered.
  Rationale: Writing the store on every pointer move would re-render the whole app per frame while the chart is also redrawing. A variable that the hiccup never sets cannot disagree with Replicant's record of the node. The variables come off two frames after release, once the saved sizes have been rendered, and at once on Escape or a lost pointer.

- Decision: In a window that has to scroll, the line above the account panel picks up from the height that is in view, and the guides stand where the line would stop.
  Rationale: There the panel reaches below the window, so counting from its full height moved the line only after the pointer had covered the hidden part.

- Decision: The grid's measured size is kept in the store and refreshed by a `ResizeObserver`.
  Rationale: Limits, row counts, the settings hint and the separator values are then functions of state. Today nothing re-renders on a window resize, so the page also picks up its breakpoint straight away. The browser's text size is measured with it: without that, a panel dragged to its tallest with 20 px text fell back by 81 px when it was let go.

- Decision: The trade page's root element has a Replicant key.
  Rationale: Replicant otherwise reuses the root of the page the trader came from, and then runs no mount hook. The page was not measured, and the lines had no size menus or limits until a reload.

- Decision: While a line is held, its listeners are on the window: move, release, cancel, lost capture, Escape and a window resize.
  Rationale: The line itself can disappear during a drag, when the window gets narrower or the page changes. Its own listeners went with it, and an invisible layer kept covering the page. A move with no button pressed also ends the drag, for a release the browser never reported.

- Decision: A second click on a size menu that the first click has just opened resets that line.
  Rationale: The menu waits 220 ms for a double click, but the system allows up to 500 ms. The second click of a slow one landed on a menu entry and picked it. A double click that began in the menu keeps its choice. On touch screens the account line's menu opens above the handle's 44 px touch target, because a late second tap there landed on "Reset all panes".

- Decision: The chart's two links into the account tables bring the panel back when only its tabs are on screen.
  Rationale: They select a tab from outside the panel. Without this nothing visible happened, and the margin form, which is drawn inside the Positions table, did not appear. A drag of the liquidation line brings the panel back only once the line is let go. During the drag the chart would shrink under the pointer, and the same spot would mean another price: "add margin" became "remove margin".

- Decision: The line between the chart and the order book is one pixel wide, and the book starts 2 px further left than before.
  Rationale: Two panel borders and the handle's own line made three pixels at rest. The approved design shows one.

- Decision: Volume's share is read back from the chart's pane stretch factors after a pointer release inside the chart.
  Rationale: Lightweight Charts 5.0.8 has no event for its pane separator. Stretch factors do not change when the window does, and only a drag that changed volume's own factor counts, so moving the line between the price and an added indicator saves nothing. The split is set with stretch factors too, because `setHeight` fixes one pane in pixels and squeezes the others.

- Decision: The market bar's fade is a gradient strip that sticks to the right edge, not a mask.
  Rationale: The funding tooltip is drawn from inside the bar, and a mask would cut it off. The strip uses a scroll-driven animation to disappear at the end; a browser without those shows no strip.

- Decision: The header of an outcome market follows the market bar: the name and the answers keep their room, and the numbers scroll sideways with the same fade. In the two-line header the numbers close up first, and the event's category gets only the room the name leaves.
  Rationale: Beside a book with trades, "Volume" and "Locked" were off the edge and the name was down to 88 px of 359. In a 1280 px window "Locked" was already off the edge before this change. The answer picker stays outside the scrolling part, which would cut its menu off. At 1440 px the numbers stand where they stood.

- Decision: In the one-line header the first column is never narrower than 7rem of name plus the answers.
  Rationale: Its minimum was 10rem and did not count the answers of an event that has two. At 1280 px the name of such an event was gone before this change and its answers lay over the arrow, and in a narrower chart they covered the numbers as well. Now up to three of its six numbers have to be scrolled to at 1280 px and below, or four when both answers are very long. At 1440 px nothing moves, except for two very long answers, which lay over the name there as well.

- Decision: The market list grows to 640 px at most, and the "Outcomes" events and the list share that height.
  Rationale: Each row in view holds a live price subscription, so the cap keeps the count near 50. Before the change the events pushed the list out of windows shorter than 763 px.

- Decision: While one of the chart's own menus is open, the chart panel is raised and its boxes stop clipping, as already happens for the market selector. A style rule does the same for the market details, the answers of an outcome market and the explanation behind its name.
  Rationale: The menus are sized for the default split. With a tall account panel their last entries were cut off. The Indicators list lost its last rows in a 900 px window even before this change. The three in the header are 640 to 704 px wide, and the chart can now be 500. The explanation opens on hover, which only the style sheet sees.

- Decision: In a chart narrower than about 670 px, the price line at the top takes two lines: name and change, then open, high, low and close.
  Rationale: Before this change no desktop window gave the chart less than 679 px. Beside a book with trades it has 568 px at 1440, and the one line ran 75 px into the price axis at the narrowest. The line's own box is a CSS container, so no script is involved, and with a fixed break nothing jumps while the pointer moves over the candles. Phones keep their single line.

- Decision: The account panel's smallest height is 160 px, not the 130 px of the design. The funding filter form keeps its full height as long as the panel has room for it, and scrolls when it has not.
  Rationale: The All, Long and Short menu under the tabs needs 152 px. The form comes before the rows and before the "No funding history" message. A first version that could shrink was squeezed to 71 px by that message at the default height, and to nothing at 160 px.

- Decision: The market selector keeps the width it has beside a default order book and opens over a wider one, and the chart area has no minimum height of its own on desktop.
  Rationale: In a 500 px chart the selector's columns overlap and names shrink to a letter. An outcome market's header and toolbar take up to 200 px, so with a 192 px minimum the bottom of its chart was cut off, by 31 px in a 620 px window even before this change. The row still guarantees 325 px.

## Surprises & Discoveries

- The trade feed for the selected market is subscribed whichever order book tab is open, so showing trades beside the ladder makes no new request.
- The hardcoded `right-[320px]` line in `shell.cljs` is the ticket's left edge. The ticket does not resize, so it stays.
- The market list renders every row for up to 1,000 markets and only windows longer lists, using a fixed 256 px viewport. A taller list needs that number raised too.
- An added indicator used to squeeze the chart: volume held 150 px, so RSI opened at 24 px in a 900 px window. With stretch factors it opens at 97 px.
- Order, position and liquidation lines and the volume label were only repositioned when the time axis changed. A new pane height now repositions them too.
- Replicant writes a `true` attribute as an empty string and leaves out a `false` one, so `aria-expanded` and `aria-checked` need the strings `"true"` and `"false"`.
- Replicant runs unmount hooks only for the node it removes, not for the nodes inside it. When the trade page is left, hooks of its inner nodes do not run. On `main` this already means that the chart is never disposed of on the way to another page. Each visit leaves about 1.6 MB behind.
- Tailwind drops rules from `@layer components` whose class names it cannot find as whole strings in the source.
- In the HyperDegen theme the row of cards under the panes already covers the bottom of the account panel at 1440 by 900. That is unchanged.

## Validation and acceptance

- Unit tests cover the rules at 1024, 1279, 1280, 1440 and 1920 px, malformed storage, and every key.
- `tools/playwright/test/trade-panes.spec.mjs` drags each line and the corner, reloads and finds the same sizes, cancels with Escape, resets with a double click, picks from a menu, hides and reopens the account panel, puts the trades beside the book, drags the chart's split, arrives from another page, loses a line in the middle of a drag, and checks the price line in a narrow chart, larger browser text, a 1100 px window, a phone, the market bar and the market list. Only the test of the funding filter needs a development build, for its test wallet; the others can also run against a release build. The spec brings its own market data: 13 page loads in a minute use up the exchange's request limit.
- With empty storage, the panes measure the same as on `main` at 1024, 1280, 1440 and 1920 px, apart from the split inside the chart and the 2 px beside the order book. The whole trade page, plain and with its menus open, was also compared with `main` element by element at 390, 1100, 1280, 1440 and 1920 px, and so was every account tab with its filters open, on Trade and on Portfolio. Only the intended differences are left. One of them is the arrow button of the account panel, which takes 40 px from the row of tabs. That row scrolled sideways before, and every tab can still be reached.
- At the lowest account panel, every control in every account tab can be reached by scrolling, with one exception: the "Open Earn" button under the empty Earn message is cut off. The same link in the strip above it stays visible.
- `npm run gates` passes and `npm run build` completes. The code loaded at start grows by 10.9 KB compressed, from 829.7 to 840.6 KB (1.3%).
- The panes were also driven with real mouse events in the system's WebKit, the engine of Safari: drags, the corner, Escape, a reload, the menu, a double click, tabs only and the chart's own line. The header of an outcome market, for 12 kinds of event at 7 sizes, and the funding filter form measure the same there as in Chrome. Firefox and real touch hardware were not tried.

## Idempotence and recovery

Sizes live in one versioned localStorage key. Unknown or damaged values fall back to the defaults, and Reset in Trading Settings clears them. No server state is involved. Reverting the change leaves an unused key behind.

## Landing on `main`

While this was built, `main` got position risk, Net size in the order book and Volatility in the market bar, and changed 11 of the same files. A trial merge with `a01a0b7e8` gives one conflict, in `layout_state.cljs`, and needs these changes:

- On `main` an open risk detail makes the account panel `clamp(20rem, calc(100dvh - 29rem), 36rem)` tall. Keep that as the panel's default while a detail is open, and let a height the trader chose win over it. In `trade-layout`, merge it into the grid style before `pane-layout/grid-style`.
- `pane_layout.cljs` has to know that default too (the window less 464 px, between 320 and 576 px). Without it the arrow keys, the snapping and the Default entry of the menu start from the wrong height. The upper limit in `trading-layout.css` needs it as a variable.
- `tab_actions.cljs` comes to 502 lines, and the limit is 500.

On 2026-12-27 `main` at `066f8d035` was merged into the feature branch, with the changes above and tests for them. The newer commits needed three more:

- `l2_orderbook_view.cljs`: while a book loads, its header with the grouping menu stays, also when the trades stand beside it.
- `list_window.cljs`: `main` now adds the rows of the market list in steps and took the list for 256 px tall. It can be 640 px here, and the last step added nothing. The steps now count the rows in view.
- `trade_view.cljs` came to 535 lines, and its limit is 530. What only outcome markets read moved to `trade_view/outcome_slices.cljs`.

## Outcomes & Retrospective

Built as designed. The differences that matter are in the Decision Log: the account panel stops at 160 px instead of 130, the chart's menus open over their neighbours, the market selector covers part of a wide order book, and heights that hold text follow the browser's text size. The hint in Trading Settings is also shorter than in the design.

What the independent review found was not in the sizing rules, which had unit and property tests from the start, but in the life of the page around them: arriving from another page, a line that disappears while it is held, a second click that comes late. The browser spec only ever loaded `/trade` directly. It now also arrives through a link and takes a line away during a drag.

The second round found the worst defect, and one of the fixes had caused it: bringing the account panel back during a drag of the liquidation line moved the chart under the pointer and could turn "add margin" into "remove margin". Anything that changes the layout has to ask whether a pointer is being held on the chart.

The third round found two popups that a narrow chart cut off, after every menu had supposedly been opened. The list of menus had been written from memory. Searching the source for floating elements gave the complete list, and one more that was cut off. The last defect, the funding form, came to light only because an old check was run again with different data. Comparing every element with `main` then showed in minutes what separate checks had missed, and would have been the better first step.

A size that used to be fixed was an assumption in more places than the grid. The chart's menus, the account panel's filter menu, the funding form, the market selector, the outcome chart, the price line on the chart and the header of an outcome market each relied on the old sizes. Opening every menu and every kind of market at both extremes found them; reading the layout code did not.

Left for later: more table height on Portfolio, Vault detail and Staking. The divider on the optimizer results page has its own plan, `2026-12-22-optimizer-results-line.md`. Building it moved the drag code of `pane_resize.cljs` and the parts drawn by `pane_dividers.cljs` and `pane_marks.cljs` into files that both pages share.

## Revision note

2026-12-22: first version, written before any code.

2026-12-22: progress, the decisions made while building, and what was found on the way.
