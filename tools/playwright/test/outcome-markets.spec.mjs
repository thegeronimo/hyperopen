import { expect, test } from "../support/guarded_test.mjs";
import { debugCall, dispatch, mobileViewport, oracle, visitRoute, waitForIdle } from "../support/hyperopen.mjs";
import {
  FED,
  FILLER_GAMES,
  GAME,
  IPO_NEVER,
  IPO_RANGE,
  IPO_WIDE,
  LADDER_OUT,
  coin,
  feedWorldBooks,
  freezeAccountSync,
  installOutcomeWorld,
  openOutcomeTab,
  outcomeBalance,
  outcomeMeta,
  restingOrder,
  seedBalances,
  seedOpenOrders,
  seedReadySession,
  simulatedOrders,
  usdcBalance,
  waitForCatalog
} from "../support/outcome_markets_world.mjs";

const GAME_TITLE = "Detroit Pistons vs Washington Wizards";
const FED_TITLE = "Fed — December 2026 decision";
const OK_ORDER = { status: "ok", response: { type: "order", data: { statuses: [{ resting: { oid: 777 } }] } } };

const settle = (page, quietMs = 250) => waitForIdle(page, { quietMs, timeoutMs: 6_000, pollMs: 50 });

async function requestOutcomeCatalog(page) {
  await dispatch(page, [":actions/refresh-asset-markets"]);
  await waitForCatalog(page);
}

async function boot(page, { overrides = {}, failCatalog = false, balances = null, feed = true, candles = false, catalog = null } = {}) {
  const world = await installOutcomeWorld(page, { candles, catalog });
  Object.assign(world.overrides, overrides);
  world.catalogFails(failCatalog);
  await visitRoute(page, "/trade");
  if (!failCatalog) {
    await requestOutcomeCatalog(page);
    if (feed) await feedWorldBooks(page, world);
  }
  if (balances) {
    await debugCall(page, "installExchangeSimulator", {
      signedActions: { default: { responses: [OK_ORDER, OK_ORDER, OK_ORDER, OK_ORDER] } }
    });
    await seedReadySession(page);
    await freezeAccountSync(page);
    await seedBalances(page, balances);
    await dispatch(page, [":actions/set-confirm-open-orders-enabled", false]);
    await settle(page, 150);
  }
  return world;
}

const listRow = (page, title) =>
  page.locator('[data-role="outcome-event-list"] [data-role="outcome-event-row"]').filter({ hasText: title });

const answer = (row, label) => row.locator('[data-role="outcome-answer"]').filter({ hasText: label });

async function pickFromList(page, title, label) {
  await openOutcomeTab(page);
  await answer(listRow(page, title), label).first().click();
  await settle(page, 400);
  await expect(page.locator('[data-role="outcome-ticket"]')).toBeVisible();
}

const ticketOf = (page) => page.locator('[data-role="outcome-ticket"]');
const submitOf = (page) => ticketOf(page).locator('[data-parity-id="trade-submit-order-button"]');
const sideButton = (page, label) =>
  ticketOf(page).locator('[data-role="outcome-ticket-side"]').filter({ hasText: label });
const modeTab = (page, name) =>
  ticketOf(page).locator('[data-role="outcome-ticket-mode"]').getByRole("tab", { name, exact: true });
const orderForm = (page) => oracle(page, "order-form");
const headerChance = (page) =>
  page
    .locator('[data-role="outcome-header-chance"]')
    .innerText()
    .then((text) => text.replace(/^Chance\s*/, "").trim());

const utcStamp = (ms) => {
  const d = new Date(ms);
  const pad = (n) => String(n).padStart(2, "0");
  return `${d.getUTCFullYear()}${pad(d.getUTCMonth() + 1)}${pad(d.getUTCDate())}-${pad(d.getUTCHours())}${pad(d.getUTCMinutes())}`;
};

async function expectNoOrderSent(page, world) {
  expect(await simulatedOrders(page)).toHaveLength(0);
  expect(world.exchangeRequests).toHaveLength(0);
}

test("list: each book state reads honestly, most traded first, two ladders @regression", async ({ page }) => {
  const world = await boot(page);
  await openOutcomeTab(page);

  const list = page.locator('[data-role="outcome-event-list"]');
  await expect(page.locator('[data-role="outcome-sort-select"]')).toHaveValue("most-traded");

  await test.step("tight book shows a chance, never the mark", async () => {
    const game = listRow(page, GAME_TITLE);
    await expect(game).toHaveCount(1);
    await expect(game).toContainText(/DET\s*65%/);
    await expect(game).toContainText(/WAS\s*35%/);
    await expect(answer(game, "DET")).toHaveAttribute("data-quote-state", "live");
    await expect(game).not.toContainText("58%");
  });

  await test.step("a never-traded contract says Not traded, not 50%", async () => {
    const never = listRow(page, "Acme Robotics IPO");
    await expect(never).toHaveCount(1);
    await expect(never).toContainText("Not traded");
    await expect(never).not.toContainText("50%");
    await expect(answer(never, "Yes")).toHaveAttribute("data-quote-state", "not-traded");
  });

  await test.step("a 5-20 cent book shows a muted range", async () => {
    const range = listRow(page, "Orbital Labs IPO");
    await expect(range).toContainText("40–50%");
    await expect(answer(range, "Yes")).toHaveAttribute("data-quote-state", "range");
    await expect(answer(range, "Yes").locator("span.text-ho-text-muted")).toHaveText("40–50%");
  });

  await test.step("a book wider than 20 cents says No market", async () => {
    const wide = listRow(page, "Nova Systems IPO");
    await expect(wide).toContainText("No market");
    await expect(answer(wide, "Yes")).toHaveAttribute("data-quote-state", "no-market");
  });

  await test.step("default order is most traded", async () => {
    const titles = await list.locator('[data-role="outcome-event-row"] .truncate.text-sm').allInnerTexts();
    expect(titles.slice(0, 3)).toEqual([GAME_TITLE, FED_TITLE, "Bitcoin above…"]);
    expect(titles.at(-1)).toBe("Acme Robotics IPO");
    const volumes = await list.locator('[data-role="outcome-event-row"]').evaluateAll((rows) =>
      rows.map((row) => row.querySelector(".num")?.textContent?.trim() ?? "")
    );
    const parse = (text) => {
      const m = /^([\d.]+)\s*([KM]?)/.exec(text);
      return m ? Number(m[1]) * (m[2] === "K" ? 1e3 : m[2] === "M" ? 1e6 : 1) : 0;
    };
    const numeric = volumes.map(parse);
    expect(numeric).toEqual([...numeric].sort((a, b) => b - a));
  });

  await test.step("rungs from two venues form two separate ladders", async () => {
    const ladders = list.locator('[data-role="outcome-event-row"]').filter({ hasText: "Bitcoin above…" });
    await expect(ladders).toHaveCount(2);
    const venues = await ladders.evaluateAll((rows) => rows.map((row) => row.getAttribute("title") ?? ""));
    expect(venues.filter((title) => title.includes("trade.xyz"))).toHaveLength(1);
    expect(venues.filter((title) => !title.includes("trade.xyz") && title.includes("out"))).toHaveLength(1);
    const rungCounts = await ladders.evaluateAll((rows) =>
      rows.map((row) => row.querySelectorAll('[data-role="outcome-answer"]').length)
    );
    expect(rungCounts.sort()).toEqual([2, 3]);
  });
  expect(world.exchangeRequests).toHaveLength(0);
});

test("expired selector rows never subscribe while a live sports control does @regression", async ({ page }) => {
  const now = Date.now();
  const expired = [80829, 80830];
  const sports = 80805;
  const elapsedAt = utcStamp(now - 120_000);
  const catalog = { outcomes: [
    { outcome: expired[0], name: "template:binaryPrice", venue: "out", quoteToken: "USDC", sideSpecs: [{ name: "Yes" }, { name: "No" }],
      description: `perp:BTC|threshold:70000|time:${elapsedAt}|priceDescription:BTC|seconds:60` },
    { outcome: expired[1], name: "template:binaryPriceExternal", venue: "fox", quoteToken: "USDC",
      sideSpecs: [{ name: "template:Yes" }, { name: "template:No" }],
      description: `feed:https://data.chain.link/streams/btc-usd-twap-60s-streams|instrument:BTC/USD|priceDescription:BTC/USD (fixed early target)|seconds:60|shortName:BTC|threshold:45693.74|time:${elapsedAt}` },
    { outcome: sports, name: "template:sportsContestWinner", venue: "out", quoteToken: "USDC", sideSpecs: [{ name: "A" }, { name: "B" }],
      description: `competition:NBA|contestType:Game|scheduledStart:${utcStamp(now)}|resolutionDeadline:${utcStamp(now + 86_400_000)}|participantA:A|participantB:B|shortNameA:A|shortNameB:B|sport:Basketball` }
  ], questions: [] };
  const world = await installOutcomeWorld(page, { now, catalog });
  for (const outcome of expired) world.overrides[outcome] = { mark: 0.5, prev: 0.5, volume: 1, book: null };
  world.overrides[sports] = { mark: 0.5, prev: 0.5, volume: 1, book: { bid: 0.4, ask: 0.6 } };
  await visitRoute(page, "/trade");
  await openOutcomeTab(page);
  await expect.poll(() => world.subscriptions.some((sub) => sub.type === "bbo" && sub.coin === coin(sports, 0))).toBe(true);
  const expiredCoins = expired.flatMap((outcome) => [coin(outcome, 0), coin(outcome, 1)]);
  expect(world.subscriptions.some((sub) => expiredCoins.includes(sub.coin))).toBe(false);
  expect(world.l2BookRequests.some((name) => expiredCoins.includes(name))).toBe(false);
});

test("list rows get their own book from the product, no test feed @regression", async ({ page }) => {
  const world = await boot(page, { feed: false });
  await openOutcomeTab(page);
  const game = listRow(page, GAME_TITLE);
  await expect(game).toContainText(/DET\s*65%/, { timeout: 8_000 });
  expect(world.subscriptions.some((sub) => sub.type === "bbo" && sub.coin === coin(GAME, 0))).toBe(true);
  expect(world.subscriptions.some((sub) => sub.type === "bbo" && sub.coin === coin(GAME, 1))).toBe(false);

  const quiet = listRow(page, "Boston Celtics");
  await expect(quiet).toContainText(/BOS\s*51%/, { timeout: 8_000 });
  expect(world.subscriptions.some((sub) => sub.type === "bbo" && sub.coin === coin(FILLER_GAMES[0], 0))).toBe(true);
  expect(world.l2BookRequests.filter((c) => c === coin(FILLER_GAMES[0], 0))).toHaveLength(1);
  await expect(listRow(page, "Acme Robotics IPO")).toContainText("Not traded");
});

test("one number: list row, header and ticket side agree for the same market @regression", async ({ page }) => {
  await boot(page);

  const cases = [
    { title: GAME_TITLE, label: "DET", list: /DET\s*65%/, header: /^DET 65% · 35% WAS$/, side: "65% chance", other: ["WAS", "35% chance"] },
    { title: FED_TITLE, label: "Cut", list: /Cut\s*31%/, header: /^31%$/, side: "31% chance", other: ["Any other answer", "69% chance"] },
    { title: "Orbital Labs IPO", label: "Yes", list: /Yes\s*40–50%/, header: /^40–50%$/, side: "40–50% chance", other: ["No", "50–60% chance"] }
  ];
  for (const item of cases) {
    await test.step(item.title, async () => {
      await openOutcomeTab(page);
      const row = listRow(page, item.title);
      await expect(row).toContainText(item.list);
      await answer(row, item.label).first().click();
      await settle(page, 400);

      await expect.poll(() => headerChance(page)).toMatch(item.header);
      await expect(sideButton(page, item.label)).toContainText(item.side);
      await expect(ticketOf(page).locator('[data-role="outcome-ticket-side"]').nth(1)).toContainText(item.other[1]);
    });
  }
});

test.describe("ticket with a position @regression", () => {
  const BALANCES = [usdcBalance("1000"), outcomeBalance(GAME, 0, 100, 50)];

  test("single clicks leave one consistent form and send nothing until submit", async ({ page }) => {
    const world = await boot(page, { balances: BALANCES });
    await pickFromList(page, GAME_TITLE, "DET");
    const shares = page.locator("#outcome-ticket-shares");
    const amount = page.locator("#outcome-ticket-amount");
    await expect(ticketOf(page)).toContainText("You hold 100 DET");

    await test.step("Cash out is a SELL of whole shares, never a $100 buy", async () => {
      await modeTab(page, "Cash out").click();
      await settle(page);
      await expect(modeTab(page, "Cash out")).toHaveAttribute("aria-selected", "true");
      await expect(shares).toHaveValue("100");
      await expect(amount).toHaveCount(0);
      expect(await orderForm(page)).toMatchObject({ side: "sell", sizeDisplay: "100" });
      await expect(submitOf(page)).toBeDisabled();
      await ticketOf(page).getByRole("tab", { name: "Market", exact: true }).click();
      await settle(page);
      await expect(submitOf(page)).toContainText("Cash out 100 DET");
      expect(await orderForm(page)).toMatchObject({ side: "sell", type: "market", sizeDisplay: "100" });
    });

    await test.step("share presets keep it a sell of whole shares", async () => {
      for (const [label, expected] of [["25%", "25"], ["50%", "50"], ["All · 100", "100"]]) {
        await ticketOf(page).locator('[data-role="outcome-ticket-shares"]').getByRole("button", { name: label, exact: true }).click();
        await settle(page, 150);
        await expect(shares).toHaveValue(expected);
        expect(await orderForm(page)).toMatchObject({ side: "sell", sizeDisplay: expected });
        await expect(submitOf(page)).toContainText(`${expected} DET`);
      }
    });

    await test.step("Buy returns to a dollar buy with an empty size", async () => {
      await modeTab(page, "Buy").click();
      await settle(page);
      await expect(modeTab(page, "Buy")).toHaveAttribute("aria-selected", "true");
      await expect(amount).toHaveValue("");
      expect(await orderForm(page)).toMatchObject({ side: "buy", sizeDisplay: "" });
      await ticketOf(page).locator('[data-role="outcome-ticket-amount"]').getByRole("button", { name: "$50", exact: true }).click();
      await settle(page, 150);
      await expect(amount).toHaveValue("50");
      expect(await orderForm(page)).toMatchObject({ side: "buy", sizeDisplay: "50" });
    });

    await test.step("a side button re-selects the side and leaves a buy form", async () => {
      await sideButton(page, "WAS").click();
      await settle(page);
      await expect(sideButton(page, "WAS")).toHaveAttribute("aria-pressed", "true");
      await expect(sideButton(page, "DET")).not.toHaveAttribute("aria-pressed", "true");
      const form = await orderForm(page);
      expect(form.activeAsset).toBe(coin(GAME, 1));
      expect(form.side).toBe("buy");
      await expect(modeTab(page, "Buy")).toHaveAttribute("aria-selected", "true");
      await expect(amount).toHaveValue(form.sizeDisplay ?? "");
    });

    await expectNoOrderSent(page, world);

    await test.step("submitting the cash out sends one SELL of 100 shares (stub only)", async () => {
      await sideButton(page, "DET").click();
      await settle(page);
      await modeTab(page, "Cash out").click();
      await settle(page);
      await expect(shares).toHaveValue("100");
      await expect(submitOf(page)).toBeEnabled();
      await submitOf(page).click();
      await expect.poll(async () => (await simulatedOrders(page)).length, { timeout: 10_000 }).toBe(1);
      const [action] = await simulatedOrders(page);
      expect(action.orders).toHaveLength(1);
      const [order] = action.orders;
      expect(order.b).toBe(false);
      expect(Number(order.s)).toBe(100);
      expect(world.exchangeRequests).toHaveLength(0);
    });
  });

  const PAIRS = [usdcBalance("1000"), outcomeBalance(GAME, 0, 100, 50), outcomeBalance(GAME, 1, 40, 10)];
  const DESK_PAIRS = [usdcBalance("10"), outcomeBalance(GAME, 0, 60, 30), outcomeBalance(GAME, 1, 7, 2)];
  const SUBACCOUNT = "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd";
  const pairs = (page) => page.locator("#outcome-ticket-merge-pairs");
  const merges = async (page) =>
    ((await debugCall(page, "exchangeSimulatorSnapshot"))?.calls ?? [])
      .map((call) => call?.request)
      .filter((request) => request?.action?.type === "userOutcome")
      .map(({ action, vaultAddress }) => ({ ...action.mergeOutcome, vaultAddress: vaultAddress ?? null }));

  async function selectSubaccount(page, balances) {
    await page.evaluate(({ owner, subaccount, rows }) => {
      const c = globalThis.cljs.core;
      const store = globalThis.hyperopen.system.store;
      const path = (...parts) => c.PersistentVector.fromArray(parts.map((part) => c.keyword(part)), true);
      const opts = c.PersistentArrayMap.fromArray([c.keyword("keywordize-keys"), true], true);
      const row = { "sub-account-user": subaccount, master: owner, name: "Desk", "spot-state": { balances: rows } };
      let state = c.assoc_in(c.deref(store), path("account-context", "subaccounts", "rows"), c.js__GT_clj([row], opts));
      state = c.assoc_in(state, path("spot", "clearinghouse-state"), c.js__GT_clj({ balances: rows }, opts));
      state = c.assoc_in(state, path("account-context", "subaccounts", "selected-address"), subaccount);
      c.reset_BANG_(store, state);
    }, { owner: "0x1111111111111111111111111111111111111111", subaccount: SUBACCOUNT, rows: balances });
    await settle(page);
  }

  for (const [account, vaultAddress, held, most] of [
    ["the main account", null, "You hold 100 DET · 40 WAS", "40"],
    ["a subaccount", SUBACCOUNT, "You hold 60 DET · 7 WAS", "7"]
  ]) {
    test(`Merge pairs opens, shows what comes back and sends one merge for ${account}`, async ({ page }) => {
      const world = await boot(page, { balances: PAIRS });
      if (vaultAddress) await selectSubaccount(page, DESK_PAIRS);
      await pickFromList(page, GAME_TITLE, "DET");
      await expect(ticketOf(page)).toContainText(held);

      await modeTab(page, "Merge pairs").click();
      await expect(modeTab(page, "Merge pairs")).toHaveAttribute("aria-selected", "true");
      await expect(pairs(page)).toHaveValue(most);
      await pairs(page).fill("3");
      await expect(ticketOf(page)).toContainText("You receive");
      await expect(submitOf(page)).toContainText("Merge 3 pairs");
      expect(await merges(page)).toEqual([]);

      await submitOf(page).evaluate((button) => {
        button.click();
        button.click();
      });
      await expect.poll(() => merges(page)).toEqual([{ outcome: GAME, amount: "3", vaultAddress }]);
      await expect(modeTab(page, "Buy")).toHaveAttribute("aria-selected", "true");
      await expect(page.getByText("Merged 3 pairs.").first()).toBeVisible();
      expect(await merges(page)).toHaveLength(1);
      expect(world.exchangeRequests).toHaveLength(0);
    });
  }

  test("Merge on the Outcomes tab opens the merge ticket and sends nothing by itself", async ({ page }) => {
    const world = await boot(page, { balances: PAIRS });
    await dispatch(page, [":actions/select-account-info-tab", ":outcomes"]);
    await page.locator('[data-role="outcome-merge"]').first().click();
    await settle(page, 400);
    await expect(modeTab(page, "Merge pairs")).toHaveAttribute("aria-selected", "true");
    await expect(pairs(page)).toHaveValue("40");
    await modeTab(page, "Buy").click();
    await expect(pairs(page)).toHaveCount(0);
    expect(await merges(page)).toEqual([]);
    await expectNoOrderSent(page, world);
  });

  test("a limit price is shown as it is typed", async ({ page }) => {
    await boot(page, { balances: PAIRS });
    await pickFromList(page, GAME_TITLE, "DET");
    await ticketOf(page).getByRole("tab", { name: "Limit", exact: true }).click();
    const limit = page.locator("#outcome-ticket-limit-price");
    await limit.fill("");
    let typed = "";
    for (const key of "68.05") {
      await page.keyboard.type(key);
      typed += key;
      await settle(page, 100);
      await expect(limit).toHaveValue(typed);
    }
    const price = await page.evaluate(() => {
      const c = globalThis.cljs.core;
      const path = c.PersistentVector.fromArray(["order-form", "price"].map((part) => c.keyword(part)), true);
      return c.get_in(c.deref(globalThis.hyperopen.system.store), path);
    });
    expect(Number(price)).toBeCloseTo(0.6805, 6);
  });

  test("a blank limit price blocks submit and names what is missing", async ({ page }) => {
    const world = await boot(page, { balances: BALANCES });
    await pickFromList(page, GAME_TITLE, "DET");
    await modeTab(page, "Cash out").click();
    await settle(page);
    await ticketOf(page).getByRole("tab", { name: "Limit", exact: true }).click();
    await settle(page);

    const price = page.locator("#outcome-ticket-limit-price");
    await expect(price).toHaveValue("");
    await expect(page.locator("#outcome-ticket-shares")).toHaveValue("100");
    await expect(submitOf(page)).toHaveText("Enter a limit price");
    await expect(submitOf(page)).toBeDisabled();
    await submitOf(page).click({ force: true });
    await price.press("Enter");
    await settle(page, 150);
    await expectNoOrderSent(page, world);

    await price.fill("60");
    await settle(page);
    await expect(submitOf(page)).toBeEnabled();
    await expect(submitOf(page)).toContainText("100 DET at 60.000¢");
    await expectNoOrderSent(page, world);
  });

  test("a buy with a blank limit price is not submittable either", async ({ page }) => {
    const world = await boot(page, { balances: BALANCES });
    await pickFromList(page, GAME_TITLE, "DET");
    await ticketOf(page).getByRole("tab", { name: "Limit", exact: true }).click();
    await page.locator("#outcome-ticket-amount").fill("10");
    await settle(page);
    await expect(page.locator("#outcome-ticket-limit-price")).toHaveValue("");
    await expect(submitOf(page)).toBeDisabled();
    await expect(submitOf(page)).not.toContainText("¢");
    await expectNoOrderSent(page, world);
    await page.locator("#outcome-ticket-limit-price").fill("40");
    await settle(page);
    await expect(submitOf(page)).toBeEnabled();
    await expect(submitOf(page)).toContainText("at 40.000¢");
  });

  test("fees: a buy shows what you keep after settlement, a cash out shows fee and net", async ({ page }) => {
    await boot(page, { balances: BALANCES });
    await pickFromList(page, GAME_TITLE, "DET");
    const summary = ticketOf(page).locator('[data-role="outcome-ticket-summary"]');

    await ticketOf(page).getByRole("tab", { name: "Market", exact: true }).click();
    await ticketOf(page).locator('[data-role="outcome-ticket-amount"]').getByRole("button", { name: "$50", exact: true }).click();
    await settle(page);
    await expect(summary).toBeVisible();
    await expect(summary).toContainText("You keep if right");
    await expect(summary).toContainText(/Settlement fee \(0\.14%\)/);
    await expect(summary).toContainText(/Fee to buy\s*None/);
    await expect(summary).not.toContainText("You receive");

    await modeTab(page, "Cash out").click();
    await settle(page);
    await expect(summary).toContainText(/Fee \(0\.14%\)/);
    await expect(summary).toContainText("You receive");
    await expect(summary).not.toContainText("You keep if right");
    await expect(summary).not.toContainText("Fee to buy");
  });
});

test("stale prices need the confirmation: Enter or a click alone sends nothing @regression", async ({ page }) => {
  const world = await boot(page, {
    balances: [usdcBalance("1000")],
    overrides: { [FED.cut]: { mark: 0.5, prev: 0.3, volume: 60000, book: { bid: 0.5, ask: 0.52 } } }
  });
  await pickFromList(page, FED_TITLE, "Cut");
  const ticket = ticketOf(page);
  await expect(ticket.locator('[data-role="outcome-ticket-stale-warning"]')).toContainText("Listed answers add up to 119%");
  const confirm = ticket.locator('[data-role="outcome-stale-confirm"]');
  await expect(confirm).not.toBeChecked();

  await ticket.getByRole("tab", { name: "Limit", exact: true }).click();
  await page.locator("#outcome-ticket-limit-price").fill("30");
  await page.locator("#outcome-ticket-amount").fill("30");
  await settle(page);
  await expect(submitOf(page)).toBeDisabled();

  await page.locator("#outcome-ticket-amount").press("Enter");
  await page.locator("#outcome-ticket-limit-price").press("Enter");
  await submitOf(page).click({ force: true });
  await settle(page, 200);
  await expectNoOrderSent(page, world);

  await confirm.check();
  await settle(page);
  await expect(submitOf(page)).toBeEnabled();
  await expectNoOrderSent(page, world);
  await submitOf(page).click();
  await expect.poll(async () => (await simulatedOrders(page)).length, { timeout: 10_000 }).toBe(1);
  expect(world.exchangeRequests).toHaveLength(0);
});

test("header picker and ticket rows agree on the selected answer @regression", async ({ page }) => {
  await boot(page);
  await pickFromList(page, FED_TITLE, "Hold");
  const trigger = page.locator('[data-role="outcome-option-select-trigger"]');
  const options = ticketOf(page).locator('[data-role="outcome-ticket-options"]');
  const chanceOf = (label) =>
    options.locator('[data-role="outcome-ticket-option"]').filter({ hasText: label }).locator(".num").first();
  await expect(trigger).toContainText("Hold");

  await test.step("pick Hike from the header picker", async () => {
    await trigger.click();
    await page
      .locator('[data-role="outcome-option-select-menu"] [role="option"]')
      .filter({ hasText: "Hike" })
      .first()
      .click();
    await settle(page, 400);
    await expect(trigger).toContainText("Hike");
    await expect(sideButton(page, "Hike")).toHaveAttribute("aria-pressed", "true");
    await expect(submitOf(page)).toContainText("Buy Yes on Hike");
    await expect.poll(() => headerChance(page)).toBe("7%");
    await expect(chanceOf("Hike")).toHaveText("7%");
  });

  await test.step("pick No on Cut from the ticket rows", async () => {
    await options.getByRole("button", { name: /^Buy No on Cut at/ }).click();
    await settle(page, 400);
    await expect(trigger).toContainText("Cut");
    await expect(sideButton(page, "Any other answer")).toHaveAttribute("aria-pressed", "true");
    await expect(submitOf(page)).toContainText("Buy No on Cut");
  });

  await test.step("pick Yes on Hold from the ticket rows", async () => {
    await options.getByRole("button", { name: /^Buy Yes on Hold at/ }).click();
    await settle(page, 400);
    await expect(trigger).toContainText("Hold");
    await expect(submitOf(page)).toContainText("Buy Yes on Hold");
    await expect.poll(() => headerChance(page)).toBe("61%");
  });
});

test("layout: nine full list rows and an untruncated multi-answer name at 1440x900 @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await boot(page);
  await openOutcomeTab(page);

  const full = await page.locator('[data-role="outcome-event-list"]').evaluate((list) => {
    const box = list.getBoundingClientRect();
    const rows = [...list.querySelectorAll('[data-role="outcome-event-row"]')];
    const inside = rows.filter((row) => {
      const r = row.getBoundingClientRect();
      return r.top >= box.top - 0.5 && r.bottom <= box.bottom + 0.5 && r.bottom <= window.innerHeight + 0.5;
    });
    return { visible: inside.length, total: rows.length, listHeight: Math.round(box.height) };
  });
  expect(full.total).toBeGreaterThanOrEqual(9);
  expect(full.visible, `list is ${full.listHeight}px tall`).toBeGreaterThanOrEqual(9);

  await answer(listRow(page, FED_TITLE), "Hold").first().click();
  await settle(page, 400);
  const header = page.locator('[data-role="outcome-header"]');
  await expect(header).toHaveAttribute("data-layout", "two-line");
  const name = await header.locator('[data-role="outcome-market-name-hover-region"]').evaluate((region, title) => {
    const holders = [...region.querySelectorAll("*")].filter(
      (el) => el.offsetParent !== null && [...el.childNodes].some((n) => n.nodeType === 3 && n.textContent.trim() === title)
    );
    return holders.map((el) => {
      const chain = [];
      for (let node = el; node && node !== region; node = node.parentElement) {
        chain.push({ tag: node.tagName, scroll: node.scrollWidth, client: node.clientWidth, overflow: getComputedStyle(node).textOverflow });
      }
      return chain;
    });
  }, FED_TITLE);
  expect(name.length, "the event name is rendered in the header").toBeGreaterThan(0);
  for (const chain of name) {
    for (const link of chain) {
      expect(link.scroll, JSON.stringify(chain)).toBeLessThanOrEqual(link.client + 1);
    }
  }
});

test("beside a wide order book the header keeps the event's name and every number @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.addInitScript(() =>
    localStorage.setItem("hyperopen:trade-panes:v1", JSON.stringify({ "book-width": 540 }))
  );
  await boot(page);
  await openOutcomeTab(page);
  await answer(listRow(page, FED_TITLE), "Hold").first().click();

  const header = page.locator('[data-role="outcome-header"]');
  const numbers = header.locator('[data-role="active-asset-statistics-scroll"]');
  const read = () =>
    header.evaluate((node) => {
      const box = node.querySelector('[data-role="active-asset-statistics-scroll"]');
      const last = [...box.querySelectorAll(".asset-stat-cell")].at(-1).getBoundingClientRect();
      const name = [...node.querySelectorAll('[data-role="outcome-market-name-hover-region"] button *')].find((part) =>
        [...part.childNodes].some((child) => child.nodeType === 3 && child.textContent.trim())
      );
      const text = document.createRange();
      text.selectNodeContents(name);
      return {
        layout: node.dataset.layout,
        name: name.textContent.trim(),
        nameIsWhole: text.getBoundingClientRect().width <= name.getBoundingClientRect().width + 0.05,
        lastNumberShows: last.right <= box.getBoundingClientRect().right + 1
      };
    });
  await expect
    .poll(read)
    .toEqual({ layout: "two-line", name: FED_TITLE, nameIsWhole: true, lastNumberShows: true });

  await page.locator("[data-role='trade-pane-line-book']").press("End");
  await expect.poll(read, { message: "beside the widest book" }).toMatchObject({ lastNumberShows: false });
  await numbers.evaluate((box) => box.scrollTo({ left: box.scrollWidth }));
  await expect.poll(read, { message: "scrolled to the end" }).toMatchObject({ lastNumberShows: true });
});

test("the header shows the event's category whole, with larger browser text too @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await boot(page);
  await dispatch(page, [":actions/select-asset", coin(LADDER_OUT[1], 0)]);

  const category = page.locator('[data-role="outcome-header"] [data-role="outcome-header-kicker"]');
  const shown = () =>
    category.evaluate((node) => {
      const text = document.createRange();
      text.selectNodeContents(node);
      const whole = text.getBoundingClientRect().width <= node.getBoundingClientRect().width + 0.05;
      return `${node.textContent}, ${whole ? "whole" : "cut"}`;
    });
  await expect.poll(shown).toBe("Crypto, whole");
  await page.addStyleTag({ content: "html { font-size: 20px; }" });
  await expect.poll(shown, { message: "with larger browser text" }).toBe("Crypto, whole");
});

test("the answer menu and the event's explanation open over a wide order book @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await boot(page);
  await openOutcomeTab(page);
  await answer(listRow(page, FED_TITLE), "Hold").first().click();
  await page.locator("[data-role='trade-pane-line-book']").press("End");

  const nothingCovers = (role) =>
    page.locator(`[data-role="${role}"]`).evaluate((popup) => {
      const { left, right, top, bottom } = popup.getBoundingClientRect();
      return [[left, top], [right, top], [left, bottom], [right, bottom]].every(([x, y]) =>
        popup.contains(document.elementFromPoint(x + (x === left ? 6 : -6), y + (y === top ? 6 : -6)))
      );
    });
  await page.locator('[data-role="outcome-option-select-trigger"]').click();
  await expect.poll(() => nothingCovers("outcome-option-select-menu"), { message: "the answers" }).toBe(true);
  await page.keyboard.press("Escape");
  await expect(page.locator('[data-role="outcome-option-select-menu"]')).toHaveCount(0);

  await page.locator('[data-role="outcome-market-name-hover-region"] button').hover();
  await expect.poll(() => nothingCovers("outcome-market-tooltip"), { message: "the explanation" }).toBe(true);
});

test("two long answers leave the event's name and its numbers clear @regression", async ({ page }) => {
  const [home, away] = [991070, 991071];
  const now = Date.now();
  const base = outcomeMeta(now);
  const team = (outcome, participant) => ({
    ...base.outcomes.find(({ outcome: id }) => id === FED.hold),
    outcome,
    name: "template:sportsContestParticipant2",
    description: `participant:${participant}`
  });
  const final = {
    question: 99107,
    name: "template:sportsContestResult",
    description: [
      "competition:MLS Cup|contestType:Final|countedPlay:the match|officialSource:MLS|sport:Soccer",
      "participantA:Seattle Sounders|participantB:Philadelphia Union",
      `resolutionDeadline:${utcStamp(now + 7 * 86_400_000)}|scheduledStart:${utcStamp(now + 5 * 3_600_000)}`
    ].join("|"),
    fallbackOutcome: null,
    namedOutcomes: [home, away],
    settledNamedOutcomes: []
  };
  const book = (bid) => ({ mark: bid, prev: bid, volume: 200_000, book: { bid, ask: bid + 0.02 } });
  await page.setViewportSize({ width: 1440, height: 900 });
  await boot(page, {
    catalog: {
      outcomes: [...base.outcomes, team(home, "Seattle Sounders"), team(away, "Philadelphia Union")],
      questions: [...base.questions, final]
    },
    overrides: { [home]: book(0.6), [away]: book(0.38) }
  });
  await openOutcomeTab(page);
  await answer(listRow(page, "Seattle Sounders vs Philadelphia Union"), "Seattle Sounders").first().click();

  const order = () =>
    page.locator('[data-role="outcome-header"]').evaluate((header) => {
      const box = (role) => header.querySelector(`[data-role="${role}"]`).getBoundingClientRect();
      const name = box("outcome-market-name-hover-region");
      const answers = box("market-strip-outcome-option-selector");
      return {
        layout: header.dataset.layout,
        nameShows: name.width >= 112,
        nameThenAnswers: name.right <= answers.left,
        answersThenNumbers: answers.right <= box("active-asset-statistics-scroll").left
      };
    });
  const clear = { layout: "one-line", nameShows: true, nameThenAnswers: true, answersThenNumbers: true };
  await expect.poll(order).toEqual(clear);
  await page.locator("[data-role='trade-pane-line-book']").press("End");
  await expect.poll(order, { message: "beside the widest book" }).toEqual(clear);
});

test.describe("phone layout @mobile", () => {
  test.use(mobileViewport);

  test("Buy and the ticket sheet's Buy stay in the viewport; Escape closes @regression", async ({ page }) => {
    await boot(page);
    await dispatch(page, [":actions/select-asset", coin(GAME, 0)]);
    await settle(page, 400);

    const inViewport = async (locator) => {
      const box = await locator.boundingBox();
      const size = page.viewportSize();
      expect(box, "element is rendered").not.toBeNull();
      expect(box.x).toBeGreaterThanOrEqual(0);
      expect(box.y).toBeGreaterThanOrEqual(0);
      expect(box.x + box.width).toBeLessThanOrEqual(size.width + 0.5);
      expect(box.y + box.height).toBeLessThanOrEqual(size.height + 0.5);
    };

    const buy = page.locator('[data-role="outcome-mobile-buy"]');
    await expect(buy).toBeVisible();
    await inViewport(buy);

    await buy.click();
    const sheet = page.locator('[data-role="outcome-ticket-sheet"]');
    await expect(sheet).toBeVisible();
    await expect(sheet.locator('[data-role="outcome-ticket"]')).toBeVisible();
    const sheetBuy = sheet.locator('[data-parity-id="trade-submit-order-button"]');
    await expect(sheetBuy).toBeVisible();
    await inViewport(sheetBuy);
    await inViewport(sheet);

    await page.keyboard.press("Escape");
    await expect(sheet).toHaveCount(0);
    await expect(buy).toBeVisible();
    await inViewport(buy);
  });
});

test("a failed catalog load shows an error with Retry, not No events found @regression", async ({ page }) => {
  const world = await boot(page, { failCatalog: true });
  await openOutcomeTab(page);

  const alert = page.locator('[data-role="outcome-event-list"], [data-role="outcome-sort-row"]').locator("xpath=..").getByRole("alert");
  await expect(alert.first()).toBeVisible({ timeout: 25_000 });
  const retry = alert.getByRole("button", { name: "Retry" });
  await expect(retry).toBeVisible();
  await expect(page.getByText("No events found")).toHaveCount(0);
  expect.soft(await page.locator('[data-role="outcome-load-error"]').count(), "full error state for an empty catalog").toBe(1);

  world.catalogFails(false);
  await retry.click();
  await expect(listRow(page, GAME_TITLE)).toHaveCount(1, { timeout: 20_000 });
  await expect(alert).toHaveCount(0);
});

async function clickLatency(page, selector, doneSource, index = 0) {
  return page.evaluate(
    async ({ selector, doneSource, index }) => {
      const done = new Function(`return (${doneSource})();`);
      const el = document.querySelectorAll(selector)[index];
      if (!el) return -1;
      const t0 = performance.now();
      el.click();
      return new Promise((resolve) => {
        const poll = () => {
          if (done()) resolve(performance.now() - t0);
          else if (performance.now() - t0 > 10_000) resolve(10_000);
          else setTimeout(poll, 0);
        };
        poll();
      });
    },
    { selector, doneSource, index }
  );
}

test("a busy top-of-book feed keeps side switch and selector open fast @regression", async ({ page }) => {
  const world = await boot(page);
  await pickFromList(page, FED_TITLE, "Hold");

  let tick = 0;
  const bboCoins = () => [...new Set(world.subscriptions.filter((s) => s.type === "bbo").map((s) => s.coin))];
  const feed = setInterval(() => {
    tick += 1;
    for (const c of bboCoins()) {
      const mid = 0.3 + 0.2 * Math.abs(Math.sin(tick / 7 + c.length));
      const level = (px) => ({ px: px.toFixed(3), sz: "10.0", n: 1 });
      world.push({ channel: "bbo", data: { coin: c, time: Date.now(), bbo: [level(mid - 0.01), level(mid + 0.01)] } });
    }
  }, 20);

  try {
    await expect.poll(() => bboCoins().length).toBeGreaterThanOrEqual(3);
    const writes = await page.evaluate(async () => {
      const c = globalThis.cljs.core;
      const store = globalThis.hyperopen.system.store;
      let n = 0;
      const key = c.keyword("busy-feed-write-count");
      c.add_watch(store, key, () => (n += 1));
      await new Promise((r) => setTimeout(r, 2_000));
      c.remove_watch(store, key);
      return n;
    });
    expect(writes, "store writes in 2 s under a 50/s-per-coin bbo feed").toBeLessThanOrEqual(24);

    const sideButtons = '[data-role="outcome-ticket"] [data-role="outcome-ticket-side"]';
    const pressed = (index) =>
      `() => document.querySelectorAll('${sideButtons}')[${index}]?.getAttribute("aria-pressed") === "true"`;
    const sideLatencies = [];
    for (const index of [1, 0, 1, 0]) {
      sideLatencies.push(await clickLatency(page, sideButtons, pressed(index), index));
      await page.waitForTimeout(300);
    }
    await expect(page.locator(sideButtons).first()).toHaveAttribute("aria-pressed", "true");

    const panelOpen = `() => { const p = document.querySelector('[data-parity-id="asset-selector-desktop"]'); return !!(p && p.getClientRects().length > 0); }`;
    const openLatencies = [];
    for (let i = 0; i < 3; i += 1) {
      openLatencies.push(await clickLatency(page, '[data-role="outcome-market-name-hover-region"] button', panelOpen));
      await dispatch(page, [":actions/close-asset-dropdown"]);
      await page.waitForTimeout(300);
    }

    expect(Math.max(...sideLatencies), `side switch ms ${sideLatencies}`).toBeLessThan(500);
    expect(sideLatencies.every((ms) => ms >= 0), "side buttons found").toBe(true);
    expect(Math.max(...openLatencies), `selector open ms ${openLatencies}`).toBeLessThan(500);
    expect(openLatencies.every((ms) => ms >= 0), "market name button found").toBe(true);
  } finally {
    clearInterval(feed);
  }
});

test("chart axis reads % or ¢, remembers the choice, and the book prices in cents @regression", async ({ page }) => {
  const world = await boot(page, { candles: true });
  await pickFromList(page, GAME_TITLE, "DET");

  const axisGroup = page.locator('[data-role="chart-toolbar-axis-unit"]');
  const percent = axisGroup.getByRole("button", { name: "Percent", exact: true });
  const cents = axisGroup.getByRole("button", { name: "Cents", exact: true });
  const legend = page.locator('[data-role="trading-chart-canvas"]');

  await test.step("an outcome chart opens on percent", async () => {
    await expect(axisGroup).toHaveAttribute("role", "group");
    await expect(axisGroup).toContainText("Axis");
    await expect(percent).toHaveAttribute("aria-pressed", "true");
    await expect(cents).toHaveAttribute("aria-pressed", "false");
    await expect(legend).toContainText(/O\s*\d+\.\d+%H\s*\d+\.\d+%L\s*\d+\.\d+%C\s*\d+\.\d+%/);
    await expect(legend).toContainText(/[+−]?\d+\.\d+ pts/);
    await expect(legend).not.toContainText(/\(\S*%\)/);
  });

  await test.step("one click on ¢ flips the unit", async () => {
    await cents.click();
    await settle(page);
    await expect(cents).toHaveAttribute("aria-pressed", "true");
    await expect(percent).toHaveAttribute("aria-pressed", "false");
    await expect(legend).toContainText(/O\s*\d+\.\d+¢H\s*\d+\.\d+¢L\s*\d+\.\d+¢C\s*\d+\.\d+¢/);
  });

  await test.step("the order book reads in cents; a click still fills the dollar price", async () => {
    await expect(page.locator('[data-role="orderbook-price-header-cell"]')).toHaveText("Price ¢");
    const bid = page.locator('[data-role="orderbook-bids-pane"] [data-role="orderbook-level-row"]').first();
    await expect(bid.locator('[data-role="orderbook-level-price-cell"]')).toHaveText("64.000");
    await bid.click();
    await settle(page);
    const formPrice = await page.evaluate(() => {
      const c = globalThis.cljs.core;
      const path = c.PersistentVector.fromArray([c.keyword("order-form"), c.keyword("price")], true);
      return c.get_in(c.deref(globalThis.hyperopen.system.store), path);
    });
    expect(Number(formPrice)).toBe(0.64);
    expect((await orderForm(page)).entryMode).toBe("limit");
    await expect(page.locator("#outcome-ticket-limit-price")).toHaveValue("64");
  });

  await test.step("the choice survives a reload", async () => {
    await page.reload();
    await requestOutcomeCatalog(page);
    await feedWorldBooks(page, world);
    await pickFromList(page, GAME_TITLE, "DET");
    await expect(cents).toHaveAttribute("aria-pressed", "true");
    await expect(legend).toContainText(/O\s*\d+\.\d+¢H\s*\d+\.\d+¢L\s*\d+\.\d+¢C\s*\d+\.\d+¢/);
  });

  const plainOhlc = /O\s*[\d,.]+H\s*[\d,.]+L\s*[\d,.]+C\s*[\d,.]+/;
  const centsOhlc = /O\s*\d+\.\d+¢H\s*\d+\.\d+¢L\s*\d+\.\d+¢C\s*\d+\.\d+¢/;

  await test.step("a perp chart has no axis control and no unit", async () => {
    await dispatch(page, [":actions/select-asset", "BTC"]);
    await settle(page, 400);
    await expect(axisGroup).toHaveCount(0);
    await expect(legend).toContainText("BTC");
    await expect(legend).toContainText(plainOhlc);
    await expect(legend).not.toContainText("¢");
    await expect(legend).not.toContainText("pts");
    await expect(page.locator('[data-role="orderbook-price-header-cell"]').filter({ hasText: "¢" })).toHaveCount(0);
  });

  await test.step("outcome -> perp -> outcome swaps the legend unit each time", async () => {
    await dispatch(page, [":actions/select-asset", coin(GAME, 0)]);
    await settle(page, 400);
    await expect(cents).toHaveAttribute("aria-pressed", "true");
    await expect(legend).toContainText(centsOhlc);
    await expect(legend).not.toContainText(/\(\S*%\)/);
    await dispatch(page, [":actions/select-asset", "BTC"]);
    await settle(page, 400);
    await expect(axisGroup).toHaveCount(0);
    await expect(legend).toContainText(plainOhlc);
    await expect(legend).not.toContainText("¢");
    await dispatch(page, [":actions/select-asset", coin(GAME, 0)]);
    await settle(page, 400);
    await expect(legend).toContainText(centsOhlc);
  });

  await expectNoOrderSent(page, world);
});

const SHOTS_DIR = process.env.OUTCOME_SHOTS_DIR || "";
const shot = async (page, name) => {
  if (!SHOTS_DIR) return;
  await page.mouse.move(2, 2);
  await page.waitForTimeout(150);
  await page.screenshot({ path: `${SHOTS_DIR}/${name}`, fullPage: false });
};

const chartAxis = (page) => oracle(page, "chart-axis");

test("all answers: one percent chart of every answer on a multi-answer event @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  const world = await boot(page, { candles: true });
  const chartShows = page.locator('[data-role="chart-toolbar-chart-shows"]');
  const axisGroup = page.locator('[data-role="chart-toolbar-axis-unit"]');
  const percent = axisGroup.getByRole("button", { name: "Percent", exact: true });
  const legendEntries = page.locator('[data-role="outcome-answers-legend-entry"]');

  await test.step("a two-sided game has no Chart shows control; cents is the stored unit", async () => {
    await pickFromList(page, GAME_TITLE, "DET");
    await expect(axisGroup).toBeVisible();
    await expect(chartShows).toHaveCount(0);
    await axisGroup.getByRole("button", { name: "Cents", exact: true }).click();
    await settle(page);
  });

  await test.step("a multi-answer event offers it, selected answer first", async () => {
    await pickFromList(page, FED_TITLE, "Hold");
    await expect(chartShows).toHaveAttribute("role", "group");
    await expect(chartShows).toHaveAttribute("aria-label", "Chart shows");
    await expect(chartShows.getByRole("button", { name: "Hold only" })).toHaveAttribute("aria-pressed", "true");
    await expect(chartShows.getByRole("button", { name: "All answers" })).toHaveAttribute("aria-pressed", "false");
    await expect(page.locator('[data-role="trading-chart-canvas"]')).toBeVisible();
    const requested = world.candleRequests.map((r) => r.coin);
    expect(requested).not.toContain(coin(FED.cut, 0));
    expect(requested).not.toContain(coin(FED.hike, 0));
  });

  await test.step("All answers draws one line per traded answer on 0–100%", async () => {
    await chartShows.getByRole("button", { name: "All answers" }).click();
    await settle(page, 400);
    await expect(chartShows.getByRole("button", { name: "All answers" })).toHaveAttribute("aria-pressed", "true");
    await expect(legendEntries).toHaveCount(3);
    for (const label of ["Hold", "Cut", "Hike"]) {
      await expect(legendEntries.filter({ hasText: label }).locator('[data-role="outcome-answers-legend-percent"]')).toHaveText(
        /^\d+(\.\d)?%$/
      );
    }
    await expect(legendEntries.filter({ hasText: "Hold" })).toHaveAttribute("data-selected", "true");
    await expect(page.locator('[data-role="outcome-answers-legend"]')).toContainText("Other · not traded, not drawn");
    await expect(page.locator('[data-role="outcome-answers-caption"]')).toContainText("Lines are last traded prices.");
    await expect
      .poll(async () => (await chartAxis(page)).labels, { timeout: 10_000 })
      .toEqual(["100%", "75%", "50%", "25%", "0%"]);
    const axis = await chartAxis(page);
    expect(axis.kind).toBe("answers");
    expect(axis.lastLabels).toHaveLength(3);
    for (const label of axis.lastLabels) expect(label).toMatch(/^\d+(\.\d)?%$/);
    expect(world.candleRequests.map((r) => r.coin)).not.toContain(coin(FED.fallback, 0));
    for (const id of [FED.hold, FED.cut, FED.hike]) {
      expect(world.candleRequests.map((r) => r.coin)).toContain(coin(id, 0));
    }
    await shot(page, "all-answers.png");
  });

  await test.step("the axis is percent only; candle tools are hidden", async () => {
    await expect(percent).toHaveAttribute("aria-pressed", "true");
    await expect(percent).toHaveAttribute("aria-disabled", "true");
    const cents = axisGroup.getByRole("button", { name: "Cents, not available when all answers are shown" });
    await expect(cents).toBeDisabled();
    await expect(page.locator('[data-parity-id="chart-toolbar"]').getByRole("button", { name: "Indicators" })).toHaveCount(0);
    await expect(page.locator('[data-role="chart-toolbar-trades-toggle"]')).toHaveCount(0);
  });

  await test.step("another answer moves the emphasis, keeps the mode, fetches nothing", async () => {
    const before = world.candleRequests.length;
    const trigger = page.locator('[data-role="outcome-option-select-trigger"]');
    await trigger.click();
    await page.locator('[data-role="outcome-option-select-menu"] [role="option"]').filter({ hasText: "Hike" }).first().click();
    await settle(page, 600);
    await expect(trigger).toContainText("Hike");
    await expect(chartShows.getByRole("button", { name: "All answers" })).toHaveAttribute("aria-pressed", "true");
    await expect(chartShows.getByRole("button", { name: "Hike only" })).toHaveAttribute("aria-pressed", "false");
    await expect(legendEntries.filter({ hasText: "Hike" })).toHaveAttribute("data-selected", "true");
    await expect(legendEntries.filter({ hasText: "Hold" })).toHaveAttribute("data-selected", "false");
    await expect(legendEntries.filter({ hasText: "Hike" })).toContainText("(selected)");
    await settle(page, 400);
    expect(world.candleRequests.slice(before)).toEqual([]);
    await shot(page, "all-answers-other-selected.png");
  });

  await test.step("a timeframe flip loads each answer once; flipping back loads nothing", async () => {
    const answerCoins = [FED.hold, FED.cut, FED.hike].map((id) => coin(id, 0));
    const before = world.candleRequests.length;
    await page.locator('[data-parity-id="chart-toolbar"]').getByRole("button", { name: "1h", exact: true }).click();
    await expect.poll(() => world.candleRequests.slice(before).filter((r) => r.interval === "1h").length).toBeGreaterThanOrEqual(3);
    await expect(legendEntries.first().locator('[data-role="outcome-answers-legend-percent"]')).toHaveText(/%$/);
    await settle(page, 400);
    const flipped = world.candleRequests.slice(before);
    for (const c of answerCoins) {
      expect(flipped.filter((r) => r.coin === c && r.interval === "1h"), `one 1h load of ${c}`).toHaveLength(1);
    }
    expect(flipped.every((r) => r.interval === "1h")).toBe(true);
    const back = world.candleRequests.length;
    await page.locator('[data-parity-id="chart-toolbar"]').getByRole("button", { name: "1d", exact: true }).click();
    await expect(chartShows.getByRole("button", { name: "All answers" })).toHaveAttribute("aria-pressed", "true");
    await settle(page, 600);
    expect(world.candleRequests.slice(back), "cached and fresh: no refetch").toEqual([]);
  });

  await test.step("back to one answer: candles and the stored unit return", async () => {
    await chartShows.getByRole("button", { name: "Hike only" }).click();
    await settle(page, 400);
    const legend = page.locator('[data-role="trading-chart-canvas"]');
    await expect(legend).toBeVisible();
    await expect(page.locator('[data-role="outcome-answers-chart"]')).toHaveCount(0);
    await expect(axisGroup.getByRole("button", { name: "Cents", exact: true })).toHaveAttribute("aria-pressed", "true");
    await expect(legend).toContainText(/C\s*\d+\.\d+¢/);
    await expect.poll(async () => (await chartAxis(page)).kind).toBe("candles");
    const axis = await chartAxis(page);
    expect(axis.labels.length).toBeGreaterThan(1);
    for (const label of axis.labels) expect(label).toMatch(/¢$/);
  });

  await test.step("a market that cannot draw it resets the mode", async () => {
    await chartShows.getByRole("button", { name: "All answers" }).click();
    await settle(page, 300);
    await dispatch(page, [":actions/select-asset", coin(GAME, 0)]);
    await settle(page, 400);
    await expect(chartShows).toHaveCount(0);
    await dispatch(page, [":actions/select-asset", coin(FED.hold, 0)]);
    await settle(page, 400);
    await expect(chartShows.getByRole("button", { name: "Hold only" })).toHaveAttribute("aria-pressed", "true");
  });

  await expectNoOrderSent(page, world);
});

test("chart badges and axis labels read in the active unit @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  const world = await boot(page, { candles: true, balances: [usdcBalance("1000"), outcomeBalance(GAME, 0, 100, 50)] });
  await pickFromList(page, GAME_TITLE, "DET");
  await seedOpenOrders(page, [restingOrder(coin(GAME, 0), { px: 0.56, sz: 100 })]);
  await settle(page, 300);
  const axisGroup = page.locator('[data-role="chart-toolbar-axis-unit"]');
  const badge = page.locator('.chart-open-order-overlays [data-order-kind="order"]');

  await test.step("percent: the order badge and the axis read %", async () => {
    await expect(badge).toHaveCount(1);
    await expect(badge).toContainText(/@ 56(\.0+)?%/);
    await expect(badge).not.toContainText("$");
    await expect(badge).not.toContainText(/0\.6/);
    await expect(badge.locator("button")).toHaveAttribute("aria-label", /at 56(\.0+)?%$/);
    await expect.poll(async () => (await chartAxis(page)).labels?.length ?? 0, { timeout: 10_000 }).toBeGreaterThan(1);
    const axis = await chartAxis(page);
    for (const label of axis.labels) expect(label).toMatch(/^\d+\.\d+%$/);
    for (const label of axis.lastLabels) expect(label).toMatch(/%$/);
    await shot(page, "badge-percent.png");
  });

  await test.step("cents: the same badge and axis read ¢", async () => {
    await axisGroup.getByRole("button", { name: "Cents", exact: true }).click();
    await settle(page, 400);
    await expect(badge).toHaveCount(1);
    await expect(badge).toContainText(/@ 56(\.0+)?¢/);
    await expect(badge).not.toContainText("$");
    await expect.poll(async () => ((await chartAxis(page)).labels || []).every((l) => /¢$/.test(l))).toBe(true);
    const axis = await chartAxis(page);
    expect(axis.labels.length).toBeGreaterThan(1);
    for (const label of axis.lastLabels) expect(label).toMatch(/¢$/);
    await shot(page, "badge-cents.png");
  });

  await test.step("a perp axis carries no unit", async () => {
    await dispatch(page, [":actions/select-asset", "BTC"]);
    await settle(page, 400);
    await expect
      .poll(async () => {
        const labels = (await chartAxis(page)).labels || [];
        return labels.length > 1 && labels.every((l) => /^[\d,.]+$/.test(l));
      }, { timeout: 10_000 })
      .toBe(true);
  });

  await expectNoOrderSent(page, world);
});

test("leaving the Outcome tab returns the selector to its full-width dropdown @regression", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 900 });
  await boot(page);
  await openOutcomeTab(page);

  const panel = page.locator('[data-parity-id="asset-selector-desktop"]');
  await expect(panel).toHaveAttribute("data-layout", "outcome-panel");
  const box = () =>
    panel.evaluate((node) => {
      const r = node.getBoundingClientRect();
      const s = node.style;
      const strip = node.closest("[data-parity-id='market-strip']").getBoundingClientRect();
      return { width: Math.round(r.width), strip: Math.round(strip.width), inline: [s.top, s.left, s.width, s.height] };
    });
  expect((await box()).width).toBeLessThanOrEqual(520);

  await panel.getByRole("button", { name: "Perps", exact: true }).click();
  await expect(panel).toHaveAttribute("data-layout", "dropdown");
  await expect.poll(async () => (await box()).inline).toEqual(["", "", "", ""]);
  const perps = await box();
  expect(perps.width).toBeGreaterThan(520);
  expect(Math.abs(perps.width - perps.strip)).toBeLessThanOrEqual(2);

  await panel.getByRole("button", { name: "Outcome", exact: true }).click();
  await expect(panel).toHaveAttribute("data-layout", "outcome-panel");
  await expect.poll(async () => (await box()).width).toBeLessThanOrEqual(520);
});
