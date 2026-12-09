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
    await minimum.fill("999");
    await minimum.press("Tab");
    await expect(page.getByRole("alert")).toContainText("above its maximum 500");
    await waitForIdle(page);

    await page.goto("/strategies/weekend-reversal");
    await expect(page.locator("[data-role='strategies-current-run']")).toBeVisible({ timeout: 30_000 });
    await expect(page.locator("[data-role='strategies-no-sleeve']")).toHaveCount(0);
    await page.locator("[data-role='strategies-open-settings']").click();
    await expect(page.locator("[data-role='strategies-allocated-input']")).toHaveValue("2500");
    await expect(page.locator("[data-role='strategies-parameter-leverage']")).toHaveValue("2");
    await expect(page.locator("[data-role='strategies-parameter-minimum-eligible']")).toHaveValue("12");

    await page.goto("/strategies");
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toHaveCount(1, { timeout: 30_000 });
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toContainText("$2,500");

    expect(sectionErrors).toEqual([]);
  });

  async function seedHoldingRunTwoWeeksAgo(page) {
    await page.evaluate(async () => {
      const db = await new Promise((resolve, reject) => {
        const request = indexedDB.open("hyperopen-persistence");
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
      });
      const utcMondayOfTwoWeeksAgo = (() => {
        const d = new Date(Date.now() - 14 * 86400000);
        d.setUTCHours(5, 0, 0, 0);
        while (d.getUTCDay() !== 1) d.setUTCDate(d.getUTCDate() - 1);
        return d.getTime();
      })();
      const sleeveId = "sleeve-seeded";
      const runId = `${sleeveId}/seeded/paper`;
      const sleeveEdn =
        `{:id "${sleeveId}" :strategy-id :weekend-reversal :strategy-version 1 ` +
        `:account {:address "" :kind :main :vault-address nil} :mode :paper :armed? true ` +
        `:allocated-usd 1000 :parameters {:universe-coins ["xyz:AAPL"]} :created-at-ms 1}`;
      const runEdn =
        `{:id "${runId}" :sleeve-id "${sleeveId}" :strategy-id :weekend-reversal :strategy-version 1 ` +
        `:provenance :paper :state :holding :cycle-id "seeded" :cycle-start-ms ${utcMondayOfTwoWeeksAgo} ` +
        `:allocated-usd 1000 :parameters {:universe-coins ["xyz:AAPL"]} :markets {} :positions {} :snapshots {} ` +
        `:steps-done #{:reference :signal :entry :hold} :step-log [] :runner-health :ok :revision 1}`;
      await new Promise((resolve, reject) => {
        const tx = db.transaction(["strategies-sleeves", "strategies-journal"], "readwrite");
        tx.objectStore("strategies-sleeves").put(
          { "record-id": sleeveId, "schema-version": 1, "saved-at-ms": 1, edn: sleeveEdn },
          sleeveId
        );
        tx.objectStore("strategies-journal").put(
          { "record-id": runId, "schema-version": 1, "saved-at-ms": 1, kind: "run", "run-id": runId, edn: runEdn },
          runId
        );
        tx.oncomplete = () => resolve();
        tx.onerror = () => reject(tx.error);
      });
      db.close();
    });
  }

  test("holds an exit found weeks late, lights the mailbox on any route, and closes on confirmation", async ({ page }) => {
    await visitRoute(page, "/strategies");
    await clearStrategiesStores(page);
    await seedHoldingRunTwoWeeksAgo(page);

    await visitRoute(page, "/trade");
    const inboxButton = page.locator("[data-role='header-inbox-button']");
    await expect(inboxButton).toHaveAttribute("data-needs-action", "true", { timeout: 30_000 });
    await expect(page.locator("[data-role='header-inbox-count']")).toHaveText("1");

    await inboxButton.click();
    const panel = page.locator("[data-role='header-inbox-panel']");
    await expect(panel).toBeVisible();
    const entries = panel.locator("[data-role='header-inbox-entry']");
    await expect(entries).toHaveCount(1);
    await expect(entries.first()).toContainText("past the 1d 0h automatic resume");
    await panel.locator("[data-role='header-inbox-open-sleeve']").click();
    await expect(page).toHaveURL(/\/strategies\/weekend-reversal$/);
    await expect(page.locator("[data-role='strategies-sleeve-needs-action'], [data-role='strategies-pending-action']").first()).toBeVisible({ timeout: 30_000 });
    const banner = page.locator("[data-role='strategies-pending-action']");
    await expect(banner).toHaveAttribute("data-kind", "held-exit");
    const runState = page.locator("[data-role='strategies-run-state']");
    await expect(runState).toHaveText("Holding");

    await banner.locator("[data-role='strategies-pending-action-button']").click();
    await expect(banner).toHaveCount(0, { timeout: 30_000 });
    await expect(runState).toHaveText("Reconciled", { timeout: 90_000 });
    await expect(inboxButton).toHaveAttribute("data-needs-action", "false");
    await expect(inboxButton).toHaveAttribute("data-lit", "true");

    await inboxButton.click();
    await expect(entries).toHaveCount(2);
    await expect(panel).toContainText("late; the positions were closed when the browser came back");
    await panel.locator("[data-role='header-inbox-dismiss']").first().click();
    await panel.locator("[data-role='header-inbox-dismiss']").first().click();
    await waitForIdle(page);
    await expect(inboxButton).toHaveAttribute("data-lit", "false");

    await page.goto("/strategies");
    await expect(page.locator("[data-role='strategies-sleeve-row']")).toHaveCount(1, { timeout: 30_000 });
    await expect(inboxButton).toHaveAttribute("data-lit", "false");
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
    expect(download.suggestedFilename()).toBe("strategy-weekend-reversal-v2.edn");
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
    await expect(page.locator("[data-role='strategies-editor-save']")).toHaveText("Save as v3 (imported)");
    await page.locator("[data-role='strategies-editor-save']").click();
    await waitForIdle(page);

    await expect(page.locator("[data-role='strategies-editor']")).toHaveCount(0);
    await expect(page.locator("[data-role='strategies-strategy-card']")).toHaveCount(1);
    await expect(page.locator("[data-role='strategies-version-chip']")).toHaveText("v3");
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
