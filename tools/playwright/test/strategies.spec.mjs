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
    await page.locator("[data-role='strategies-add-sleeve']").first().click();
    await waitForIdle(page);
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toHaveCount(2);
    await page.locator("[data-role='strategies-remove-sleeve-row']").last().click();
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

  test("exports the shipped document, imports an edited copy as a new version and shows it in the Portfolio tab", async ({ page }) => {
    await visitRoute(page, "/strategies");
    await clearStrategiesStores(page);
    await visitRoute(page, "/strategies");
    await expect(page.locator("[data-role='strategies-strategy-card']")).toHaveCount(1);
    await expect(page.locator("[data-role='strategies-origin-chip']")).toHaveText("Shipped");

    const downloadPromise = page.waitForEvent("download");
    await page.locator("[data-role='strategies-export-document']").click();
    const download = await downloadPromise;
    expect(download.suggestedFilename()).toBe("strategy-weekend-reversal-v1.edn");
    const exported = await (await download.createReadStream()).toArray().then((chunks) => Buffer.concat(chunks).toString("utf8"));
    expect(exported).toContain(":slippage-cap-bps {:label");
    const edited = exported.replace(":default 10, :min 1, :max 100", ":default 25, :min 1, :max 100");
    expect(edited).not.toBe(exported);

    const chooserPromise = page.waitForEvent("filechooser");
    await page.locator("[data-role='strategies-import']").click();
    const chooser = await chooserPromise;
    await chooser.setFiles({ name: "weekend-edited.edn", mimeType: "application/edn", buffer: Buffer.from(edited, "utf8") });

    await expect(page.locator("[data-role='strategies-editor']")).toBeVisible();
    await expect(page.locator("[data-role='strategies-editor-title']")).toHaveText("Import strategy");
    await expect(page.locator("[data-role='strategies-editor-valid']")).toBeVisible();
    await expect(page.locator("[data-role='strategies-editor-text']")).toHaveValue(/:default 25, :min 1, :max 100/);
    await expect(page.locator("[data-role='strategies-editor-save']")).toHaveText("Save as v2 (imported)");
    await page.locator("[data-role='strategies-editor-save']").click();
    await waitForIdle(page);

    await expect(page.locator("[data-role='strategies-editor']")).toHaveCount(0);
    await expect(page.locator("[data-role='strategies-strategy-card']")).toHaveCount(1);
    await expect(page.locator("[data-role='strategies-version-chip']")).toHaveText("v2");
    await expect(page.locator("[data-role='strategies-origin-chip']")).toHaveText("Imported");

    await page.goto("/strategies");
    await expect(page.locator("[data-role='strategies-origin-chip']")).toHaveText("Imported", { timeout: 30_000 });

    await page.locator("[data-role='strategies-add-sleeve']").click();
    await waitForIdle(page);
    await page.locator("[data-role='strategies-open-sleeve']").click();
    await page.locator("[data-role='strategies-open-settings']").click();
    await page.locator("[data-role='strategies-mode-live']").click();
    await expect(page.locator("[data-role='strategies-mode-error']")).toContainText("one completed paper run");

    await page.goto("/portfolio");
    await page.getByRole("button", { name: "Strategies", exact: true }).click();
    await expect(page.locator("[data-role='portfolio-strategies-tab']")).toBeVisible();
    await expect(page.locator("[data-role='portfolio-strategies-empty']")).toBeVisible({ timeout: 30_000 });
    await page.locator("[data-role='portfolio-strategies-view-compare']").click();
    await expect(page.locator("[data-role='portfolio-strategies-empty']")).toContainText("No sleeves");
  });
});
