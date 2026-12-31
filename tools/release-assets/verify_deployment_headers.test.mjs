import assert from "node:assert/strict";
import http from "node:http";
import test from "node:test";

import {
  CONTROL_CACHE_CONTROL,
  IMMUTABLE_CACHE_CONTROL,
  expectedDocumentHeaders,
} from "./security_headers.mjs";
import { verifyDeploymentHeaders } from "./verify_deployment_headers.mjs";
import { buildMainScriptBootTag } from "./main_script_boot_loader.mjs";

const RELEASE_METADATA_SCRIPT_HREF = "/js/release-route-metadata.METAHASH.js";

const RELEASE_TRADE_SCRIPTS = [
  `<script defer src="${RELEASE_METADATA_SCRIPT_HREF}"></script>`,
  buildMainScriptBootTag({
    bootLoaderHref: "/js/boot.BOOTHASH.js",
    mainScriptHref: "/js/main.HASH.js",
  }),
].join("\n");

function createServer(headersByPath = {}, { tradeScripts = RELEASE_TRADE_SCRIPTS } = {}) {
  const documentHeaders = expectedDocumentHeaders();
  const tradeHtml = `<!DOCTYPE html>
<html>
  <head>
    <title>Trade</title>
    <meta name="description" content="Trade route" />
    <link rel="stylesheet" href="/css/main.ABC123.css" />
    <link rel="preload" as="script" href="/js/main.HASH.js" data-hyperopen-perf="main-preload" />
  </head>
  <body>
    <div id="app"></div>
    ${tradeScripts}
  </body>
</html>`;

  return http.createServer((request, response) => {
    const headers = headersByPath[request.url] || {};

    if (request.url === "/trade") {
      response.writeHead(200, {
        "content-type": "text/html; charset=utf-8",
        ...documentHeaders,
        ...headers,
      });
      response.end(tradeHtml);
      return;
    }

    if (request.url === "/css/main.ABC123.css") {
      response.writeHead(200, {
        "content-type": "text/css; charset=utf-8",
        "cache-control": IMMUTABLE_CACHE_CONTROL,
        ...headers,
      });
      response.end("body{}");
      return;
    }

    if (
      request.url === "/js/main.HASH.js" ||
      request.url === "/js/boot_lib.LIBHASH.js" ||
      request.url === "/js/boot.BOOTHASH.js" ||
      request.url === RELEASE_METADATA_SCRIPT_HREF
    ) {
      response.writeHead(200, {
        "content-type": "text/javascript; charset=utf-8",
        "cache-control": IMMUTABLE_CACHE_CONTROL,
        ...headers,
      });
      response.end("console.log('main');");
      return;
    }

    if (
      request.url === "/site-metadata.json" ||
      request.url === "/sw.js"
    ) {
      response.writeHead(200, {
        "content-type": "application/json; charset=utf-8",
        "cache-control": CONTROL_CACHE_CONTROL,
        ...headers,
      });
      response.end("{}");
      return;
    }

    response.writeHead(404, { "content-type": "text/plain; charset=utf-8" });
    response.end("missing");
  });
}

test("verifyDeploymentHeaders succeeds when document and asset headers match the contract", async () => {
  const server = createServer();
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  const origin = `http://127.0.0.1:${address.port}`;

  try {
    const summary = await verifyDeploymentHeaders({ origin });

    assert.equal(summary.origin, origin);
    assert.equal(summary.documentPath, "/trade");
    assert.deepEqual(summary.verifiedPaths, [
      "/css/main.ABC123.css",
      "/js/main.HASH.js",
      "/js/boot.BOOTHASH.js",
      RELEASE_METADATA_SCRIPT_HREF,
      "/site-metadata.json",
      "/sw.js",
    ]);
  } finally {
    await new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve())));
  }
});

test("verifyDeploymentHeaders fails closed when the document CSP drifts", async () => {
  const server = createServer({
    "/trade": { "content-security-policy": "default-src 'self';" },
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  const origin = `http://127.0.0.1:${address.port}`;

  try {
    await assert.rejects(
      verifyDeploymentHeaders({ origin }),
      /expected content-security-policy/i
    );
  } finally {
    await new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve())));
  }
});

async function withServer(server, run) {
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  try {
    await run(`http://127.0.0.1:${address.port}`);
  } finally {
    await new Promise((resolve, reject) => server.close((error) => (error ? reject(error) : resolve())));
  }
}

test("verifyDeploymentHeaders fails closed when main.js is a parser-inserted script instead of boot-loaded", async () => {
  const server = createServer({}, {
    tradeScripts: [
      `<script defer src="${RELEASE_METADATA_SCRIPT_HREF}"></script>`,
      `<script defer src="/js/main.HASH.js"></script>`,
    ].join("\n"),
  });

  await withServer(server, async (origin) => {
    await assert.rejects(
      verifyDeploymentHeaders({ origin }),
      /main script boot loader tag/i
    );
  });
});

test("verifyDeploymentHeaders fails closed when the boot loader is not immutable", async () => {
  const server = createServer({
    "/js/boot.BOOTHASH.js": { "cache-control": CONTROL_CACHE_CONTROL },
  });

  await withServer(server, async (origin) => {
    await assert.rejects(
      verifyDeploymentHeaders({ origin }),
      /\/js\/boot\.BOOTHASH\.js expected cache-control/
    );
  });
});

test("verifyDeploymentHeaders fails closed when the release metadata script can go stale", async () => {
  await withServer(
    createServer({
      [RELEASE_METADATA_SCRIPT_HREF]: { "cache-control": "public, max-age=14400, must-revalidate" },
    }),
    async (origin) => {
      await assert.rejects(
        verifyDeploymentHeaders({ origin }),
        /release-route-metadata\.METAHASH\.js expected cache-control/
      );
    }
  );

  const unfingerprinted = RELEASE_TRADE_SCRIPTS.replace(
    RELEASE_METADATA_SCRIPT_HREF,
    "/js/release-route-metadata.js"
  );
  await withServer(createServer({}, { tradeScripts: unfingerprinted }), async (origin) => {
    await assert.rejects(verifyDeploymentHeaders({ origin }), /release metadata script/i);
  });
});

test("verifyDeploymentHeaders checks every module of the boot chain", async () => {
  const chainScripts = [
    `<script defer src="${RELEASE_METADATA_SCRIPT_HREF}"></script>`,
    buildMainScriptBootTag({
      bootLoaderHref: "/js/boot.BOOTHASH.js",
      mainScriptHref: "/js/main.HASH.js",
      dependencyScriptHrefs: ["/js/boot_lib.LIBHASH.js"],
    }),
  ].join("\n");

  await withServer(createServer({}, { tradeScripts: chainScripts }), async (origin) => {
    const summary = await verifyDeploymentHeaders({ origin });
    assert.deepEqual(summary.verifiedPaths.slice(0, 4), [
      "/css/main.ABC123.css",
      "/js/boot_lib.LIBHASH.js",
      "/js/main.HASH.js",
      "/js/boot.BOOTHASH.js",
    ]);
  });

  await withServer(
    createServer(
      { "/js/boot_lib.LIBHASH.js": { "cache-control": CONTROL_CACHE_CONTROL } },
      { tradeScripts: chainScripts }
    ),
    async (origin) => {
      await assert.rejects(
        verifyDeploymentHeaders({ origin }),
        /\/js\/boot_lib\.LIBHASH\.js expected cache-control/
      );
    }
  );
});
