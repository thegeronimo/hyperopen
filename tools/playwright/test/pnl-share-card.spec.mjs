import { expect, test } from "../support/guarded_test.mjs";
import { dispatch, visitRoute, waitForIdle } from "../support/hyperopen.mjs";

const WINNING_POSITION = {
  type: "oneWay",
  dex: null,
  position: {
    coin: "SOL",
    szi: "41.2",
    entryPx: "142.08",
    markPx: "168.90",
    positionValue: "6958.68",
    unrealizedPnl: "18204.11",
    returnOnEquity: "2.146",
    liquidationPx: "98.4",
    marginUsed: "8481.2",
    leverage: { type: "cross", value: 20 },
    cumFunding: { allTime: "24.5", sinceOpen: "18.4" }
  }
};

const LOSING_POSITION = {
  type: "oneWay",
  dex: null,
  position: {
    coin: "AMZN",
    szi: "39",
    entryPx: "262.87",
    markPx: "257.82",
    positionValue: "10054.98",
    unrealizedPnl: "-3946.44",
    returnOnEquity: "-0.384",
    liquidationPx: "251.1",
    marginUsed: "512.75",
    leverage: { type: "isolated", value: 20 },
    cumFunding: { allTime: "41.1", sinceOpen: "41.1" }
  }
};

async function openDefaultShareCard(page, position) {
  await dispatch(page, [":actions/open-pnl-share-card", position]);
  await expect(page.locator("[data-role='pnl-share-modal']")).toBeVisible();
  await expect(page.locator("[data-role='pnl-share-card-svg']")).toBeVisible();
}

async function openShareCard(page, position, template = "neon-arrow") {
  await openDefaultShareCard(page, position);
  await selectTemplate(page, template);
}

async function cardText(page) {
  return page.evaluate(() =>
    Array.from(
      document.querySelectorAll("[data-role='pnl-share-card-svg'] text")
    ).map((node) => node.textContent)
  );
}

async function rasterizeCard(page) {
  return page.evaluate(async () => {
    const node = document.querySelector("[data-role='pnl-share-card-svg']");
    const result = await globalThis.hyperopen.pnl_share.raster.render_png(node, {
      scale: 2,
      dataUrl: true,
      fonts: [
        { family: "JetBrains Mono", weight: 400, url: "/fonts/JetBrainsMono-Regular.woff2" },
        { family: "JetBrains Mono", weight: 500, url: "/fonts/JetBrainsMono-Medium.woff2" }
      ]
    });
    return {
      width: result.width,
      height: result.height,
      bytes: result.blob.size,
      type: result.blob.type,
      head: Array.from(atob(result.dataUrl.split(",")[1].slice(0, 16)))
        .slice(0, 8)
        .map((c) => c.charCodeAt(0))
    };
  });
}

const SOLAR_FONTS = {
  "solar-courier": [
    { family: "Barlow Condensed", weight: 900, url: "/fonts/BarlowCondensed-Black.woff2" },
    {
      family: "Barlow Condensed",
      weight: 900,
      style: "italic",
      url: "/fonts/BarlowCondensed-BlackItalic.woff2"
    },
    { family: "Barlow Condensed", weight: 700, url: "/fonts/BarlowCondensed-Bold.woff2" },
    { family: "Space Grotesk", weight: 700, url: "/fonts/SpaceGrotesk-Bold.woff2" }
  ],
  "solar-eclipse": [
    { family: "Space Grotesk", weight: 700, url: "/fonts/SpaceGrotesk-Bold.woff2" },
    { family: "Space Grotesk", weight: 400, url: "/fonts/SpaceGrotesk-Regular.woff2" }
  ]
};

async function selectTemplate(page, template) {
  const option = page.locator(
    `[data-role='pnl-share-template-option'][data-template='${template}']`
  );
  await option.click();
  await expect(option).toHaveAttribute("aria-pressed", "true");
  await expect(page.locator("[data-role='pnl-share-card-svg']")).toHaveAttribute(
    "data-template",
    template
  );
}

async function exportedPixel(page, fonts, designX, designY) {
  return page.evaluate(
    async ({ fonts, designX, designY }) => {
      const node = document.querySelector("[data-role='pnl-share-card-svg']");
      const linked = Array.from(node.querySelectorAll("image")).filter(
        (image) => !image.getAttribute("href").startsWith("data:")
      ).length;
      const result = await globalThis.hyperopen.pnl_share.raster.render_png(node, {
        scale: 2,
        dataUrl: true,
        fonts
      });
      const image = new Image();
      image.src = result.dataUrl;
      await image.decode();
      const canvas = document.createElement("canvas");
      canvas.width = result.width;
      canvas.height = result.height;
      const context = canvas.getContext("2d");
      context.drawImage(image, 0, 0);
      const scale = result.width / 1600;
      const [r, g, b] = context.getImageData(
        Math.round(designX * scale),
        Math.round(designY * scale),
        1,
        1
      ).data;
      return { width: result.width, height: result.height, linked, r, g, b };
    },
    { fonts, designX, designY }
  );
}

const STUB_ICON =
  '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32">' +
  '<circle cx="16" cy="16" r="16" fill="#f7931a"/>' +
  '<path d="M9 8h9a6 6 0 0 1 0 12H9z" fill="#ffffff"/></svg>';

async function stubCoinIcons(page) {
  await page.route("**/api/coin-icon/**", (route) =>
    route.fulfill({
      status: 200,
      contentType: "image/svg+xml",
      headers: { "access-control-allow-origin": "*" },
      body: STUB_ICON
    })
  );
}

const CLOSED_ROUND_TRIP_FILLS = [
  { coin: "SOL", tid: 903, dir: "Close Long", time: 1787397900000, side: "A", sz: "20", startPosition: "20",
    px: "170.10", closedPnl: "560.4", fee: "1.2", hash: "0x" + "c".repeat(64) },
  { coin: "SOL", tid: 902, dir: "Close Long", time: 1787390000000, side: "A", sz: "20", startPosition: "40",
    px: "167.70", closedPnl: "512.4", fee: "1.2", hash: "0x" + "b".repeat(64) },
  { coin: "SOL", tid: 901, dir: "Open Long", time: 1787300000000, side: "B", sz: "40", startPosition: "0",
    px: "142.08", closedPnl: "0", fee: "2.1", hash: "0x" + "a".repeat(64) }
];

const SHARE_OWNER_ADDRESS = "0x00000000000000000000000000000000000c1053";

async function connectShareOwner(page) {
  await page.evaluate(
    ({ owner }) => {
      const c = globalThis.cljs.core;
      const store = globalThis.hyperopen.system.store;
      const kwPath = (...segments) =>
        c.PersistentVector.fromArray(segments.map((segment) => c.keyword(segment)), true);
      let next = c.deref(store);
      next = c.assoc_in(next, kwPath("wallet", "connected?"), true);
      next = c.assoc_in(next, kwPath("wallet", "address"), owner);
      c.reset_BANG_(store, next);
    },
    { owner: SHARE_OWNER_ADDRESS }
  );
  await waitForIdle(page);
}

async function seedTradeHistoryFills(page, fills) {
  await connectShareOwner(page);
  await page.evaluate((rows) => {
    const c = globalThis.cljs.core;
    const store = globalThis.hyperopen.system.store;
    const path = c.PersistentVector.fromArray([c.keyword("orders"), c.keyword("fills")], true);
    const opts = c.PersistentArrayMap.fromArray([c.keyword("keywordize-keys"), true], true);
    c.reset_BANG_(store, c.assoc_in(c.deref(store), path, c.js__GT_clj(rows, opts)));
  }, fills);
}

function ownClearinghouseState(position) {
  const summary = {
    accountValue: "50000",
    totalNtlPos: position.position.positionValue,
    totalRawUsd: "50000",
    totalMarginUsed: position.position.marginUsed
  };
  return {
    marginSummary: summary,
    crossMarginSummary: summary,
    crossMaintenanceMarginUsed: "0",
    withdrawable: "40000",
    assetPositions: [position]
  };
}

async function routeOwnClearinghouse(page, position) {
  await page.route("**/info", async (route) => {
    const payload = JSON.parse(route.request().postData() || "{}");
    const own = String(payload?.user || "").toLowerCase() === SHARE_OWNER_ADDRESS;
    if (!own || payload?.type !== "clearinghouseState") {
      await route.continue();
      return;
    }
    const body = payload.dex
      ? { assetPositions: [], marginSummary: {}, crossMarginSummary: {} }
      : ownClearinghouseState(position);
    await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  });
}

async function seedOwnPosition(page, position) {
  await page.routeWebSocket("wss://api.hyperliquid.xyz/**", () => {});
  await routeOwnClearinghouse(page, position);
  await visitRoute(page, "/trade");
  await waitForIdle(page);
  await dispatch(page, [":actions/select-account-info-tab", ":positions"]);
  await connectShareOwner(page);
  await page.evaluate((clearinghouseState) => {
    const c = globalThis.cljs.core;
    const store = globalThis.hyperopen.system.store;
    const path = c.PersistentVector.fromArray([c.keyword("webdata2")], true);
    const opts = c.PersistentArrayMap.fromArray([c.keyword("keywordize-keys"), true], true);
    const webdata2 = c.js__GT_clj({ clearinghouseState }, opts);
    c.reset_BANG_(store, c.assoc_in(c.deref(store), path, webdata2));
  }, ownClearinghouseState(position));
  await waitForIdle(page);
}

test.describe("pnl share card", () => {
  test.beforeEach(async ({ page }) => {
    await visitRoute(page, "/trade");
    await waitForIdle(page);
  });

  test("a first open lands on solar eclipse with the solar cards leading @regression", async ({
    page
  }) => {
    await openDefaultShareCard(page, WINNING_POSITION);

    await expect(page.locator("[data-role='pnl-share-card-svg']")).toHaveAttribute(
      "data-template",
      "solar-eclipse"
    );
    const options = page.locator("[data-role='pnl-share-template-option']");
    expect(
      await options.evaluateAll((nodes) => nodes.map((node) => node.dataset.template))
    ).toEqual(["solar-eclipse", "solar-courier", "neon-arrow", "number-hero"]);
    await expect(options.first()).toHaveAttribute("aria-pressed", "true");
    expect(await cardText(page)).toContain("+214.6%");
  });

  test("opens from a position and renders the figures the row shows @regression", async ({
    page
  }) => {
    await openShareCard(page, WINNING_POSITION);

    const texts = await cardText(page);
    expect(texts).toContain("+214.6%");
    expect(texts).toContain("SOL");
    expect(texts).toContain("LONG 20X");
    expect(texts).toContain("$142.08");
    expect(texts).toContain("$168.90");
    expect(
      texts.some((t) => t.includes("UNREALIZED")),
      "an open position's PnL must be labelled unrealized"
    ).toBe(true);
  });

  test("switching template repaints the art and moves no numbers @regression", async ({
    page
  }) => {
    await openShareCard(page, WINNING_POSITION);
    const before = await cardText(page);

    await page.locator("[data-role='pnl-share-template-option'][data-template='number-hero']").click();
    await expect(
      page.locator("[data-role='pnl-share-template-option'][data-template='number-hero']")
    ).toHaveAttribute("aria-pressed", "true");

    const after = await cardText(page);
    for (const figure of ["+214.6%", "$142.08", "$168.90"]) {
      expect(before, `before: ${figure}`).toContain(figure);
      expect(after, `after: ${figure}`).toContain(figure);
    }
    expect(after, "the two templates must not render identically").not.toEqual(before);
  });

  test("a toggled-off field leaves nothing behind @regression", async ({ page }) => {
    await openShareCard(page, WINNING_POSITION);
    expect(await cardText(page)).toContain("Entry Price");

    await page.locator("[data-role='pnl-share-field-toggle'][data-field='show-prices?']").click();
    await expect(
      page.locator("[data-role='pnl-share-field-toggle'][data-field='show-prices?']")
    ).toHaveAttribute("aria-pressed", "false");

    const texts = await cardText(page);
    expect(texts).not.toContain("Entry Price");
    expect(texts).not.toContain("Mark Price");
    expect(texts.filter((t) => t.trim() === ""), "no blank text nodes left behind").toHaveLength(0);
  });

  test("the losing treatment repaints and says so @regression", async ({ page }) => {
    await openShareCard(page, LOSING_POSITION);
    const texts = await cardText(page);
    expect(texts).toContain("-38.4%");
    expect(texts).toContain("CERTIFIED L");
    expect(texts.some((t) => t.includes("UNREALIZED LOSS"))).toBe(true);
  });

  test("the on-screen card rasterizes to a 2x PNG @regression", async ({ page }) => {
    await openShareCard(page, WINNING_POSITION);
    const png = await rasterizeCard(page);

    expect(png.head).toEqual([137, 80, 78, 71, 13, 10, 26, 10]);
    expect(png.width).toBe(2160);
    expect(png.height).toBe(1216);
    expect(png.type).toBe("image/png");
    expect(
      png.bytes,
      "a card this dense should not encode to a near-empty PNG"
    ).toBeGreaterThan(20_000);
  });

  test("the caption counter tracks what X will accept @regression", async ({ page }) => {
    await openShareCard(page, WINNING_POSITION);
    const counter = page.locator("[data-role='pnl-share-caption-count']");
    await expect(counter).toHaveText("0/280");

    await page.locator("[data-role='pnl-share-caption']").fill("gm");
    await expect(counter).toHaveText("2/280");
  });

  test("size and wallet are off by default and stay one click away @regression", async ({
    page
  }) => {
    await openShareCard(page, WINNING_POSITION);

    const sizeToggle = page.locator(
      "[data-role='pnl-share-field-toggle'][data-field='show-size?']"
    );
    const walletToggle = page.locator(
      "[data-role='pnl-share-field-toggle'][data-field='show-handle?']"
    );

    await expect(sizeToggle).toHaveAttribute("aria-pressed", "false");
    await expect(walletToggle).toHaveAttribute("aria-pressed", "false");

    let texts = await cardText(page);
    expect(texts.join(" ")).not.toContain("41.2 SOL");
    expect(texts.join(" ")).not.toContain("0x");
    expect(texts, "the fields that are on still are").toContain("$142.08");

    await sizeToggle.click();
    await expect(sizeToggle).toHaveAttribute("aria-pressed", "true");
    texts = await cardText(page);
    expect(texts.join(" ")).toContain("41.2 SOL");

    await walletToggle.click();
    await expect(walletToggle).toHaveAttribute("aria-pressed", "true");
    expect((await cardText(page)).join(" ")).not.toContain("0x");
  });

  test("the dollar P&L is off by default on every template and opt-in @regression", async ({
    page
  }) => {
    await openShareCard(page, WINNING_POSITION);

    const pnlToggle = page.locator(
      "[data-role='pnl-share-field-toggle'][data-field='show-pnl?']"
    );
    await expect(pnlToggle).toHaveAttribute("aria-pressed", "false");

    for (const template of ["neon-arrow", "number-hero"]) {
      await page
        .locator(`[data-role='pnl-share-template-option'][data-template='${template}']`)
        .click();
      expect(
        (await cardText(page)).join(" "),
        `${template} must not print the dollar amount unasked`
      ).not.toContain("18,204");
    }

    await pnlToggle.click();
    await expect(pnlToggle).toHaveAttribute("aria-pressed", "true");

    for (const template of ["number-hero", "neon-arrow"]) {
      await page
        .locator(`[data-role='pnl-share-template-option'][data-template='${template}']`)
        .click();
      expect(await cardText(page), `${template} prints it once opted in`).toContain(
        "+$18,204.11"
      );
    }
  });

  test("the solar cards print the position in the designer's wording @regression", async ({
    page
  }) => {
    await openShareCard(page, WINNING_POSITION);

    for (const template of ["solar-courier", "solar-eclipse"]) {
      await selectTemplate(page, template);
      const texts = await cardText(page);
      expect(texts, template).toContain("SOL");
      expect(texts, template).toContain("LONG 20×");
      expect(texts, template).toContain("+214.6%");
      expect(texts, template).toContain("UNREALIZED PROFIT");
      expect(texts, template).toContain("$142.08");
      expect(texts, template).toContain("$168.90");
    }

    await selectTemplate(page, "solar-courier");
    expect(await cardText(page)).toContain("PRINTED");
  });

  test("a losing solar card swaps the plate and the wording @regression", async ({ page }) => {
    await openShareCard(page, LOSING_POSITION);

    for (const template of ["solar-courier", "solar-eclipse"]) {
      await selectTemplate(page, template);
      const texts = await cardText(page);
      expect(texts, template).toContain("−38.4%");
      expect(texts, template).toContain("UNREALIZED LOSS");
      await expect(
        page.locator("[data-role='pnl-share-card-svg'] image")
      ).toHaveAttribute("href", `/share-cards/${template}-loss.webp`);
    }

    await selectTemplate(page, "solar-courier");
    expect(await cardText(page)).toContain("CERTIFIED L");
  });

  test("ticking fields on a solar card never shrinks the artwork @regression", async ({
    page
  }) => {
    await openShareCard(page, WINNING_POSITION);

    const details = page.locator("[data-role='pnl-share-details']");
    const art = page.locator("[data-role='pnl-share-card-svg'] image");
    const fundingToggle = page.locator(
      "[data-role='pnl-share-field-toggle'][data-field='show-funding?']"
    );

    for (const template of ["solar-courier", "solar-eclipse"]) {
      await selectTemplate(page, template);
      await expect(fundingToggle).toHaveAttribute("aria-pressed", "false");
      await expect(details).toHaveCount(0);
      const before = await art.boundingBox();

      for (const field of ["show-funding?", "show-size?", "show-pnl?"]) {
        await page
          .locator(`[data-role='pnl-share-field-toggle'][data-field='${field}']`)
          .click();
      }
      await expect(details).toHaveCount(1);
      const texts = await cardText(page);
      expect(texts, template).toContain("FUNDING");
      expect(texts, template).toContain("POSITION SIZE");
      expect(texts, template).toContain("DOLLAR P&L");
      expect(texts, template).toContain("+$18,204.11");

      const after = await art.boundingBox();
      expect(after.width, `${template} art keeps its width`).toBeCloseTo(before.width, 1);
      expect(after.height, `${template} art keeps its height`).toBeCloseTo(before.height, 1);

      for (const field of ["show-funding?", "show-size?", "show-pnl?"]) {
        await page
          .locator(`[data-role='pnl-share-field-toggle'][data-field='${field}']`)
          .click();
      }
      await expect(details).toHaveCount(0);
    }

    await selectTemplate(page, "neon-arrow");
    await expect(
      fundingToggle,
      "unticking funding on a solar card leaves the other cards at their default"
    ).toHaveAttribute("aria-pressed", "true");
  });

  test("the solar artwork is inlined into the exported PNG @regression", async ({ page }) => {
    await openShareCard(page, WINNING_POSITION);

    await selectTemplate(page, "solar-courier");
    const courier = await exportedPixel(page, SOLAR_FONTS["solar-courier"], 1500, 800);
    expect(courier.width).toBe(2160);
    expect(courier.height).toBe(1216);
    expect(courier.linked, "on screen the plate is a same-origin link").toBe(1);
    expect(courier.g, "the profit jacket is green in the export").toBeGreaterThan(courier.r);
    expect(courier.g).toBeGreaterThan(courier.b);

    await selectTemplate(page, "solar-eclipse");
    const eclipse = await exportedPixel(page, SOLAR_FONTS["solar-eclipse"], 1380, 190);
    expect(
      eclipse.r + eclipse.g + eclipse.b,
      "the sun flare is bright in the export, not the fallback black"
    ).toBeGreaterThan(300);
  });

  test("the real coin icon is embedded, not linked @regression", async ({ page }) => {
    await stubCoinIcons(page);
    await openShareCard(page, WINNING_POSITION);

    const image = page.locator("[data-role='pnl-share-card-svg'] image");
    await expect(image).toHaveCount(1);

    const href = await image.getAttribute("href");
    expect(
      href.startsWith("data:image/svg+xml;base64,"),
      "an external href would render the broken-image placeholder once rasterized"
    ).toBe(true);

    const png = await rasterizeCard(page);
    expect(png.head).toEqual([137, 80, 78, 71, 13, 10, 26, 10]);
    expect(png.width).toBe(2160);
  });

  test("an unreachable icon falls back to the monogram @regression", async ({ page }) => {
    await page.route("**/api/coin-icon/**", (route) => route.fulfill({ status: 404, body: "" }));
    await openShareCard(page, WINNING_POSITION);

    await expect(page.locator("[data-role='pnl-share-card-svg'] image")).toHaveCount(0);
    expect(await cardText(page)).toContain("S");

    const png = await rasterizeCard(page);
    expect(png.width, "a missing icon must not break the export").toBe(2160);
  });

  test("escape closes the modal @regression", async ({ page }) => {
    await openShareCard(page, WINNING_POSITION);
    await page.locator("[data-role='pnl-share-modal']").press("Escape");
    await expect(page.locator("[data-role='pnl-share-modal']")).toHaveCount(0);
  });

  test("a closed round trip opens from its Trade History row as a realized card @regression", async ({
    page
  }) => {
    await dispatch(page, [":actions/select-account-info-tab", ":trade-history"]);
    await seedTradeHistoryFills(page, CLOSED_ROUND_TRIP_FILLS);

    const triggers = page.locator(
      "[data-role='account-tab-rows-viewport'] [data-role='pnl-share-trigger']"
    );
    await expect(triggers).toHaveCount(2);
    await triggers.first().click();

    await expect(page.locator("[data-role='pnl-share-modal']")).toBeVisible();
    await expect(page.locator("[data-role='pnl-share-card-svg']")).toHaveAttribute(
      "data-template",
      "solar-eclipse"
    );
    const texts = await cardText(page);
    expect(texts).toContain("+18.9%");
    expect(texts).toContain("EXIT");
    expect(texts).toContain("$168.90");
    expect(texts).toContain("REALIZED PROFIT");
    expect(texts).toContain("HELD 1d 03h");
    expect(texts.some((t) => t.includes("UNREALIZED"))).toBe(false);
    await expect(
      page.locator("[data-role='pnl-share-field-toggle'][data-field='show-funding?']")
    ).toHaveCount(0);

    await page.keyboard.press("Escape");
    await expect(page.locator("[data-role='pnl-share-modal']")).toHaveCount(0);
  });

  test("escape hands focus back to the Positions trigger that opened the card @regression", async ({
    page
  }) => {
    await seedOwnPosition(page, WINNING_POSITION);

    const trigger = page.locator(
      "[data-role='account-tab-rows-viewport'] [data-role='pnl-share-trigger']"
    );
    await expect(trigger).toHaveCount(1);
    await trigger.click();
    await expect(page.locator("[data-role='pnl-share-modal']")).toBeVisible();

    await page.keyboard.press("Escape");
    await expect(page.locator("[data-role='pnl-share-modal']")).toHaveCount(0);
    await expect(trigger).toBeFocused();
  });

  test("escape and Close hand focus back to the Trade History trigger that opened the card @regression", async ({
    page
  }) => {
    await dispatch(page, [":actions/select-account-info-tab", ":trade-history"]);
    await seedTradeHistoryFills(page, CLOSED_ROUND_TRIP_FILLS);

    const triggers = page.locator(
      "[data-role='account-tab-rows-viewport'] [data-role='pnl-share-trigger']"
    );
    await expect(triggers).toHaveCount(2);

    const second = triggers.nth(1);
    await second.click();
    await expect(page.locator("[data-role='pnl-share-modal']")).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(page.locator("[data-role='pnl-share-modal']")).toHaveCount(0);
    await expect(second, "focus returns to the row that was clicked, not the first").toBeFocused();

    const first = triggers.first();
    await first.click();
    await expect(page.locator("[data-role='pnl-share-modal']")).toBeVisible();
    await page.locator("[data-role='pnl-share-close']").click();
    await expect(page.locator("[data-role='pnl-share-modal']")).toHaveCount(0);
    await expect(first).toBeFocused();
  });
});
