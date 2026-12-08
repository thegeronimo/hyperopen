import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(here, "../../..");
const scannedDirs = ["tools/playwright/test", "tools/playwright/support"];
const selfPath = path.relative(repoRoot, fileURLToPath(import.meta.url)).split(path.sep).join("/");

const sleepBaseline = {
  "tools/playwright/support/hyperevm_rpc_guard.mjs": 1,
  "tools/playwright/support/hyperopen.mjs": 2,
  "tools/playwright/support/vol_range_world.mjs": 2,
  "tools/playwright/test/account-tab-lazy-module.spec.mjs": 1,
  "tools/playwright/test/chart-trades.spec.mjs": 2,
  "tools/playwright/test/margin-rec-panel-workbench.spec.mjs": 1,
  "tools/playwright/test/optimizer-black-litterman-views.spec.mjs": 1,
  "tools/playwright/test/optimizer-exposure-map.spec.mjs": 1,
  "tools/playwright/test/outcome-markets.spec.mjs": 4,
  "tools/playwright/test/routes.smoke.spec.mjs": 1,
  "tools/playwright/test/trade-regressions.spec.mjs": 2,
  "tools/playwright/test/trade-twap-advanced.spec.mjs": 1,
  "tools/playwright/test/vol-range-execution.spec.mjs": 1,
  "tools/playwright/test/vol-range-live.spec.mjs": 1,
  "tools/playwright/test/vol-range-repair-replace.spec.mjs": 3,
  "tools/playwright/test/vol-range-report.spec.mjs": 1,
  "tools/playwright/test/vol-range.spec.mjs": 2
};

const sleepPatterns = [
  /\.waitForTimeout\s*\(/g,
  /(?<![\w.])setTimeout\s*\(\s*(?:resolve|res|r)\s*[,)]/g,
  /(?<![\w.])setTimeout\s*\(\s*\(\s*\)\s*=>\s*(?:resolve|res|r)\s*\(/g
];

export function countTimingSleeps(source) {
  return sleepPatterns.reduce((total, pattern) => total + (source.match(pattern) || []).length, 0);
}

function scriptFilesUnder(relDir) {
  const absDir = path.join(repoRoot, relDir);
  if (!fs.existsSync(absDir)) {
    return [];
  }
  return fs.readdirSync(absDir, { withFileTypes: true }).flatMap((entry) => {
    const relPath = `${relDir}/${entry.name}`;
    if (entry.isDirectory()) {
      return scriptFilesUnder(relPath);
    }
    return /\.(mjs|js|cjs|ts)$/.test(entry.name) ? [relPath] : [];
  });
}

export function sleepRatchetViolations(counts, baseline) {
  return Object.entries(counts)
    .filter(([file, count]) => count > (baseline[file] ?? 0))
    .map(([file, count]) =>
      file in baseline
        ? `${file} has ${count} timing sleeps, baseline allows ${baseline[file]}; wait on a condition with expect.poll or a locator assertion instead`
        : `${file} is not in the baseline and has ${count} timing sleeps; wait on a condition with expect.poll or a locator assertion instead`
    )
    .sort();
}

test("the sleep counter sees waitForTimeout and promise-wrapped setTimeout but not test timeouts", () => {
  assert.equal(countTimingSleeps("await page.waitForTimeout(500);\n"), 1);
  assert.equal(countTimingSleeps("await new Promise((r) => setTimeout(r, 2_000));\n"), 1);
  assert.equal(countTimingSleeps("return new Promise((resolve) => setTimeout(resolve, ms));\n"), 1);
  assert.equal(countTimingSleeps("await new Promise((resolve) => setTimeout(() => resolve(), 10));\n"), 1);
  assert.equal(countTimingSleeps("test.setTimeout(90_000);\n"), 0);
  assert.equal(countTimingSleeps("else setTimeout(poll, 0);\n"), 0);
  assert.equal(countTimingSleeps("await expect.poll(() => readState(page)).toBe(true);\n"), 0);
});

test("the ratchet fails a file above its baseline and any new file with a sleep", () => {
  assert.deepEqual(sleepRatchetViolations({ "a.mjs": 1, "b.mjs": 0 }, { "a.mjs": 1 }), []);
  assert.equal(sleepRatchetViolations({ "a.mjs": 2 }, { "a.mjs": 1 }).length, 1);
  assert.equal(sleepRatchetViolations({ "new.mjs": 1 }, {}).length, 1);
});

test("Playwright specs and support files add no timing sleeps beyond the committed baseline", () => {
  const counts = Object.fromEntries(
    scannedDirs
      .flatMap(scriptFilesUnder)
      .filter((relPath) => relPath !== selfPath)
      .map((relPath) => [relPath, countTimingSleeps(fs.readFileSync(path.join(repoRoot, relPath), "utf8"))])
  );
  assert.deepEqual(sleepRatchetViolations(counts, sleepBaseline), []);
});
