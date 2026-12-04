# Add the Solar Courier and Solar Eclipse share cards

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds. It must be maintained in accordance with `/hyperopen/.agents/PLANS.md` and the public planning contract in `/hyperopen/docs/PLANS.md`.

## Purpose / Big Picture

The share modal opened from a position's PNL cell offers two cards today, Neon arrow and Number as hero. After this plan it offers four. Solar Courier is a screen-printed illustration with condensed poster type and a jacket patch that reads PRINTED or CERTIFIED L. Solar Eclipse is a full-bleed space plate with the trade set in Space Grotesk. Both swap their artwork between profit and loss, both export to the same 2160x1216 PNG the existing cards do, and both keep every figure live from the position row.

To see it: open the trade page with an open position, click the PNL cell, pick Solar Courier or Solar Eclipse in the Card picker, and press Save PNG.

## Context References

- Direct user request, 2026-12-04: add two new cards from the designer's handoff, with "Yes, build both" confirming three recommended product choices recorded in the Decision Log.
- Designer handoff kit `HyperOpen-Raw-Web-Assets.zip` and `HyperOpen-Web-Design-Guide.pdf`, supplied by the requester. Its `specs/solar-courier.md`, `specs/solar-eclipse.md` and `specs/Shared-Rules.md` are the source of every coordinate, colour and fitting rule; the load-bearing values are restated in the template namespaces.
- `/hyperopen/docs/exec-plans/active/2026-08-21-pnl-share-cards.md` — the parent plan that built the card pipeline this plan extends.
- `/hyperopen/docs/agent-guides/trading-ui-policy.md` — honesty rules for figures on a public card.

## Progress

- [x] (2026-12-04) Read the handoff kit and mapped it onto the existing pipeline.
- [x] (2026-12-04) Assets: four plates compressed to 2160x1215 WebP under `resources/public/share-cards/`, five webfonts and their OFL notices under `resources/public/fonts/`, glyph advances generated into `src/hyperopen/views/pnl_share/font_metrics.cljs`.
- [x] (2026-12-04) `views/pnl_share/type.cljs`: pure width and fit arithmetic for the proportional faces.
- [x] (2026-12-04) `templates/solar_stage.cljs`, `solar_courier.cljs`, `solar_eclipse.cljs`, `solar_wordmark.cljs`.
- [x] (2026-12-04) Per-card option defaults in `pnl_share/actions.cljs`; `:outcome` and `:position-label` in `card_data.cljs`.
- [x] (2026-12-04) Export: `pnl_share/raster.cljs` inlines linked images; the effect adapter picks fonts per card.
- [x] (2026-12-04) Release: `share-cards/` copied and cache-headed by `tools/release-assets`.
- [x] (2026-12-04) Unit tests and four Playwright regressions; exported PNGs compared by eye against the designer's 1080 proofs.
- [ ] Verify the PNG export in Safari and Firefox on real devices.
- [ ] Requester sign-off on the artwork rights position recorded below.

## Surprises & Discoveries

- The plates in the kit are 8-9 MB PNGs upsampled from 1672x941 originals. Re-encoding at export size (2160 wide, WebP q80) gives about 400 KB per Courier plate and 40 KB per Eclipse plate with no visible loss.
- The designer's reference renderer measures text in the DOM. The existing cards are pure functions over a monospaced face. Reading glyph advances out of the shipped webfonts keeps the new cards pure. Crediting negative tracking made fitted runs 2-8% larger than the designer's browser proof; fitting on advances and positive tracking only reproduces all six of their measured sizes within two percent, on the smaller side. Those six sizes are now test fixtures.
- A stray `node_modules/node_modules` symlink in the shared install made Playwright load twice ("did not expect test.describe() to be called here"). Removing it fixed the runner.

## Decision Log

- Decision (superseded 2026-12-04, same day): the designer's detail strip, which shrank the card to 82% whenever an optional field was ticked, was built first and then removed at the requester's direction after testing: "find a way to include it in the layout without shrinking the background image".
- Decision: ticked fields (funding, position size, wallet, dollar P&L) are laid out inside each card at full size. Solar Courier sets them as label-over-value cells in the footer ink band between the link and the held time, and the link narrows to make room. Solar Eclipse sets them on their own line between the prices and the footer, which drops 28 px, on the unpainted side of the plate. The timestamp is not printed on these cards; the footer link becomes the trader's `/join/<code>` link when a code exists.
- Decision: funding defaults to off on the two Solar cards, as the designer's base layout shows them, and stays on for the existing cards. `:pnl-share :options` now stores only toggles the trader has flipped, and `effective-options` merges them over the selected card's defaults. A toggle put back to its card's default is dropped from the stored choices.
  Rationale: a default that differs per card cannot be expressed if opening the modal writes the full default map into state.
- Decision: a return that prints as 0.0% is a third outcome, `:flat`, on the Solar cards only: desaturated plate, UNREALIZED P&L, no sign, no patch. The existing two cards are unchanged.
- Decision: artwork is referenced by same-origin URL on screen and inlined by the rasterizer at export, rather than held in app state as base64 the way coin icons are.
  Rationale: a 400 KB string per plate does not belong in app-db, and the rasterizer already owns the "nothing external survives serialization" rule for fonts.
- Decision: the designer's `card.js` is reference only. The cards are hiccup templates in the existing system.
- Decision: the fixed designer palette is recorded in `dev/theme_color_baseline.edn`. These cards cannot follow the app theme because their artwork is fixed.
- Decision: profit or loss follows the sign of the printed percentage, not the dollar P&L, so the figure and the plate cannot disagree.
- Decision: Solar Eclipse is the default card and the picker reads Solar Eclipse, Solar Courier, Neon arrow, Number as hero. Requested by the owner on 2026-12-04.
- Decision: the referral cell prints the app's real `/join/<code>` link, not the kit's `/r/<code>` example, and HELD is omitted when no opening fill is loaded.

## Outcomes & Retrospective

Both cards render, toggle and export. Open items are the two unchecked Progress entries. The artwork is AI-generated; `tools/pnl-share/ARTWORK-RIGHTS.md` is the designer's own statement that no trademark or character-similarity clearance was performed.

## Validation

- `npm run gates`
- `node node_modules/@playwright/test/cli.js test tools/playwright/test/pnl-share-card.spec.mjs --workers=1`
- `python3 tools/pnl-share/generate_font_metrics.py` regenerates the advance table and must produce no diff.
