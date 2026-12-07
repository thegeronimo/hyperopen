# Vol Range "100%" sell shortcut flips my perp long short, then refuses itself

On a perp (e.g. xyz:NVDA), I hold an 8 long with 480 USDC of margin at 5x and no protected core. In the Volatility range ticket, the 100% sell shortcut fills in 38: my long plus a short sized from margin at the mid. So reducing my long flips me short. Then, because sell rungs rest above the mid, the plan refuses it: "Not enough margin for the sells". Resting sells don't reduce the shortcut either.

Expected on perps (spot unchanged):

- With a long and no protected core, the shortcuts size from the long minus resting sells (8 → 8; 8 with 3 resting sells → 5). They never take the position below zero.
- When the shortcut includes short room (flat, already short, or a protected core below zero), 100% must pass the margin check at the actual sell-rung prices.
- A typed 38 against the 8 long is still refused. The sell-side margin message must say the sells would close the 8 long and open a 30 short, and name both quantities.
- If resting sells already cover the whole long, the nothing-to-sell hint says so (mentioning the long), not "No margin available to sell."

Interface: the shortcuts size from `[:totals :sellable-excess]` in the `planner/prepare-plan` result, via `set-vol-range-sell-quantity-percent`. Refusals stay `:plan/insufficient-margin` with `[:data :side] :sell`. The hint stays `:hint/nothing-to-sell`.

Done means: the fix is implemented with tests, and npm run check, npm test and npm run test:websocket pass.
