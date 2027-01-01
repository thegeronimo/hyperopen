import { expect, test } from "../support/guarded_test.mjs";
import { visitRoute, waitForIdle } from "../support/hyperopen.mjs";
import { installWsSimulator } from "../support/ws_simulator.mjs";

const SUPPORT_ADDRESS = "0x1111111111111111111111111111111111111111";

test.setTimeout(90_000);

async function seedConnectionDiagnosticsState(page, mode = "online", options = {}) {
  await page.evaluate(
    ({ mode, address, open }) => {
      const c = globalThis.cljs?.core;
      const store = globalThis.hyperopen?.system?.store;

      if (!c || !store) {
        throw new Error("Hyperopen store or cljs core unavailable");
      }

      const keyword = c.keyword;
      const kwPath = (...segments) =>
        c.PersistentVector.fromArray(segments.map((segment) => keyword(segment)), true);
      const map = (entries) =>
        c.PersistentArrayMap.fromArray(
          entries.flatMap(([key, value]) => [keyword(key), value]),
          true
        );
      const streamKey = (...segments) => c.PersistentVector.fromArray(segments, true);
      const live = keyword("live");
      const delayed = keyword("delayed");
      const healthModeDelayed = mode === "delayed";
      const generatedAt = healthModeDelayed ? 40_000 : 10_000;
      const transport = map([
        ["state", keyword("connected")],
        ["freshness", healthModeDelayed ? delayed : live],
        ["last-recv-at-ms", healthModeDelayed ? 32_000 : 9_500],
        ["expected-traffic?", true],
        [
          "last-close",
          map([
            ["code", 1006],
            ["reason", "abnormal close"],
            ["at-ms", 8_000]
          ])
        ]
      ]);
      const groups = c.PersistentArrayMap.fromArray(
        [
          keyword("orders_oms"),
          map([["worst-status", keyword("idle")]]),
          keyword("market_data"),
          map([["worst-status", healthModeDelayed ? delayed : live]]),
          keyword("account"),
          map([["worst-status", keyword("event-driven")]])
        ],
        true
      );
      const streams = c.PersistentArrayMap.fromArray(
        [
          streamKey("trades", "BTC", null, null, null),
          map([
            ["group", keyword("market_data")],
            ["topic", "trades"],
            ["subscribed?", true],
            ["status", healthModeDelayed ? delayed : live],
            ["last-payload-at-ms", healthModeDelayed ? 30_000 : 9_300],
            ["stale-threshold-ms", 10_000],
            ["message-count", 12],
            ["descriptor", map([["type", "trades"], ["coin", "BTC"]])]
          ]),
          streamKey("openOrders", null, address, null, null),
          map([
            ["group", keyword("orders_oms")],
            ["topic", "openOrders"],
            ["subscribed?", true],
            ["status", keyword("idle")],
            ["last-payload-at-ms", 9_000],
            ["stale-threshold-ms", 8_000],
            ["message-count", 3],
            ["descriptor", map([["type", "openOrders"], ["user", address]])]
          ])
        ],
        true
      );
      const health = map([
        ["generated-at-ms", generatedAt],
        ["transport", transport],
        ["groups", groups],
        ["streams", streams],
        [
          "market-projection",
          map([
            ["score", 86],
            ["penalty", 14],
            ["recent-flushes", c.PersistentVector.EMPTY]
          ])
        ]
      ]);
      let nextState = c.deref(store);
      nextState = c.assoc_in(nextState, kwPath("websocket", "health"), health);
      nextState = c.assoc_in(nextState, kwPath("websocket-ui", "diagnostics-open?"), Boolean(open));
      nextState = c.assoc_in(nextState, kwPath("websocket-ui", "copy-status"), null);
      nextState = c.assoc_in(nextState, kwPath("websocket-ui", "reconnect-count"), 2);
      nextState = c.assoc_in(
        nextState,
        kwPath("websocket-ui", "diagnostics-timeline"),
        c.PersistentVector.fromArray(
          [
            map([
              ["event", keyword("connected")],
              ["at-ms", 9_000],
              ["details", map([["source", "playwright"]])]
            ])
          ],
          true
        )
      );
      c.reset_BANG_(store, nextState);
    },
    { mode, address: SUPPORT_ADDRESS, open: Boolean(options.open) }
  );
  await waitForIdle(page, { quietMs: 150, timeoutMs: 4_000, pollMs: 50 });
}

test("footer connection diagnostics opens as trader-first popover @smoke", async ({ page, context }) => {
  await context.grantPermissions(["clipboard-read", "clipboard-write"]);
  await visitRoute(page, "/trade");
  await seedConnectionDiagnosticsState(page, "online");

  const trigger = page.locator("[data-role='footer-connection-meter-button']");
  await expect(trigger).toBeVisible();
  await expect(trigger.locator("[data-role='footer-connection-meter-bar']")).toHaveCount(4);
  await expect(trigger).toHaveAttribute("aria-expanded", "false");
  await expect(trigger).toContainText("Online");
  await expect(trigger).not.toContainText(/\d+ms/);

  await seedConnectionDiagnosticsState(page, "online", { open: true });
  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  await expect(popover).toBeVisible();
  await expect(trigger).toHaveAttribute("aria-expanded", "true");
  await expect(popover).toHaveAttribute("role", "dialog");
  await expect(popover).toHaveAttribute("aria-label", "Connection status");
  await expect.poll(async () => Math.round((await popover.boundingBox())?.width || 0)).toBe(380);
  await expect
    .poll(async () => {
      const triggerBox = await trigger.boundingBox();
      const popoverBox = await popover.boundingBox();
      return Math.round(Math.abs((popoverBox?.x || 0) - (triggerBox?.x || 0)));
    })
    .toBeLessThanOrEqual(12);
  await expect(popover.getByRole("heading", { name: "Connected", exact: true })).toBeVisible();
  await expect(popover.getByText("Prices and order book", { exact: true })).toBeVisible();
  await expect(popover.getByText("Orders and fills", { exact: true })).toBeVisible();
  await expect(popover.getByText("Balances and positions", { exact: true })).toBeVisible();
  await expect(popover.getByRole("switch")).toHaveCount(0);
  await expect(popover.locator("[data-role='connection-diagnostics-reconnect']")).toHaveCount(0);
  await expect(popover.getByText(/Score|Penalty|Bars|Build ID|Reveal sensitive|Market projection|Recent flushes|Transport|stream descriptors|raw connection|event-driven|auto-recover/i)).toHaveCount(0);

  await expect(popover.getByRole("button", { name: "Copy diagnostics" })).toBeHidden();
  await popover.getByText("Support details", { exact: true }).click();
  const copyButton = popover.getByRole("button", { name: "Copy diagnostics" });
  await copyButton.click();
  await expect(popover.getByRole("button", { name: /Copied/ })).toBeVisible();
  const copiedPayload = JSON.parse(await page.evaluate(() => navigator.clipboard.readText()));
  expect(copiedPayload["market-projection"]).toBeTruthy();
  expect(copiedPayload.streams.some((stream) => stream.descriptor)).toBe(true);
  expect(JSON.stringify(copiedPayload)).not.toContain(SUPPORT_ADDRESS);

  await page.keyboard.press("Escape");
  await waitForIdle(page, { quietMs: 150, timeoutMs: 4_000, pollMs: 50 });
  await expect(popover).toHaveCount(0);
  await expect(trigger).toHaveAttribute("aria-expanded", "false");
  await seedConnectionDiagnosticsState(page, "online", { open: true });
  await expect(popover).toBeVisible();
  await page.locator("[data-role='connection-diagnostics-backdrop']").click({ position: { x: 1, y: 1 } });
  await waitForIdle(page, { quietMs: 150, timeoutMs: 4_000, pollMs: 50 });
  await expect(popover).toHaveCount(0);
});

test("the connection panel takes keyboard focus and gives it back @smoke", async ({ page }) => {
  const socket = await installWsSimulator(page, { keepaliveMs: 1_000 });
  await visitRoute(page, "/trade");
  await expect.poll(() => socket.subscriptions("l2Book").length, { timeout: 20_000 }).toBeGreaterThan(0);
  socket.push(orderBookFrame());

  const trigger = page.locator("[data-role='footer-connection-meter-button']");
  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  const close = popover.locator("[data-role='connection-diagnostics-close']");
  const support = popover.locator("[data-role='connection-diagnostics-support-toggle']");
  const copy = popover.locator("[data-role='connection-diagnostics-support'] button");
  await expect(trigger).toContainText("Online");

  await trigger.click();
  await expect(close).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(popover).toHaveCount(0);
  await expect(trigger).toBeFocused();

  socket.push(orderBookFrame());
  await page.keyboard.press("Enter");
  await expect(close).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(support).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(close).toBeFocused();
  await page.keyboard.press("Shift+Tab");
  await expect(support).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(copy).toBeVisible();
  await page.keyboard.press("Tab");
  await expect(copy).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(close).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(popover).toHaveCount(0);
  await expect(trigger).toBeFocused();

  await trigger.click();
  await popover.locator("[data-role='connection-diagnostics-row-market_data']").click();
  await page.keyboard.press("Escape");
  await expect(popover).toHaveCount(0);
  await expect(trigger).toBeFocused();

  await trigger.click();
  await expect(popover).toBeVisible();
  await page.locator("[data-role='connection-diagnostics-backdrop']").click({ position: { x: 1, y: 1 } });
  await expect(popover).toHaveCount(0);
  await expect(trigger).toBeFocused();

  await expect(trigger).toContainText("Delayed", { timeout: 20_000 });
  await page.keyboard.press("Enter");
  await expect(close).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(popover.locator("[data-role='connection-diagnostics-reconnect']")).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(popover).toHaveCount(0);
  await expect(trigger).toBeFocused();
});

test("the connection panel leaves the asset search shortcut alone @smoke", async ({ page }) => {
  const socket = await installWsSimulator(page, { keepaliveMs: 1_000 });
  await visitRoute(page, "/trade");
  await expect.poll(() => socket.subscriptions("l2Book").length, { timeout: 20_000 }).toBeGreaterThan(0);
  socket.push(orderBookFrame());

  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  const prices = popover.locator("[data-role='connection-diagnostics-row-market_data']");
  const search = page.getByRole("textbox", { name: "Search assets" });
  await page.locator("[data-role='footer-connection-meter-button']").click();
  await expect(popover.locator("[data-role='connection-diagnostics-close']")).toBeFocused();

  await page.keyboard.press("ControlOrMeta+k");
  await expect(search).toBeFocused();
  await page.keyboard.type("SO");
  const seen = await prices.innerText();
  await expect.poll(() => prices.innerText(), { timeout: 10_000 }).not.toBe(seen);
  await page.keyboard.type("L");
  await expect(search).toBeFocused();
  await expect(search).toHaveValue("SOL");
});

test("keyboard users can read diagnostics that could not be copied @smoke", async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText: () => Promise.reject(new Error("blocked")) }
    });
  });
  await visitRoute(page, "/trade");
  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  await page.locator("[data-role='footer-connection-meter-button']").click();
  await popover.getByText("Support details", { exact: true }).click();
  await popover.getByRole("button", { name: "Copy diagnostics" }).click();
  const fallback = popover.locator("pre");
  await expect(fallback).toContainText("{");
  await page.keyboard.press("Tab");
  await expect(fallback).toBeFocused();
});

function orderBookFrame() {
  return {
    channel: "l2Book",
    data: {
      coin: "BTC",
      time: Date.now(),
      levels: [
        [{ px: "50000", sz: "1", n: 1 }],
        [{ px: "50001", sz: "1", n: 1 }]
      ]
    }
  };
}

test("the footer and panel follow a stale order book and a lost connection @smoke", async ({ page, context }) => {
  await page.setViewportSize({ width: 1440, height: 560 });
  const socket = await installWsSimulator(page);
  await visitRoute(page, "/trade");
  await expect.poll(() => socket.subscriptions("l2Book").length, { timeout: 20_000 }).toBeGreaterThan(0);
  socket.push(orderBookFrame());

  const trigger = page.locator("[data-role='footer-connection-meter-button']");
  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  const title = popover.locator("[data-role='connection-diagnostics-title']");
  await expect(trigger).toContainText("Online");
  await trigger.click();
  await expect(title).toHaveText("Connected");
  await popover.getByText("Support details", { exact: true }).click();

  await expect(title).toHaveText(/^Order book is \d+s behind$/, { timeout: 15_000 });
  await expect(trigger).toContainText("Delayed");
  await expect(popover.locator("[data-role='connection-diagnostics-problem-feed']")).toContainText("Order book, BTC");

  expect((await popover.boundingBox()).y).toBeGreaterThanOrEqual(0);
  await popover.locator("[data-role='connection-diagnostics-body']").evaluate((node) => {
    node.scrollTop = node.scrollHeight;
  });
  await expect(popover.locator("[data-role='connection-diagnostics-event']").last()).toBeInViewport({ ratio: 1 });
  await expect(popover.locator("[data-role='connection-diagnostics-reconnect']")).toBeInViewport({ ratio: 1 });
  await expect(popover.locator("[data-role='connection-diagnostics-close']")).toBeInViewport({ ratio: 1 });

  socket.push(orderBookFrame());
  await expect(title).toHaveText("Connected");
  await expect(trigger).toContainText("Online");
  await expect(popover.getByRole("button", { name: "Copy diagnostics" })).toBeVisible();

  await context.setOffline(true);
  await expect(title).toHaveText(/^Disconnected/);
  await expect(trigger).toContainText("Offline");
  await context.setOffline(false);
});

function tradeFrame(tid) {
  return {
    channel: "trades",
    data: [{ coin: "BTC", side: "B", px: "50000", sz: "1", time: Date.now(), hash: "0x1", tid }]
  };
}

test("a quiet market stays online until a trade shows the order book is late @smoke", async ({ page }) => {
  const socket = await installWsSimulator(page, { keepaliveMs: 1_000 });
  await visitRoute(page, "/trade");
  await expect.poll(() => socket.subscriptions("l2Book").length, { timeout: 20_000 }).toBeGreaterThan(0);
  await expect.poll(() => socket.subscriptions("trades").length, { timeout: 20_000 }).toBeGreaterThan(0);
  socket.push(tradeFrame(1));
  socket.push(orderBookFrame());

  const trigger = page.locator("[data-role='footer-connection-meter-button']");
  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  const title = popover.locator("[data-role='connection-diagnostics-title']");
  const pricesRow = popover.locator("[data-role='connection-diagnostics-row-market_data']");
  await trigger.click();
  await expect(title).toHaveText("Connected");
  const seen = await page.evaluate(
    () =>
      new Promise((resolve) => {
        const labels = new Set();
        const read = () => {
          labels.add(document.querySelector("[data-role='connection-diagnostics-title']")?.textContent);
          labels.add(document.querySelector("[data-role='footer-connection-meter-button']")?.textContent.trim());
        };
        const timer = setInterval(read, 100);
        setTimeout(() => {
          clearInterval(timer);
          resolve([...labels].sort());
        }, 13_000);
      })
  );
  expect(seen).toEqual(["Connected", "Online"]);
  await expect(pricesRow).toContainText(/No trades for \d+s/);
  await expect(popover.locator("[data-role='connection-diagnostics-reconnect']")).toHaveCount(0);

  socket.push(tradeFrame(2));
  await expect(title).toHaveText(/^Order book is \d+s behind$/, { timeout: 10_000 });
  await expect(trigger).toContainText("Delayed");
  socket.push(orderBookFrame());
  await expect(title).toHaveText("Connected");
  await expect(trigger).toContainText("Online");
});

test("a connection that goes silent is reported as a whole @smoke", async ({ page }) => {
  const socket = await installWsSimulator(page, { keepaliveMs: 600_000 });
  await visitRoute(page, "/trade");
  await expect.poll(() => socket.subscriptions("l2Book").length, { timeout: 20_000 }).toBeGreaterThan(0);
  socket.push(orderBookFrame());

  const popover = page.locator("[data-role='connection-diagnostics-popover']");
  await page.locator("[data-role='footer-connection-meter-button']").click();
  await expect(popover.locator("[data-role='connection-diagnostics-title']")).toHaveText(/^No data for \d+s$/, {
    timeout: 25_000
  });
  await expect(page.locator("[data-role='footer-connection-meter-button']")).toContainText("Delayed");
  await expect(popover.locator("[data-role='connection-diagnostics-row-market_data']")).toContainText("Stopped");
  await expect(popover.getByText(/still connected|No problems/)).toHaveCount(0);
});

test("freshness labels are a saved setting in the settings menu @smoke", async ({ page }) => {
  await visitRoute(page, "/trade");
  const toggle = page.locator("[data-role='trading-settings-freshness-labels-row-toggle']");
  await page.locator("[data-role='header-settings-button']").click();
  await expect(toggle).toHaveAttribute("aria-checked", "false");
  await toggle.click();
  await expect(toggle).toHaveAttribute("aria-checked", "true");

  await visitRoute(page, "/trade");
  await page.locator("[data-role='header-settings-button']").click();
  await expect(toggle).toHaveAttribute("aria-checked", "true");
});
