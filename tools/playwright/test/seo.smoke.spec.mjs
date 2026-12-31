import { expect, test } from "../support/guarded_test.mjs";
import { extractReleaseMetadataScriptHref } from "../../release-assets/site_metadata.mjs";
import {
  CONTROL_CACHE_CONTROL,
  IMMUTABLE_CACHE_CONTROL,
  THEME_PRELOAD_INLINE_SOURCE,
  expectedDocumentHeaders,
} from "../../release-assets/security_headers.mjs";
import { extractMainScriptBootHrefs } from "../../release-assets/main_script_boot_loader.mjs";
import { isHyperEvmRpcUrl } from "../support/hyperevm_fixtures.mjs";

function extractTitle(html) {
  const match = html.match(/<title>([\s\S]*?)<\/title>/i);
  return match ? match[1].trim() : null;
}

function extractCanonicalHref(html) {
  const match = html.match(/<link\b[^>]*rel=["']canonical["'][^>]*href=["']([^"']+)["'][^>]*>/i);
  return match ? match[1] : null;
}

function extractStylesheetHref(html) {
  const match = html.match(/<link\b[^>]*rel=["']stylesheet["'][^>]*href=["']([^"']+)["'][^>]*>/i);
  return match ? match[1] : null;
}

test("robots.txt returns plain text without html @smoke", async ({ request }) => {
  const response = await request.get("/robots.txt");
  const body = await response.text();

  expect(response.ok()).toBe(true);
  expect(response.headers()["content-type"]).toContain("text/plain");
  expect(body).toContain("User-agent: *");
  expect(body).toContain("Sitemap:");
  expect(body).not.toMatch(/<html\b/i);
  expect(body).not.toMatch(/<!doctype html/i);
});

test("sitemap.xml returns xml @smoke", async ({ request }) => {
  const response = await request.get("/sitemap.xml");
  const body = await response.text();

  expect(response.ok()).toBe(true);
  expect(response.headers()["content-type"]).toMatch(/xml/i);
  expect(body).toMatch(/^<\?xml version="1\.0" encoding="UTF-8"\?>/i);
  expect(body).toContain("<urlset");
});

test("trade direct load returns the trade-specific title @smoke", async ({ request }) => {
  const response = await request.get("/trade");
  const body = await response.text();

  expect(response.ok()).toBe(true);
  expect(response.headers()["content-type"]).toContain("text/html");
  for (const [headerName, expectedValue] of Object.entries(expectedDocumentHeaders())) {
    expect(response.headers()[headerName]).toBe(expectedValue);
  }
  expect(extractTitle(body)).toBe("Trade perpetuals on Hyperliquid with an open-source client");
  const inlineScripts = [...body.matchAll(/<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi)].map(
    (match) => match[1]
  );
  expect(inlineScripts).toEqual([THEME_PRELOAD_INLINE_SOURCE]);
});

test("portfolio direct load returns the portfolio-specific title @smoke", async ({ request }) => {
  const response = await request.get(
    "/portfolio?spectate=0x162cc7c861ebd0c06b3d72319201150482518185&range=1y&scope=all&chart=returns&bench=BTC&tab=performance-metrics",
    { maxRedirects: 0 }
  );
  const body = await response.text();

  expect(response.ok()).toBe(true);
  expect(response.headers().location).toBeUndefined();
  expect(response.headers()["content-type"]).toContain("text/html");
  expect(extractTitle(body)).toBe("Portfolio analytics and tearsheets");
});

test("api direct load keeps canonical metadata lowercase @smoke", async ({ request }) => {
  const response = await request.get("/api");
  const body = await response.text();
  const canonicalHref = extractCanonicalHref(body);

  expect(response.ok()).toBe(true);
  expect(canonicalHref).toBeTruthy();
  expect(new URL(canonicalHref).pathname).toBe("/api");
  expect(canonicalHref).not.toContain("/API");
});

test("release assets expose immutable and control cache rules @smoke", async ({ request }) => {
  const tradeResponse = await request.get("/trade");
  const tradeBody = await tradeResponse.text();
  const cssHref = extractStylesheetHref(tradeBody);
  const { bootLoaderHref, mainScriptHref } = extractMainScriptBootHrefs(tradeBody) || {};

  expect(cssHref).toBeTruthy();
  expect(mainScriptHref).toBeTruthy();
  expect(bootLoaderHref).toBeTruthy();

  const metadataScriptHref = extractReleaseMetadataScriptHref(tradeBody);
  expect(metadataScriptHref).toBeTruthy();

  const cssResponse = await request.get(cssHref);
  const mainScriptResponse = await request.get(mainScriptHref);
  const bootLoaderResponse = await request.get(bootLoaderHref);
  const metadataScriptResponse = await request.get(metadataScriptHref);
  const siteMetadataResponse = await request.get("/site-metadata.json");
  const serviceWorkerResponse = await request.get("/sw.js");

  expect(cssResponse.headers()["cache-control"]).toBe(IMMUTABLE_CACHE_CONTROL);
  expect(mainScriptResponse.headers()["cache-control"]).toBe(IMMUTABLE_CACHE_CONTROL);
  expect(bootLoaderResponse.headers()["cache-control"]).toBe(IMMUTABLE_CACHE_CONTROL);
  expect(metadataScriptResponse.headers()["cache-control"]).toBe(IMMUTABLE_CACHE_CONTROL);
  expect(siteMetadataResponse.headers()["cache-control"]).toBe(CONTROL_CACHE_CONTROL);
  expect(serviceWorkerResponse.headers()["cache-control"]).toBe(CONTROL_CACHE_CONTROL);
});

const MAIN_SCRIPT_URL_PATTERN = /\/js\/main\.[^/]+\.js$/;

async function isolateReleaseBootFromExternalServices(page, baseURL) {
  const releaseOrigin = new URL(baseURL).origin;
  await page.routeWebSocket(/.*/, (ws) => ws.close());
  await page.route(
    (url) => url.origin !== releaseOrigin && !isHyperEvmRpcUrl(url),
    (route) => route.abort()
  );
}

async function recordShellPaintBeforeMainScript(page) {
  await page.addInitScript(() => {
    const timing = { shellPaintsBeforeMainInserted: null, shellPaints: 0 };
    window.__releaseBootTiming = timing;
    new PerformanceObserver((list) => {
      for (const entry of list.getEntries()) {
        if (entry.element?.closest?.("[data-hyperopen-route-shell]")) {
          timing.shellPaints += 1;
        }
      }
    }).observe({ type: "largest-contentful-paint", buffered: true });
    new MutationObserver((records) => {
      for (const record of records) {
        for (const node of record.addedNodes) {
          if (
            node.tagName === "SCRIPT" &&
            /\/js\/main\.[^/]+\.js$/.test(node.src || "") &&
            timing.shellPaintsBeforeMainInserted === null
          ) {
            timing.shellPaintsBeforeMainInserted = timing.shellPaints;
          }
        }
      }
    }).observe(document, { childList: true, subtree: true });
  });
}

async function expectTradeViewBooted(page) {
  await expect(page.locator('[data-parity-id="trade-root"]')).toBeAttached({ timeout: 30_000 });
  await expect(page.locator("[data-hyperopen-route-shell]")).toHaveCount(0);
}

test("release trade route paints the route shell before main.js runs @smoke", async ({
  page,
  baseURL,
}) => {
  await isolateReleaseBootFromExternalServices(page, baseURL);
  await recordShellPaintBeforeMainScript(page);
  const mainScriptRequests = [];
  page.on("request", (request) => {
    if (MAIN_SCRIPT_URL_PATTERN.test(new URL(request.url()).pathname)) {
      mainScriptRequests.push(request.url());
    }
  });

  await page.goto("/trade");
  await expectTradeViewBooted(page);

  const timing = await page.evaluate(() => window.__releaseBootTiming);
  expect(timing.shellPaintsBeforeMainInserted).toBeGreaterThanOrEqual(1);
  expect(mainScriptRequests).toHaveLength(1);
});

test("release trade route still boots when the document starts hidden @smoke", async ({
  page,
  baseURL,
}) => {
  await isolateReleaseBootFromExternalServices(page, baseURL);
  await page.addInitScript(() => {
    Object.defineProperty(Document.prototype, "hidden", { configurable: true, get: () => true });
    Object.defineProperty(Document.prototype, "visibilityState", {
      configurable: true,
      get: () => "hidden",
    });
  });

  await page.goto("/trade");
  await expectTradeViewBooted(page);
});

test("release trade route still boots when no paint is ever reported to the boot loader @smoke", async ({
  page,
  baseURL,
}) => {
  await isolateReleaseBootFromExternalServices(page, baseURL);
  await page.addInitScript(() => {
    const observe = PerformanceObserver.prototype.observe;
    window.__bootPaintSignalSilenced = false;
    PerformanceObserver.prototype.observe = function (options) {
      if (document.currentScript?.src?.includes("/js/boot.")) {
        window.__bootPaintSignalSilenced = true;
        return undefined;
      }
      return observe.call(this, options);
    };
  });

  await page.goto("/trade");
  await expectTradeViewBooted(page);
  expect(await page.evaluate(() => window.__bootPaintSignalSilenced)).toBe(true);
});
