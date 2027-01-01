# Release badge that tells how fresh the running release is

## Purpose and scope

This direct maintainer request follows a design critique of the footer's build badge. Users should see at a glance how old the release they run is, learn when a newer one is out, and find out what changed. Three parts: the build info must not be older than the page, the app must notice a newer release, and the badge and its popover must put status, age and change before the commit hash.

The badge stays hidden below the `lg` breakpoint, as before.

## Progress

- [x] The build info script carries a content hash in its name and is served as immutable.
- [x] The app compares itself with `/site-metadata.json` while the page is visible.
- [x] The badge and its popover show status, age and what changed, and offer a refresh.
- [x] Unit tests, browser specs and workbench scenes cover the states.
- [x] Release build, independent review and final gates.

## Surprises & Discoveries

- On December 31 the live site served `/js/release-route-metadata.js` with `max-age=14400`, although the repo asks for `max-age=0`. The value equals Cloudflare's default browser cache time, so a zone setting probably replaces ours. Files with a hash in their name were not affected, and neither were `/site-metadata.json` and `/js/module-loader.json`.
- The live site answers an unknown path with the home page and status 200. A check that only looks at the status would take that for an answer.
- The old badge used the current time when the deploy time was missing, so it claimed "0s ago".
- The old copy button said "copied" whether or not the browser had copied anything.
- A refresh clears the order form. A typed price of 45678 and size of 123 were gone after a reload.
- `[:account-requests]` already notes most requests that are on their way, so the refresh warning reads it. Funding, staking, API wallets, cancels, trading approval, HyperEVM moves and volatility ladders mark their own state. A funding request leaves no mark once its dialog is closed, unless it is a HyperEVM move, so the warning can miss that one.

- The startup download measures 871 KB zipped against a soft budget of 640 KB. The live site already measures 868.5 KB, so the budget was exceeded before this change.

## Decision Log

- Hash the script's name rather than ask for the zone setting to change. The page itself is always revalidated and names the script, so the two cannot drift apart.
- A newer release has another hash and a later deploy time. The time keeps an edge that still serves the previous release from being called newer. A rollback is therefore not announced. Once a newer release was seen, an older answer does not take that back.
- Say "You're on the latest release" only after a successful check. Before it the popover says that it is checking, and after a failure that it could not check.
- Never reload on its own. An order may be half filled in or on its way. While something is being sent, the popover says that a refresh could cut it off and the button reads "Refresh anyway". Disabling the button was tried first. It could stay locked after an unanswered wallet prompt, and a button that locks while it is focused loses the keyboard focus.
- Say "Released", not "Updated", which could be read as the age of prices.
- Show the commit subject without prefixes and branch names, after "What changed:". Many subjects are written as commands and would otherwise read as instructions to the user. Hide housekeeping subjects.
- Label only staging and development builds.
- Open on click, as a dialog, with the connection popover's styles.

## Validation

- `npm run test:release-assets`, the full unit suite, and the footer specs in `routes.smoke.spec.mjs` and `replicant-fragment-regression.spec.mjs`.
- Screenshots of six states in the app and in the `release-badge-states` workbench scene.
- `npm run gates` and `npm run build` on the finished code. The release build was opened with its own headers: the header check, the release browser specs, the refresh, the warning, the keyboard and a check that finds a newer release without a click.
- The live site keeps the old script until this is deployed, and `npm run verify:deployment-headers` fails there until then.

## Outcomes & Retrospective

The footer reads "Released 7m ago" and turns into "New release" when one is out. The commit hash moved to the last line of the popover. Commit subjects are now read by users, so a merge commit that lands on main deserves a subject that makes sense to them.

The Cloudflare zone setting is still in place. It can hold back other files without a hash in their name. Only the site's owner can change it.
