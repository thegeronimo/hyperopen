import { expect, test } from "../support/guarded_test.mjs";
import { dispatch, visitRoute, waitForIdle } from "../support/hyperopen.mjs";
import {
  keyword,
  optimizerPath,
  optimizerUiPath,
  seedOptimizerState,
  seedPatch,
  stringMap
} from "../support/optimizer_state.mjs";
import { installOutcomeWorld } from "../support/outcome_markets_world.mjs";

const desktop = { width: 1440, height: 900 };
const storageKey = "hyperopen:optimizer-panes:v1";
const book = [
  { id: "perp:BTC", label: "Hyperliquidity Provider (HLP)", current: 0.25, target: 1.358, correlation: 0.35 },
  { id: "perp:FARTCOIN", label: "HyperTwinGrowthStrategies", current: -2.27, target: -1.16, correlation: -0.28 },
  { id: "perp:HYPE", label: "HYPE", current: 0.12, target: 0.107, correlation: 0.3 }
];
const bookNames = book.map(({ label }) => label);
const largerBook = [...book, { id: "perp:SOL", label: "SOL", current: 0, target: 0.21, correlation: 0.2 }];

const byRole = (page, role) => page.locator(`[data-role='portfolio-optimizer-${role}']`);
const line = (page) => byRole(page, "results-pane-line-table");
const grip = (page) => line(page).locator(".pane-grip");
const menu = (page) => byRole(page, "results-pane-menu");
const sizeLabel = (page) => byRole(page, "results-pane-label");
const grid = (page) => byRole(page, "results-grid");
const allocationRows = (page) => page.locator("[data-role^='portfolio-optimizer-target-exposure-asset-']:is(tr)");

function equalRiskResult(assets) {
  const ids = assets.map(({ id }) => id);
  const byAsset = (valueOf) => stringMap(assets.map((asset) => [asset.id, valueOf(asset)]));
  const share = 1 / assets.length;
  const diversification = {
    "modeled-volatility": 0.28,
    "all-move-together-volatility": 0.6,
    "zero-correlation-volatility": 0.35,
    "reduction-vs-all-move-together": 0.32,
    "reduction-ratio-vs-all-move-together": 0.53,
    "modeled-minus-zero-correlation": -0.07
  };
  return {
    status: keyword("solved"),
    "scenario-id": "draft",
    "as-of-ms": Date.now(),
    "instrument-ids": ids,
    "labels-by-instrument": byAsset(({ label }) => label),
    "current-weights": assets.map(({ current }) => current),
    "target-weights": assets.map(({ target }) => target),
    "current-weights-by-instrument": byAsset(({ current }) => current),
    "target-weights-by-instrument": byAsset(({ target }) => target),
    "current-expected-return": 0.1,
    "current-volatility": 0.35,
    "expected-return": 0.12,
    volatility: 0.28,
    performance: { "in-sample-sharpe": 0.43, "shrunk-sharpe": 0.2 },
    solver: { strategy: keyword("sequential-equal-risk"), "objective-kind": keyword("equal-risk") },
    frontier: [],
    diagnostics: {
      "gross-exposure": 0.69,
      "net-exposure": 0.24,
      "effective-n": assets.length,
      turnover: 0.19,
      "binding-constraints": [],
      "covariance-conditioning": { status: keyword("ok") }
    },
    "risk-contributions": {
      method: keyword("signed-euler-volatility"),
      "instrument-ids": ids,
      "relative-contributions": assets.map(() => share),
      "relative-contributions-by-instrument": byAsset(() => share),
      "target-relative-contributions-by-instrument": byAsset(() => share),
      "rms-error": 0.004,
      "max-absolute-error": 0.007,
      "negative-contribution-count": 0,
      quality: keyword("exact")
    },
    "risk-structure": {
      method: keyword("signed-euler-decomposition"),
      "portfolio-volatility": 0.28,
      "current-diversification": diversification,
      "target-diversification": diversification,
      "standalone-share-by-instrument": byAsset(() => share + 0.12),
      "diversification-share-by-instrument": byAsset(() => -0.12),
      "pnl-portfolio-correlation-by-instrument": byAsset(({ correlation }) => correlation),
      correlation: {
        "instrument-ids": ids,
        matrix: ids.map((row) => ids.map((column) => (row === column ? 1 : 0.4))),
        "hidden-count": 0
      }
    }
  };
}

async function showResult(page, assets) {
  await seedOptimizerState(page, [
    seedPatch(optimizerPath("draft"), {
      id: "draft-current",
      name: "Results panes",
      universe: assets.map(({ id, label }) => {
        const coin = id.replace("perp:", "");
        return {
          "instrument-id": id,
          "market-type": keyword("perp"),
          coin,
          symbol: `${coin}-USDC`,
          name: label
        };
      }),
      objective: { kind: keyword("equal-risk") },
      "return-model": { kind: keyword("historical-mean") },
      "risk-model": { kind: keyword("sample-covariance") },
      constraints: { "long-only?": false, "max-asset-weight": 2, "gross-max": 4 },
      metadata: { "dirty?": false }
    }),
    seedPatch(optimizerPath("active-scenario"), { "loaded-id": null, status: keyword("computed") }),
    seedPatch(optimizerPath("last-successful-run"), {
      "request-signature": null,
      "computed-at-ms": Date.now(),
      result: equalRiskResult(assets)
    }),
    seedPatch(optimizerPath("run-state"), { status: keyword("succeeded") }),
    seedPatch(optimizerUiPath("results-tab"), keyword("recommendation"))
  ]);
  await expect(allocationRows(page)).toHaveCount(assets.length);
}

async function openResults(page, viewport = desktop) {
  await page.setViewportSize(viewport);
  await visitRoute(page, "/portfolio/optimize/draft");
  await showResult(page, book);
  await expect(line(page)).toHaveAttribute("aria-valuenow", /\d+/);
}

function panes(page) {
  return page.evaluate((key) => {
    const width = (role) =>
      Math.round(document.querySelector(`[data-role='portfolio-optimizer-${role}']`).getBoundingClientRect().width);
    return {
      table: width("results-left-panel"),
      charts: width("results-center-panel"),
      saved: JSON.parse(localStorage.getItem(key) ?? "{}")
    };
  }, storageKey);
}

async function expectPanes(page, expected, message) {
  await expect.poll(() => panes(page), { message }).toEqual(expected);
}

function allocationTable(page) {
  return byRole(page, "target-exposure-table").evaluate((section) => {
    const table = section.querySelector("table");
    const { clientWidth, scrollWidth } = table.parentElement;
    return {
      cutOff: scrollWidth - clientWidth,
      columns: [...table.querySelectorAll("thead th")].filter((cell) => cell.getClientRects().length > 0).length,
      names: [...table.querySelectorAll("[data-role^='portfolio-optimizer-target-exposure-group-']")].map(
        (name) => name.textContent
      )
    };
  });
}

function linesOfName(page, name) {
  return allocationRows(page)
    .getByText(name, { exact: true })
    .evaluate((node) => {
      const text = document.createRange();
      text.selectNodeContents(node);
      return text.getClientRects().length;
    });
}

async function middleOf(locator) {
  const box = await locator.boundingBox();
  return { x: box.x + box.width / 2, y: box.y + box.height / 2 };
}

async function drag(page, dx, whileHeld = async () => {}) {
  const from = await middleOf(grip(page));
  await page.mouse.move(from.x, from.y);
  await page.mouse.down();
  await page.mouse.move(from.x + dx, from.y + 10, { steps: 8 });
  await whileHeld(from);
  await page.mouse.up();
}

test.describe("optimizer results panes", () => {
  test.beforeEach(async ({ page, baseURL }) => {
    const isElsewhere = (url) => url.origin !== new URL(baseURL).origin;
    await page.route(isElsewhere, (route) => route.abort());
    await installOutcomeWorld(page);
  });

  test("the allocation table shows every column at its default width @regression", async ({ page }) => {
    await openResults(page);
    for (const [width, charts] of [[1280, 780], [1440, 940], [1536, 716], [1920, 1100]]) {
      await page.setViewportSize({ width, height: 900 });
      await expectPanes(page, { table: 500, charts, saved: {} }, `in a ${width} px window`);
      await expect.poll(() => allocationTable(page)).toEqual({ cutOff: 0, columns: 7, names: bookNames });
    }

    await page.setViewportSize({ width: 1279, height: 900 });
    await expectPanes(page, { table: 1279, charts: 1279, saved: {} }, "one above the other in a narrower window");
    await expect(line(page)).toBeHidden();
  });

  test("larger browser text does not break names into single letters @regression", async ({ page }) => {
    await openResults(page);
    expect(await linesOfName(page, "HyperTwinGrowthStrategies"), "one word of 25 letters").toBeLessThan(5);
    await page.addStyleTag({ content: "html { font-size: 24px; }" });
    expect(await linesOfName(page, "HyperTwinGrowthStrategies")).toBeLessThan(7);
    expect(await linesOfName(page, "HYPE")).toBe(1);
  });

  test("the table's width follows the pointer and survives a reload @regression", async ({ page }) => {
    await openResults(page);
    await drag(page, 120, async () => {
      await expect(sizeLabel(page)).toContainText("Table 620 px");
      await expectPanes(page, { table: 620, charts: 820, saved: {} }, "nothing is saved mid-drag");
    });
    await expectPanes(page, { table: 620, charts: 820, saved: { "table-width": 620 } });
    await expect(sizeLabel(page)).toHaveCount(0);

    await openResults(page);
    await expectPanes(page, { table: 620, charts: 820, saved: { "table-width": 620 } });

    await grip(page).dblclick();
    await expectPanes(page, { table: 500, charts: 940, saved: {} }, "a double-click is the default");
  });

  test("the line stops where the charts or the table get too narrow @regression", async ({ page }) => {
    await openResults(page);
    await drag(page, 700, async () => {
      await expect(sizeLabel(page)).toContainText("Charts are at their narrowest");
      await page.keyboard.press("Escape");
      await expectPanes(page, { table: 500, charts: 940, saved: {} }, "Escape puts the line back");
    });
    await expectPanes(page, { table: 500, charts: 940, saved: {} }, "letting go after Escape saves nothing");

    await drag(page, 700);
    await expectPanes(page, { table: 880, charts: 560, saved: { "table-width": 880 } });
    await page.setViewportSize({ width: 1536, height: 900 });
    await expectPanes(
      page,
      { table: 656, charts: 560, saved: { "table-width": 880 } },
      "a window with less room fits the width without overwriting it"
    );

    await line(page).press("Home");
    await expectPanes(page, { table: 420, charts: 796, saved: { "table-width": 420 } });
    expect(await allocationTable(page), "only the change bars leave").toEqual({
      cutOff: 0,
      columns: 6,
      names: bookNames
    });
  });

  test("keys and the size menu work wherever the results are scrolled to @regression", async ({ page }) => {
    await openResults(page);
    await line(page).press("Enter");
    await expect(byRole(page, "results-pane-menu-default"), "focus moves to the size in use").toBeFocused();
    await page.keyboard.press("Escape");
    await expect(menu(page)).toHaveCount(0);
    await expect(line(page), "and back to the line").toBeFocused();

    await line(page).press("Shift+ArrowRight");
    await expect(line(page)).toHaveAttribute("aria-valuenow", "550");
    await expectPanes(page, { table: 550, charts: 890, saved: { "table-width": 550 } });

    const root = page.locator("[data-parity-id='app-root']");
    await root.evaluate((node) => node.scrollTo(0, 500));
    expect(await root.evaluate((node) => node.scrollTop), "the results are taller than the window").toBe(500);
    await expect(grip(page)).toBeInViewport({ ratio: 1 });
    await grip(page).click();
    await expect(menu(page)).toBeInViewport({ ratio: 1 });
    await byRole(page, "results-pane-menu-wide").click();
    await expectPanes(page, { table: 640, charts: 800, saved: { "table-width": 640 } });
    const moved = Math.abs((await root.evaluate((node) => node.scrollTop)) - 500);
    expect(moved, "the page keeps its place, give or take the rows that changed height").toBeLessThan(60);
  });

  test("a new result leaves the menu and a drag alone, and leaving the results ends both @regression", async ({
    page
  }) => {
    await openResults(page);
    const height = async () => (await grid(page).boundingBox()).height;
    const showTab = (name) => dispatch(page, [":actions/set-portfolio-optimizer-results-tab", `:${name}`]);
    const before = await height();
    await grip(page).click();
    await expect(byRole(page, "results-pane-menu-default")).toBeFocused();
    await showResult(page, largerBook);
    expect(await height(), "the results grew").toBeGreaterThan(before);
    await waitForIdle(page, { quietMs: 400, timeoutMs: 8_000, pollMs: 50 });
    await expect(byRole(page, "results-pane-menu-default"), "the menu is still in use").toBeFocused();

    await showTab("inputs");
    await expect(grid(page)).toHaveCount(0);
    await showTab("recommendation");
    await expect(line(page)).toBeVisible();
    await expect(menu(page), "the menu does not come back with the results").toHaveCount(0);

    await drag(page, 120, async (from) => {
      await showResult(page, book);
      await waitForIdle(page, { quietMs: 400, timeoutMs: 8_000, pollMs: 50 });
      await page.mouse.move(from.x + 160, from.y + 10);
      await expectPanes(page, { table: 660, charts: 780, saved: {} }, "the line stays with the pointer");
      await showTab("inputs");
      await expect(grid(page)).toHaveCount(0);
    });
    await showTab("recommendation");
    await expectPanes(page, { table: 500, charts: 940, saved: {} }, "leaving mid-drag saves nothing");
    await drag(page, 60);
    await expectPanes(page, { table: 560, charts: 880, saved: { "table-width": 560 } }, "and the line still works");
  });

  test.describe("by touch", () => {
    test.use({ hasTouch: true });

    test("the grip opens the menu and the page still scrolls from the line @regression", async ({ page }) => {
      await openResults(page);
      await expect(line(page)).toHaveCSS("touch-action", "pan-y");
      const { x, y } = await middleOf(grip(page));
      await page.touchscreen.tap(x + 18, y - 18);
      await expect(menu(page)).toBeVisible();
      expect((await menu(page).boundingBox()).x, "clear of the 44 px touch target").toBeGreaterThan(x + 22);
    });
  });
});
