import { expect, test } from "../support/guarded_test.mjs";
import { visitRoute, waitForIdle } from "../support/hyperopen.mjs";

test.use({ timezoneId: "UTC" });

async function clearStrategiesStores(page) {
  await page.evaluate(async () => {
    const db = await new Promise((resolve, reject) => {
      const request = indexedDB.open("hyperopen-persistence");
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    const names = ["strategies-sleeves", "strategies-documents", "strategies-journal"].filter((name) =>
      db.objectStoreNames.contains(name)
    );
    if (names.length === 0) {
      db.close();
      return;
    }
    await new Promise((resolve, reject) => {
      const tx = db.transaction(names, "readwrite");
      for (const name of names) tx.objectStore(name).clear();
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
    db.close();
  });
}

test.describe("Strategies section @smoke", () => {
  test("adds a paper sleeve, edits it and restores it after a direct reload", async ({ page }) => {
    const sectionErrors = [];
    page.on("console", (message) => {
      if (message.type() === "error" && message.text().includes("strategies")) {
        sectionErrors.push(message.text());
      }
    });

    await visitRoute(page, "/strategies");
    await clearStrategiesStores(page);
    await visitRoute(page, "/strategies");

    await expect(page.locator("[data-role='strategies-home']")).toBeVisible();
    await expect(page.locator("[data-role='strategies-paper-note']")).toBeVisible();
    await expect(page.locator("[data-role='strategies-strategy-card']")).toHaveCount(1);
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toHaveCount(0);

    await page.locator("[data-role='strategies-add-sleeve']").first().click();
    await waitForIdle(page);
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toHaveCount(1);

    await page.locator("[data-role='strategies-open-sleeve']").click();
    await waitForIdle(page);
    await expect(page).toHaveURL(/\/strategies\/weekend-reversal$/);
    await expect(page.locator("[data-role='strategies-current-run']")).toBeVisible();
    await expect(page.locator("[data-role='strategies-countdown']")).toBeVisible();
    await page.locator("[data-role='strategies-open-settings']").click();
    await expect(page.locator("[data-role='strategies-sleeve-settings']")).toBeVisible();

    const allocated = page.locator("[data-role='strategies-allocated-input']");
    await allocated.fill("2500");
    await allocated.press("Tab");

    const leverage = page.locator("[data-role='strategies-parameter-leverage']");
    await leverage.fill("2");
    await leverage.press("Tab");

    const minimum = page.locator("[data-role='strategies-parameter-minimum-eligible']");
    await minimum.fill("99");
    await minimum.press("Tab");
    await expect(page.getByRole("alert")).toContainText("above its maximum 34");
    await waitForIdle(page);

    await page.goto("/strategies/weekend-reversal");
    await expect(page.locator("[data-role='strategies-current-run']")).toBeVisible({ timeout: 30_000 });
    await expect(page.locator("[data-role='strategies-no-sleeve']")).toHaveCount(0);
    await page.locator("[data-role='strategies-open-settings']").click();
    await expect(page.locator("[data-role='strategies-allocated-input']")).toHaveValue("2500");
    await expect(page.locator("[data-role='strategies-parameter-leverage']")).toHaveValue("2");
    await expect(page.locator("[data-role='strategies-parameter-minimum-eligible']")).toHaveValue("8");

    await page.goto("/strategies");
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toHaveCount(1, { timeout: 30_000 });
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toContainText("$2,500");

    expect(sectionErrors).toEqual([]);
  });
});
