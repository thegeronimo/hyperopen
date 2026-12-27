import { expect, test } from "../support/guarded_test.mjs";
import { dispatch } from "../support/hyperopen.mjs";
import { installOutcomeWorld, seedReadySession } from "../support/outcome_markets_world.mjs";

const desktop = { width: 1440, height: 900 };
const storageKey = "hyperopen:trade-panes:v1";

const byRole = (page, role) => page.locator(`[data-role='${role}']`);
const bookLine = (page) => byRole(page, "trade-pane-line-book");
const accountLine = (page) => byRole(page, "trade-pane-line-account");
const corner = (page) => byRole(page, "trade-pane-corner");
const sizeLabel = (page) => byRole(page, "trade-pane-label");
const accountToggle = (page) => byRole(page, "account-panel-toggle");

async function chartIsUp(page) {
  await expect(
    page.locator("[data-parity-id='chart-canvas'] .tv-lightweight-charts"),
    "the chart mounts once its candle request answers"
  ).toBeVisible({ timeout: 20_000 });
}

async function openTrade(page, viewport = desktop) {
  await page.setViewportSize(viewport);
  await page.goto("/trade");
  await chartIsUp(page);
}

async function openTradeFromAnotherPage(page, viewport = desktop) {
  await page.setViewportSize(viewport);
  await page.goto("/referrals");
  await page.locator("header").getByRole("link", { name: "Trade", exact: true }).first().click();
  await chartIsUp(page);
}

async function reload(page) {
  await page.reload();
  await chartIsUp(page);
}

function panes(page) {
  return page.evaluate((key) => {
    const size = (id) => document.querySelector(`[data-parity-id='${id}']`).getBoundingClientRect();
    return {
      book: Math.round(size("trade-orderbook-panel").width),
      account: Math.round(size("trade-account-tables-panel").height),
      saved: JSON.parse(localStorage.getItem(key) ?? "{}")
    };
  }, storageKey);
}

async function expectPanes(page, expected, message) {
  await expect.poll(() => panes(page), { message }).toEqual(expected);
}

async function drag(page, from, { dx = 0, dy = 0 }, whileHeld = async () => {}) {
  await page.mouse.move(from.x, from.y);
  await page.mouse.down();
  await page.mouse.move(from.x + dx, from.y + dy, { steps: 8 });
  await whileHeld();
  await page.mouse.up();
}

async function middleOf(locator) {
  const box = await locator.boundingBox();
  return { x: box.x + box.width / 2, y: box.y + box.height / 2 };
}

function recordPaintedBars(page) {
  return page.evaluate(
    () =>
      new Promise((firstPaint) => {
        const everyFrame = document.body.appendChild(document.createElement("div"));
        everyFrame.style.cssText = "position:fixed;height:1px;width:1px";
        globalThis.paintedBars = [];
        new ResizeObserver(() => {
          const bar = document.querySelector("[data-parity-id='market-strip']").getBoundingClientRect();
          const shown = `${innerWidth < 1024 ? "phone" : "desktop"} ${Math.round(bar.height)}`;
          if (globalThis.paintedBars.at(-1) !== shown) globalThis.paintedBars.push(shown);
          firstPaint();
        }).observe(everyFrame);
        const next = () => {
          everyFrame.style.width = everyFrame.style.width === "1px" ? "2px" : "1px";
          requestAnimationFrame(next);
        };
        next();
      })
  );
}

function chartRows(page) {
  return page.evaluate(() => {
    const [price, line, volume] = [
      ...document.querySelectorAll("[data-parity-id='chart-canvas'] .tv-lightweight-charts table > tr")
    ].map((row) => row.getBoundingClientRect());
    return {
      price: Math.round(price.height),
      volume: Math.round(volume.height),
      line: { x: line.left + 300, y: line.top + line.height / 2 }
    };
  });
}

test.describe("trade page panes", () => {
  test.beforeEach(({ page }) => installOutcomeWorld(page, { candles: true, extraPerps: 40 }));

  test("the order book's width follows the pointer and survives a reload @regression", async ({ page }) => {
    await openTrade(page);
    await expectPanes(page, { book: 280, account: 270, saved: {} });

    await drag(page, await middleOf(bookLine(page)), { dx: -132 }, async () => {
      await expect(sizeLabel(page)).toContainText("Order book 412 px");
      await expectPanes(page, { book: 412, account: 270, saved: {} }, "nothing is saved mid-drag");
    });
    await expectPanes(page, { book: 412, account: 270, saved: { "book-width": 412 } });
    await expect(sizeLabel(page)).toHaveCount(0);

    await reload(page);
    await expectPanes(page, { book: 412, account: 270, saved: { "book-width": 412 } });

    await bookLine(page).dblclick();
    await expectPanes(page, { book: 280, account: 270, saved: {} }, "a double-click is the default");
  });

  test("the corner moves both lines and Escape puts them back @regression", async ({ page }) => {
    await openTrade(page);

    await drag(page, await middleOf(corner(page)), { dx: -60, dy: -60 }, async () => {
      await expect(sizeLabel(page)).toContainText("Order book 340 px");
      await page.keyboard.press("Escape");
      await expectPanes(page, { book: 280, account: 270, saved: {} });
    });
    await expectPanes(page, { book: 280, account: 270, saved: {} }, "letting go after Escape saves nothing");

    await drag(page, await middleOf(corner(page)), { dx: -60, dy: -60 });
    await expectPanes(page, {
      book: 340,
      account: 330,
      saved: { "book-width": 340, "account-share": 0.4193 }
    });
  });

  test("the account panel shrinks to its tabs and a tab brings it back @regression", async ({ page }) => {
    await openTrade(page);
    await drag(page, await middleOf(accountLine(page)), { dy: -100 });
    const saved = { "account-share": 0.4701 };
    await expectPanes(page, { book: 280, account: 370, saved });

    await drag(page, await middleOf(accountLine(page)), { dy: 330 }, async () => {
      await expect(sizeLabel(page)).toContainText("Tabs only");
    });
    await expectPanes(page, { book: 280, account: 50, saved: { ...saved, "account-hidden?": true } });
    await expect(accountToggle(page)).toHaveAttribute("aria-expanded", "false");

    const positions = byRole(page, "account-info-tab-positions");
    await positions.click();
    await expectPanes(page, { book: 280, account: 370, saved }, "at the height it had");
    await expect(positions).toHaveAttribute("aria-pressed", "true");

    await accountToggle(page).click();
    await expectPanes(page, { book: 280, account: 50, saved: { ...saved, "account-hidden?": true } });
  });

  test("the funding filter shows whole, and scrolls in the lowest panel @regression", async ({ page }) => {
    await openTrade(page);
    test.skip(!(await page.evaluate(() => globalThis.cljs?.core)), "its test wallet needs a development build");
    await seedReadySession(page);
    const panel = page.locator("[data-parity-id='trade-account-tables-panel']");
    await byRole(page, "account-info-tab-funding-history").click();
    await expect(panel.getByText("No funding history")).toBeVisible();
    await panel.getByRole("button", { name: "Filter", exact: true }).click();

    const apply = panel.getByRole("button", { name: "Apply", exact: true });
    const applyIsInReach = () =>
      apply.evaluate((button) => {
        const { left, top, width, height } = button.getBoundingClientRect();
        return button.contains(document.elementFromPoint(left + width / 2, top + height / 2));
      });
    await expect.poll(applyIsInReach, "at the default height").toBe(true);

    await drag(page, await middleOf(accountLine(page)), { dy: 120 });
    await expect.poll(async () => (await panes(page)).account).toBe(160);
    await panel.getByText("Start Time").hover();
    await page.mouse.wheel(0, 400);
    await expect.poll(applyIsInReach, "scrolled to its end in the lowest panel").toBe(true);
  });

  test("the chart's menus open over a tall account panel @regression", async ({ page }) => {
    await openTrade(page);
    await drag(page, await middleOf(accountLine(page)), { dy: -400 });
    await expect.poll(async () => (await panes(page)).account, "as tall as the chart allows").toBe(462);

    const chart = page.locator("[data-parity-id='trade-chart-panel']");
    const lastTimeframe = chart.getByRole("button", { name: "1 month" });
    await chart.getByRole("button", { name: "▼" }).click();
    const hour = await middleOf(chart.getByRole("button", { name: "1 hour" }));
    await page.mouse.move(hour.x, hour.y);
    await page.mouse.wheel(0, 2000);
    await expect
      .poll(async () => {
        const { x, y } = await middleOf(lastTimeframe);
        return lastTimeframe.evaluate((item, [left, top]) => document.elementFromPoint(left, top) === item, [x, y]);
      }, "nothing covers the last timeframe once the menu is scrolled to its end")
      .toBe(true);

    const month = await middleOf(lastTimeframe);
    await page.mouse.click(month.x, month.y);
    await expect(chart.getByRole("button", { name: "1M", exact: true })).toBeVisible();
  });

  test("keys, the size menu and Trading Settings change the sizes too @regression", async ({ page }) => {
    await openTrade(page);

    await bookLine(page).press("Enter");
    await expect(byRole(page, "trade-pane-menu-default"), "focus moves to the size in use").toBeFocused();
    await page.keyboard.press("Escape");
    await expect(byRole(page, "trade-pane-menu")).toHaveCount(0);
    await expect(bookLine(page), "and back to the line").toBeFocused();

    await bookLine(page).press("Shift+ArrowLeft");
    await expect(bookLine(page)).toHaveAttribute("aria-valuenow", "330");
    await expectPanes(page, { book: 330, account: 270, saved: { "book-width": 330 } });

    await bookLine(page).click();
    await byRole(page, "trade-pane-menu-book-and-trades").click();
    await expectPanes(page, { book: 520, account: 270, saved: { "book-width": 520 } });
    await expect(byRole(page, "orderbook-beside-trades"), "the trades list joins the book").toBeVisible();

    await byRole(page, "header-settings-button").click();
    const row = byRole(page, "trading-settings-pane-sizes-row");
    await expect(row).toContainText("Order book 520 px, account 7 rows");
    await row.getByRole("button", { name: "Reset pane sizes" }).click();
    await expect(row).toContainText("Order book 280 px, account 7 rows");
    await expectPanes(page, { book: 280, account: 270, saved: {} });
  });

  test("the lines work for a visitor from another page, and a slow double-click resets @regression", async ({ page }) => {
    await openTradeFromAnotherPage(page);
    await expect(bookLine(page), "the page is measured").toHaveAttribute("aria-valuenow", "280");

    await bookLine(page).press("Shift+ArrowLeft");
    await expectPanes(page, { book: 330, account: 270, saved: { "book-width": 330 } });
    const line = await middleOf(bookLine(page));
    await page.mouse.click(line.x, line.y);
    await expect(byRole(page, "trade-pane-menu")).toBeVisible();
    await page.mouse.down({ clickCount: 2 });
    await page.mouse.up({ clickCount: 2 });
    await expectPanes(page, { book: 280, account: 270, saved: {} }, "the second click means the default");
    await expect(byRole(page, "trade-pane-menu")).toHaveCount(0);

    await bookLine(page).press("Enter");
    await byRole(page, "trade-pane-menu-wide").evaluate((item) => {
      for (const detail of [1, 2]) item.dispatchEvent(new MouseEvent("click", { bubbles: true, detail }));
    });
    await expectPanes(page, { book: 400, account: 270, saved: { "book-width": 400 } }, "a double-clicked choice stays");
  });

  test("a drag ends when its line goes away @regression", async ({ page }) => {
    await openTrade(page);
    const grid = byRole(page, "trade-grid");
    const pressBookLine = async () => {
      const line = await middleOf(bookLine(page));
      await page.mouse.move(line.x, line.y);
      await page.mouse.down();
      await page.mouse.move(line.x - 100, line.y, { steps: 4 });
      await expect(grid).toHaveAttribute("data-trade-pane-drag", "book");
    };

    await pressBookLine();
    await page.setViewportSize({ width: 900, height: 900 });
    await expect(bookLine(page)).toHaveCount(0);
    await page.mouse.up();
    await page.setViewportSize(desktop);
    await expect(grid).not.toHaveAttribute("data-trade-pane-drag");
    await expectPanes(page, { book: 280, account: 270, saved: {} }, "a window that changes ends the drag");

    await openTradeFromAnotherPage(page);
    await pressBookLine();
    await page.goBack();
    await expect(page.locator("[data-parity-id='trade-root']")).toHaveCount(0);
    await page.mouse.up();
    await page.goForward();
    await chartIsUp(page);
    await expect(grid).not.toHaveAttribute("data-trade-pane-drag");
    await expectPanes(page, { book: 280, account: 270, saved: {} }, "so does leaving the page");
  });

  test("larger browser text leaves the chart more room @regression", async ({ page }) => {
    await openTrade(page);
    await page.addStyleTag({ content: "html { font-size: 20px; }" });
    const tallest = (await byRole(page, "trade-grid").boundingBox()).height - 406;
    const expectTallest = (message) => expect.poll(async () => (await panes(page)).account, { message }).toBe(tallest);

    await drag(page, await middleOf(accountLine(page)), { dy: -600 }, () => expectTallest("while the line is held"));
    await expectTallest("once it is let go");
    await expect(accountLine(page)).toHaveAttribute("aria-valuenow", `${tallest}`);
  });

  test.describe("by touch", () => {
    test.use({ hasTouch: true });

    test("the account line's menu opens clear of the finger on its handle @regression", async ({ page }) => {
      await openTrade(page);
      const grip = await middleOf(accountLine(page).locator(".pane-grip"));
      await page.touchscreen.tap(grip.x, grip.y - 25);

      const menu = byRole(page, "trade-pane-menu");
      await expect(menu).toBeVisible();
      const { y, height } = await menu.boundingBox();
      expect(y + height, "above the 44 px touch target").toBeLessThan(grip.y - 42);
    });
  });

  test("the chart remembers how much of it is volume @regression", async ({ page }) => {
    await openTrade(page);
    const before = await chartRows(page);
    expect(before.volume / (before.price + before.volume)).toBeCloseTo(1 / 3, 1);

    await drag(page, before.line, { dy: 50 });
    await expect.poll(async () => (await panes(page)).saved["volume-share"]).toBeCloseTo(0.2, 1);
    const after = await chartRows(page);
    expect(after.volume).toBe(before.volume - 50);

    await reload(page);
    await expect.poll(async () => (await chartRows(page)).volume).toBe(after.volume);

    await accountToggle(page).click();
    await expect
      .poll(async () => {
        const { price, volume } = await chartRows(page);
        return Math.round((100 * volume) / (price + volume));
      }, "a taller chart keeps the split")
      .toBe(Math.round((100 * after.volume) / (after.price + after.volume)));
  });

  test("the chart's price line keeps clear of the price axis in a narrow chart @regression", async ({ page }) => {
    await openTrade(page);
    const priceLine = () =>
      page.evaluate(() => {
        const chart = document.querySelector("[data-parity-id='chart-canvas']");
        const axis = chart.querySelector(".tv-lightweight-charts table > tr > td:last-child");
        const parts = [...chart.querySelectorAll(".chart-legend-name, .chart-legend-values > *")].map((part) =>
          part.getBoundingClientRect()
        );
        return {
          lines: new Set(parts.map((part) => Math.round(part.top + part.height / 2))).size,
          clear: Math.max(...parts.map((part) => part.right)) <= axis.getBoundingClientRect().left
        };
      });
    await expect.poll(priceLine).toEqual({ lines: 1, clear: true });

    await drag(page, await middleOf(bookLine(page)), { dx: -240 });
    await expect.poll(priceLine, { message: "beside a book with trades" }).toEqual({ lines: 2, clear: true });
    await bookLine(page).press("End");
    await expect.poll(priceLine, { message: "beside the widest book" }).toEqual({ lines: 2, clear: true });
  });

  test("a risk detail grows the account panel until the trader picks a height @regression", async ({ page }) => {
    await openTrade(page);
    test.skip(!(await page.evaluate(() => globalThis.cljs?.core)), "its risk detail needs a development build");
    await seedReadySession(page);
    await dispatch(page, [":actions/select-account-info-tab", ":positions"]);
    await dispatch(page, [":actions/position-risk", ":view", ":risk"]);
    const showDetail = (coin) => dispatch(page, [":actions/position-risk", ":expand", coin]);

    await showDetail("BTC");
    await expectPanes(page, { book: 280, account: 436, saved: {} });
    await accountLine(page).press("ArrowDown");
    const chosen = { book: 280, account: 426, saved: { "account-share": 0.5413 } };
    await expectPanes(page, chosen, "a key starts from the height on screen");

    await showDetail(null);
    await expectPanes(page, chosen, "the chosen height stays without the detail");
    await showDetail("BTC");
    await expectPanes(page, chosen, "and with it");

    await accountLine(page).dblclick({ position: { x: 60, y: 4 } });
    await expectPanes(page, { book: 280, account: 436, saved: {} }, "a double-click is the detail's default");
    await showDetail(null);
    await expectPanes(page, { book: 280, account: 270, saved: {} });
  });

  test("a narrower window has one line and a phone has none @regression", async ({ page }) => {
    await openTrade(page, { width: 1100, height: 900 });
    await expect(bookLine(page)).toBeHidden();
    await expect(corner(page)).toBeHidden();
    await drag(page, await middleOf(accountLine(page)), { dy: 400 });
    await expectPanes(page, { book: 320, account: 192, saved: { "account-share": 0.244 } }, "never tabs only");

    await page.setViewportSize({ width: 390, height: 844 });
    await expect(accountLine(page)).toHaveCount(0);
  });

  test("the market bar never drops out while the window changes size @regression", async ({ page }) => {
    await openTrade(page);
    await recordPaintedBars(page);
    const expected = ["desktop 54"];
    for (const [width, bar] of [[1000, "phone 67"], [1100, "desktop 54"], [768, "phone 67"], [1440, "desktop 54"]]) {
      await page.setViewportSize({ width, height: 900 });
      expected.push(bar);
      await expect
        .poll(() => page.evaluate(() => globalThis.paintedBars), { message: `painted up to ${width} px` })
        .toEqual(expected);
    }
  });

  test("the open market list changes with the window's size @regression", async ({ page }) => {
    await openTrade(page);
    const desktopList = byRole(page, "asset-selector-desktop-dropdown");
    const phoneList = byRole(page, "asset-selector-mobile-overlay");
    await byRole(page, "active-asset-selector-cell").getByRole("button").first().click();
    await expect(desktopList).toBeVisible();
    await page.setViewportSize({ width: 1000, height: 900 });
    await expect(phoneList).toBeVisible();
    await expect(desktopList).toHaveCount(0);
    await page.setViewportSize(desktop);
    await expect(desktopList).toBeVisible();
    await expect(phoneList).toHaveCount(0);
  });

  test("the market bar keeps its height and the market list fills the window @regression", async ({ page }) => {
    for (const viewport of [{ width: 1280, height: 700 }, desktop]) {
      await openTrade(page, viewport);
      const bar = await page.locator("[data-parity-id='market-strip']").boundingBox();
      expect(bar.height, `market bar at ${viewport.width}`).toBe(54);

      await byRole(page, "active-asset-selector-cell").getByRole("button").first().click();
      const list = byRole(page, "asset-selector-desktop-dropdown");
      const rows = list.locator("[data-role='asset-selector-scroll-container']");
      const listHeight = async () => Math.round((await rows.boundingBox()).height);
      const bottom = async () => {
        const box = await list.boundingBox();
        return box.y + box.height;
      };
      await expect.poll(listHeight, { timeout: 15_000 }).toBe(viewport.height - 400);
      expect(await bottom()).toBeLessThan(viewport.height);

      await byRole(page, "asset-selector-include-outcomes").click();
      await expect(byRole(page, "all-tab-outcome-events")).toBeVisible({ timeout: 15_000 });
      expect(await bottom(), "with the outcome events above it").toBeLessThan(viewport.height);
      await byRole(page, "asset-selector-include-outcomes").click();
    }
  });
});
