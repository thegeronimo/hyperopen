# Hyperopen Theming

`src/styles/themes/palette.js` is the source of truth; its header names the derived artifacts.

## Adding a theme
1. Add a `palette.js` entry, run `node tools/styles/generate_theme_css.mjs`, and add `{:id :label}` to `hyperopen.ui.theme/themes`. `npm run test:styles` names anything missed (the `main.css` import, the `main_css_split.test.mjs` manifest).
2. QA trade, portfolio and modals under the new theme (Settings → Appearance). Files listed in `dev/theme_color_baseline.edn` keep default-theme colors until migrated.

## Scope
- Themes change palette tokens plus optional per-theme overrides in `src/styles/surfaces/<id>.css`. Copy varies by voice (`hyperopen.ui.voice`), never by token.

## Using tokens
- Style views with `ho-*` semantic utilities or daisyui classes; `trading-*` are aliases.
- Color tokens are RGB channel triplets: in CSS write `rgb(var(--ho-token))` or `rgb(var(--ho-token) / a)`, never bare `var(--ho-token)` as a color.
- Chart and canvas code reads tokens through `hyperopen.views.trading-chart.utils.theme-colors/token`.
- Token roles the names do not tell you: `accent-bright` and `sell-tint` are text on tinted fills; `*-soft` are tinted fills; `chart-up`/`chart-down` color volume, `chart-long`/`chart-short` color candles and position markers.
