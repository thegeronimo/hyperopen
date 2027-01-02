export const MAIN_SCRIPT_SRC_ATTRIBUTE = "data-hyperopen-main-src";
export const MAIN_SCRIPT_FALLBACK_DELAY_MS = 500;
export const PREFETCH_SRC_ATTRIBUTE = "data-hyperopen-prefetch-src";
export const PREFETCH_IDLE_TIMEOUT_MS = 2000;
export const MAIN_SCRIPT_BOOT_LOADER_FILE_NAME = "boot.js";

export const MAIN_SCRIPT_BOOT_LOADER_SOURCE = [
  "(function () {",
  "  \"use strict\";",
  "  var bootScript = document.currentScript;",
  `  var mainSrc = bootScript ? bootScript.getAttribute("${MAIN_SCRIPT_SRC_ATTRIBUTE}") : null;`,
  "  if (!mainSrc) {",
  "    return;",
  "  }",
  "",
  `  var prefetchSrc = bootScript.getAttribute("${PREFETCH_SRC_ATTRIBUTE}");`,
  "  var started = false;",
  "  var paintObserver = null;",
  "",
  "  function prefetchModules() {",
  "    prefetchSrc.split(/\\s+/).forEach(function (src) {",
  "      if (!src) {",
  "        return;",
  "      }",
  "      fetch(src, { priority: \"low\" })",
  "        .then(function (response) {",
  "          return response.blob();",
  "        })",
  "        .catch(function () {});",
  "    });",
  "  }",
  "",
  "  function prefetchModulesWhenIdle() {",
  `    requestIdleCallback(prefetchModules, { timeout: ${PREFETCH_IDLE_TIMEOUT_MS} });`,
  "  }",
  "",
  "  function warmLocaleData() {",
  "    try {",
  "      Intl.NumberFormat.supportedLocalesOf([navigator.language || \"en-US\"]);",
  "    } catch (error) {",
  "      return;",
  "    }",
  "  }",
  "",
  "  function loadMain() {",
  "    if (started) {",
  "      return;",
  "    }",
  "    started = true;",
  "    if (paintObserver) {",
  "      paintObserver.disconnect();",
  "    }",
  "    warmLocaleData();",
  "    var script = null;",
  "    mainSrc.split(/\\s+/).forEach(function (src) {",
  "      if (!src) {",
  "        return;",
  "      }",
  "      script = document.createElement(\"script\");",
  "      script.src = src;",
  "      script.async = false;",
  "      document.body.appendChild(script);",
  "    });",
  "    if (script && prefetchSrc && typeof fetch === \"function\" && typeof requestIdleCallback === \"function\") {",
  "      script.onload = prefetchModulesWhenIdle;",
  "    }",
  "  }",
  "",
  "  function loadMainInNextTask() {",
  "    if (typeof MessageChannel === \"function\") {",
  "      var channel = new MessageChannel();",
  "      channel.port1.onmessage = loadMain;",
  "      channel.port2.postMessage(null);",
  "      return;",
  "    }",
  "    setTimeout(loadMain, 0);",
  "  }",
  "",
  "  function supportedPaintEntryType() {",
  "    var entryTypes = typeof PerformanceObserver === \"function\" ? PerformanceObserver.supportedEntryTypes : null;",
  "    if (!entryTypes) {",
  "      return null;",
  "    }",
  "    if (entryTypes.indexOf(\"largest-contentful-paint\") !== -1) {",
  "      return \"largest-contentful-paint\";",
  "    }",
  "    return entryTypes.indexOf(\"paint\") !== -1 ? \"paint\" : null;",
  "  }",
  "",
  "  function loadMainAfterFirstPaint() {",
  "    var entryType = supportedPaintEntryType();",
  "    if (entryType) {",
  "      try {",
  "        paintObserver = new PerformanceObserver(loadMainInNextTask);",
  "        paintObserver.observe({ type: entryType, buffered: true });",
  "        return;",
  "      } catch (error) {",
  "        paintObserver = null;",
  "      }",
  "    }",
  "    requestAnimationFrame(loadMainInNextTask);",
  "  }",
  "",
  "  if (document.hidden || typeof requestAnimationFrame !== \"function\") {",
  "    loadMain();",
  "    return;",
  "  }",
  "",
  "  document.addEventListener(\"visibilitychange\", function () {",
  "    if (document.hidden) {",
  "      loadMain();",
  "    }",
  "  });",
  `  setTimeout(loadMain, ${MAIN_SCRIPT_FALLBACK_DELAY_MS});`,
  "  loadMainAfterFirstPaint();",
  "})();",
  "",
].join("\n");

function escapeHtmlAttribute(value) {
  return String(value)
    .replace(/&/g, "&amp;")
    .replace(/"/g, "&quot;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

export function buildMainScriptBootTag({
  bootLoaderHref,
  mainScriptHref,
  dependencyScriptHrefs = [],
  prefetchHrefs = [],
}) {
  const scriptHrefs = [...dependencyScriptHrefs, mainScriptHref].join(" ");
  const prefetchAttribute = prefetchHrefs.length
    ? ` ${PREFETCH_SRC_ATTRIBUTE}="${escapeHtmlAttribute(prefetchHrefs.join(" "))}"`
    : "";
  return `<script defer src="${escapeHtmlAttribute(bootLoaderHref)}" ${MAIN_SCRIPT_SRC_ATTRIBUTE}="${escapeHtmlAttribute(scriptHrefs)}"${prefetchAttribute}></script>`;
}

const MAIN_SCRIPT_BOOT_TAG_PATTERN = new RegExp(
  String.raw`<script\b(?=[^>]*\s${MAIN_SCRIPT_SRC_ATTRIBUTE}=["']([^"']+)["'])(?=[^>]*\ssrc=["']([^"']+)["'])[^>]*>`,
  "i"
);

export function extractMainScriptBootHrefs(documentHtml) {
  const match = String(documentHtml || "").match(MAIN_SCRIPT_BOOT_TAG_PATTERN);
  if (!match) {
    return null;
  }

  const scriptHrefs = match[1].split(/\s+/).filter(Boolean);
  return {
    mainScriptHref: scriptHrefs[scriptHrefs.length - 1],
    scriptHrefs,
    bootLoaderHref: match[2],
  };
}
