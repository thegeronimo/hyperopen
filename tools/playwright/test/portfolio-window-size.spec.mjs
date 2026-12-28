import { expect, test } from "../support/guarded_test.mjs";
import { WALLET, installOutcomeWorld, seedReadySession } from "../support/outcome_markets_world.mjs";

const DAY_MS = 86_400_000;
const wide = { width: 1440, height: 900 };
const narrow = { width: 1000, height: 900 };

function accountAnswers(now) {
  const days = Array.from({ length: 90 }, (_, i) => now - (89 - i) * DAY_MS);
  const history = {
    accountValueHistory: days.map((time, i) => [time, String(48_000 + i * 25)]),
    pnlHistory: days.map((time, i) => [time, String(i * 25)]),
    vlm: "0"
  };
  const margin = {
    accountValue: "50000",
    totalNtlPos: "66880",
    totalRawUsd: "0",
    totalMarginUsed: "6688"
  };
  return {
    portfolio: ["day", "week", "month", "allTime"].map((range) => [range, history]),
    clearinghouseState: {
      time: now,
      marginSummary: margin,
      crossMarginSummary: margin,
      withdrawable: "40000",
      assetPositions: [
        {
          type: "oneWay",
          position: {
            coin: "BTC",
            szi: "1",
            entryPx: "60000",
            positionValue: "66880",
            liquidationPx: "30000",
            unrealizedPnl: "6880",
            returnOnEquity: "1.1",
            leverage: { type: "cross", value: 10 },
            marginUsed: "6688",
            cumFunding: { allTime: "0", sinceOpen: "0", sinceChange: "0" }
          }
        }
      ]
    }
  };
}

async function openPositions(page) {
  await installOutcomeWorld(page);
  const answers = accountAnswers(Date.now());
  await page.route("https://api.hyperliquid.xyz/info", (route) => {
    const answer = answers[route.request().postDataJSON()?.type];
    return answer
      ? route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify(answer) })
      : route.fallback();
  });
  await page.setViewportSize(wide);
  await page.goto("/portfolio");
  const positions = page.locator("[data-role='account-info-tab-positions']");
  await expect(positions).toBeVisible({ timeout: 15_000 });
  await seedReadySession(page, WALLET);
  await positions.click();
}

test("an open position dialog follows the window's size under a chart hover @regression", async ({ page }) => {
  await openPositions(page);
  await page
    .locator("[data-role='portfolio-account-table'] [data-position-reduce-trigger='true']")
    .first()
    .click({ timeout: 15_000 });
  const dialog = page.locator("[data-position-reduce-surface='true']");
  await expect(dialog).toBeVisible();
  const besideItsRow = await dialog.boundingBox();

  await page.evaluate(() => scrollTo(0, 0));
  const chart = await page.locator("[data-role='portfolio-chart-d3-host']").boundingBox();
  await page.mouse.move(chart.x + chart.width - 30, chart.y + chart.height / 2, { steps: 4 });
  const chartTooltip = page.locator("[data-role='portfolio-chart-hover-tooltip']");
  await expect(chartTooltip).toBeVisible();

  await page.setViewportSize(narrow);
  await expect(chartTooltip).toBeHidden();
  await expect.poll(() => dialog.boundingBox()).not.toEqual(besideItsRow);

  await page.setViewportSize(wide);
  await expect(chartTooltip, "the pointer is on the chart again").toBeVisible();
  await expect.poll(() => dialog.boundingBox()).toEqual(besideItsRow);
  await expect(chartTooltip, "and still is").toBeVisible();
});
