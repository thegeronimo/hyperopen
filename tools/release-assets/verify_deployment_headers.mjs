import { extractReleaseMetadataScriptHref } from "./site_metadata.mjs";
import {
  CONTROL_CACHE_CONTROL,
  IMMUTABLE_CACHE_CONTROL,
  THEME_PRELOAD_INLINE_SOURCE,
  expectedDocumentHeaders,
} from "./security_headers.mjs";
import { extractMainScriptBootHrefs } from "./main_script_boot_loader.mjs";
import { fileURLToPath } from "node:url";

const DEFAULT_DOCUMENT_PATH = "/trade";

function resolveOrigin(argvValue = process.argv[2], envValue = process.env.HYPEROPEN_VERIFY_ORIGIN) {
  const rawValue = typeof argvValue === "string" && argvValue.trim()
    ? argvValue.trim()
    : (typeof envValue === "string" ? envValue.trim() : "");

  if (!rawValue) {
    throw new Error(
      "Provide the deployment origin as the first argument or via HYPEROPEN_VERIFY_ORIGIN."
    );
  }

  return new URL(rawValue).origin;
}

function assertHeaderEquals(response, headerName, expectedValue, label) {
  const actualValue = response.headers.get(headerName);

  if (actualValue !== expectedValue) {
    throw new Error(
      `${label} expected ${headerName}: ${expectedValue} but received ${actualValue ?? "<missing>"}`
    );
  }
}

function extractRequiredMatch(text, pattern, label) {
  const match = text.match(pattern);
  if (!match?.[1]) {
    throw new Error(`Could not find ${label} in deployment HTML.`);
  }

  return match[1];
}

async function requestOk(fetchFn, url) {
  const response = await fetchFn(url, { redirect: "follow" });
  if (!response.ok) {
    throw new Error(`Expected ${url} to return 2xx, received ${response.status}.`);
  }

  return response;
}

async function verifyDocument(fetchFn, origin, pathName) {
  const url = new URL(pathName, origin);
  const response = await requestOk(fetchFn, url);
  const html = await response.text();

  for (const [headerName, expectedValue] of Object.entries(expectedDocumentHeaders())) {
    assertHeaderEquals(response, headerName, expectedValue, url.pathname);
  }

  for (const inlineScriptMatch of html.matchAll(
    /<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi
  )) {
    if (inlineScriptMatch[1] !== THEME_PRELOAD_INLINE_SOURCE) {
      throw new Error(
        `${url.pathname} contains an inline <script> other than the CSP-hashed theme preload.`
      );
    }
  }

  const cssHref = extractRequiredMatch(
    html,
    /<link\b[^>]*rel=["']stylesheet["'][^>]*href=["']([^"']+)["'][^>]*>/i,
    "fingerprinted stylesheet href"
  );
  const bootHrefs = extractMainScriptBootHrefs(html);
  if (!bootHrefs) {
    throw new Error("Could not find the main script boot loader tag in deployment HTML.");
  }

  const releaseMetadataScriptHref = extractReleaseMetadataScriptHref(html);
  if (!releaseMetadataScriptHref) {
    throw new Error("Could not find the fingerprinted release metadata script in deployment HTML.");
  }

  return {
    cssHref,
    html,
    releaseMetadataScriptHref,
    bootLoaderHref: bootHrefs.bootLoaderHref,
    mainScriptHref: bootHrefs.mainScriptHref,
    bootScriptHrefs: bootHrefs.scriptHrefs,
    url: url.toString(),
  };
}

async function verifyAssetCache(fetchFn, origin, assetPath, expectedCacheControl) {
  const url = new URL(assetPath, origin);
  const response = await requestOk(fetchFn, url);
  assertHeaderEquals(response, "cache-control", expectedCacheControl, url.pathname);
  return url.pathname;
}

export async function verifyDeploymentHeaders({
  origin,
  fetchFn = fetch,
  logFn = () => {},
} = {}) {
  const normalizedOrigin = resolveOrigin(origin);
  const documentResult = await verifyDocument(fetchFn, normalizedOrigin, DEFAULT_DOCUMENT_PATH);

  const verifiedPaths = [];
  verifiedPaths.push(
    await verifyAssetCache(fetchFn, normalizedOrigin, documentResult.cssHref, IMMUTABLE_CACHE_CONTROL)
  );
  for (const scriptHref of documentResult.bootScriptHrefs) {
    verifiedPaths.push(
      await verifyAssetCache(fetchFn, normalizedOrigin, scriptHref, IMMUTABLE_CACHE_CONTROL)
    );
  }
  verifiedPaths.push(
    await verifyAssetCache(fetchFn, normalizedOrigin, documentResult.bootLoaderHref, IMMUTABLE_CACHE_CONTROL)
  );
  verifiedPaths.push(
    await verifyAssetCache(
      fetchFn,
      normalizedOrigin,
      documentResult.releaseMetadataScriptHref,
      IMMUTABLE_CACHE_CONTROL
    )
  );
  verifiedPaths.push(
    await verifyAssetCache(fetchFn, normalizedOrigin, "/site-metadata.json", CONTROL_CACHE_CONTROL)
  );
  verifiedPaths.push(
    await verifyAssetCache(fetchFn, normalizedOrigin, "/sw.js", CONTROL_CACHE_CONTROL)
  );

  const summary = {
    origin: normalizedOrigin,
    documentPath: DEFAULT_DOCUMENT_PATH,
    verifiedPaths,
  };

  logFn(
    `Verified deployment headers for ${normalizedOrigin}: ${[
      DEFAULT_DOCUMENT_PATH,
      ...verifiedPaths,
    ].join(", ")}`
  );

  return summary;
}

async function main() {
  const summary = await verifyDeploymentHeaders({
    origin: process.argv[2] || process.env.HYPEROPEN_VERIFY_ORIGIN,
    logFn: (message) => process.stdout.write(`${message}\n`),
  });

  process.stdout.write(`${JSON.stringify(summary, null, 2)}\n`);
}

const entryScriptPath = process.argv[1]
  ? process.argv[1]
  : null;
const currentFilePath = fileURLToPath(import.meta.url);

if (entryScriptPath && currentFilePath === entryScriptPath) {
  main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
  });
}
