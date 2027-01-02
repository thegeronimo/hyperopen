import assert from "node:assert/strict";
import test from "node:test";
import vm from "node:vm";

import {
  MAIN_SCRIPT_BOOT_LOADER_SOURCE,
  MAIN_SCRIPT_FALLBACK_DELAY_MS,
  MAIN_SCRIPT_SRC_ATTRIBUTE,
  PREFETCH_IDLE_TIMEOUT_MS,
  PREFETCH_SRC_ATTRIBUTE,
  buildMainScriptBootTag,
  extractMainScriptBootHrefs,
} from "./main_script_boot_loader.mjs";
import { rewriteAppIndexHtml } from "./generate_release_artifacts.mjs";

const MAIN_SRC = "/js/main.0123456789ABCDEF.js";

function createPerformanceObserverStub({ supportedEntryTypes, observeThrows = false }) {
  const observers = [];
  class FakePerformanceObserver {
    constructor(callback) {
      this.callback = callback;
      this.observed = null;
      this.disconnected = false;
      observers.push(this);
    }

    observe(options) {
      if (observeThrows) {
        throw new Error("unsupported");
      }
      this.observed = options;
    }

    disconnect() {
      this.disconnected = true;
    }
  }
  FakePerformanceObserver.supportedEntryTypes = supportedEntryTypes;

  return {
    PerformanceObserver: FakePerformanceObserver,
    observers,
    emit: () => observers.forEach((observer) => observer.callback({ getEntries: () => [{}] })),
  };
}

function createBrowserStub({
  hidden = false,
  mainSrc = MAIN_SRC,
  prefetchSrc = null,
  withAnimationFrame = true,
  withMessageChannel = true,
  performanceObserver = null,
  globals = {},
} = {}) {
  const appended = [];
  const animationFrameCallbacks = [];
  const timers = [];
  const pendingMessages = [];
  const listeners = {};
  const bootAttributes = {
    [MAIN_SCRIPT_SRC_ATTRIBUTE]: mainSrc,
    [PREFETCH_SRC_ATTRIBUTE]: prefetchSrc,
  };
  const document = {
    hidden,
    currentScript: {
      getAttribute: (name) => bootAttributes[name] ?? null,
    },
    body: { appendChild: (node) => appended.push(node) },
    createElement: (tagName) => ({ tagName }),
    addEventListener: (type, listener) => {
      listeners[type] = [...(listeners[type] || []), listener];
    },
  };
  class FakeMessageChannel {
    constructor() {
      const port1 = { onmessage: null };
      this.port1 = port1;
      this.port2 = { postMessage: () => pendingMessages.push(() => port1.onmessage?.({})) };
    }
  }
  const context = {
    document,
    setTimeout: (callback, delay) => timers.push({ callback, delay }),
    ...globals,
  };
  if (withAnimationFrame) {
    context.requestAnimationFrame = (callback) => animationFrameCallbacks.push(callback);
  }
  if (withMessageChannel) {
    context.MessageChannel = FakeMessageChannel;
  }
  if (performanceObserver) {
    context.PerformanceObserver = performanceObserver.PerformanceObserver;
  }

  return {
    appended,
    animationFrameCallbacks,
    timers,
    run: () => vm.runInNewContext(MAIN_SCRIPT_BOOT_LOADER_SOURCE, context),
    fireAnimationFrame: () => animationFrameCallbacks.splice(0).forEach((callback) => callback(0)),
    flushMessages: () => pendingMessages.splice(0).forEach((deliver) => deliver()),
    fireTimers: (delay) =>
      timers
        .filter((timer) => timer.delay === delay)
        .forEach((timer) => timer.callback()),
    hide: () => {
      document.hidden = true;
      (listeners.visibilitychange || []).forEach((listener) => listener());
    },
  };
}

const ORDERS_SRC = "/js/account_orders.1111.js";
const POSITIONS_SRC = "/js/account_positions_outcomes.2222.js";

function createFetchStub({ rejects = false } = {}) {
  const requests = [];
  const readBodies = [];
  return {
    requests,
    readBodies,
    fetch: (src, options) => {
      requests.push([src, { ...options }]);
      if (rejects) {
        return Promise.reject(new TypeError("offline"));
      }
      return Promise.resolve({
        blob: () => {
          readBodies.push(src);
          return Promise.resolve({});
        },
      });
    },
  };
}

function createIdleStub() {
  const requests = [];
  return {
    requests,
    requestIdleCallback: (callback, options) =>
      requests.push({ callback, options: { ...options } }),
    fire: () => requests.splice(0).forEach(({ callback }) => callback({})),
  };
}

function runUntilMainInserted(browser) {
  browser.run();
  browser.fireAnimationFrame();
  browser.flushMessages();
}

function assertLoadedMainOnce(appended) {
  assert.equal(appended.length, 1);
  assert.equal(appended[0].tagName, "script");
  assert.equal(appended[0].src, MAIN_SRC);
  assert.equal(appended[0].async, false);
}

test("boot loader waits for a painted frame before inserting main", () => {
  const browser = createBrowserStub();
  browser.run();

  assert.equal(browser.appended.length, 0);
  assert.equal(browser.animationFrameCallbacks.length, 1);

  browser.fireAnimationFrame();
  assert.equal(browser.appended.length, 0);

  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);

  browser.fireTimers(MAIN_SCRIPT_FALLBACK_DELAY_MS);
  browser.hide();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader initializes locale data before inserting main, so main's evaluation does not pay for it", () => {
  const events = [];
  const browser = createBrowserStub({
    globals: {
      navigator: { language: "de-DE" },
      Intl: {
        NumberFormat: {
          supportedLocalesOf: (locales) => {
            events.push(["warm", [...locales], browser.appended.length]);
            return locales;
          },
        },
      },
    },
  });
  browser.run();
  assert.deepEqual(events, []);

  browser.fireAnimationFrame();
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
  assert.deepEqual(events, [["warm", ["de-DE"], 0]]);
});

test("boot loader still inserts main when locale data cannot be initialized", () => {
  const browser = createBrowserStub({
    globals: {
      Intl: {
        NumberFormat: {
          supportedLocalesOf: () => {
            throw new RangeError("no locale data");
          },
        },
      },
    },
  });
  browser.run();
  browser.fireAnimationFrame();
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader waits for the first largest-contentful-paint entry when supported", () => {
  const performanceObserver = createPerformanceObserverStub({
    supportedEntryTypes: ["paint", "largest-contentful-paint"],
  });
  const browser = createBrowserStub({ performanceObserver });
  browser.run();

  assert.equal(browser.animationFrameCallbacks.length, 0);
  assert.equal(performanceObserver.observers.length, 1);
  assert.deepEqual(
    { ...performanceObserver.observers[0].observed },
    { type: "largest-contentful-paint", buffered: true }
  );

  browser.fireAnimationFrame();
  browser.flushMessages();
  assert.equal(browser.appended.length, 0);

  performanceObserver.emit();
  assert.equal(browser.appended.length, 0);
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
  assert.equal(performanceObserver.observers[0].disconnected, true);

  performanceObserver.emit();
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader waits for paint timing entries when largest-contentful-paint is unsupported", () => {
  const performanceObserver = createPerformanceObserverStub({ supportedEntryTypes: ["paint"] });
  const browser = createBrowserStub({ performanceObserver });
  browser.run();

  assert.deepEqual(
    { ...performanceObserver.observers[0].observed },
    { type: "paint", buffered: true }
  );
  performanceObserver.emit();
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader falls back to animation frames when paint observation fails", () => {
  const performanceObserver = createPerformanceObserverStub({
    supportedEntryTypes: ["largest-contentful-paint"],
    observeThrows: true,
  });
  const browser = createBrowserStub({ performanceObserver });
  browser.run();

  assert.equal(browser.animationFrameCallbacks.length, 1);
  browser.fireAnimationFrame();
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader falls back to animation frames without paint entry support", () => {
  const performanceObserver = createPerformanceObserverStub({ supportedEntryTypes: ["resource"] });
  const browser = createBrowserStub({ performanceObserver });
  browser.run();

  assert.equal(performanceObserver.observers.length, 0);
  assert.equal(browser.animationFrameCallbacks.length, 1);
});

test("boot loader times out a paint observer that never reports", () => {
  const performanceObserver = createPerformanceObserverStub({
    supportedEntryTypes: ["largest-contentful-paint"],
  });
  const browser = createBrowserStub({ performanceObserver });
  browser.run();

  browser.fireTimers(MAIN_SCRIPT_FALLBACK_DELAY_MS);
  assertLoadedMainOnce(browser.appended);
  assert.equal(performanceObserver.observers[0].disconnected, true);
});

test("boot loader inserts main immediately when the document is hidden", () => {
  const browser = createBrowserStub({ hidden: true });
  browser.run();

  assertLoadedMainOnce(browser.appended);
  assert.equal(browser.animationFrameCallbacks.length, 0);
});

test("boot loader falls back to a timer when animation frames never fire", () => {
  const browser = createBrowserStub();
  browser.run();

  assert.equal(browser.appended.length, 0);
  browser.fireTimers(MAIN_SCRIPT_FALLBACK_DELAY_MS);
  assertLoadedMainOnce(browser.appended);

  browser.fireAnimationFrame();
  browser.flushMessages();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader inserts main when the page is hidden before the first frame", () => {
  const browser = createBrowserStub();
  browser.run();

  browser.hide();
  assertLoadedMainOnce(browser.appended);
});

test("boot loader inserts main immediately without requestAnimationFrame", () => {
  const browser = createBrowserStub({ withAnimationFrame: false });
  browser.run();

  assertLoadedMainOnce(browser.appended);
});

test("boot loader uses a zero-delay timer after the frame without MessageChannel", () => {
  const browser = createBrowserStub({ withMessageChannel: false });
  browser.run();

  browser.fireAnimationFrame();
  assert.equal(browser.appended.length, 0);
  browser.fireTimers(0);
  assertLoadedMainOnce(browser.appended);
});

test("boot loader does nothing without a main script source", () => {
  const browser = createBrowserStub({ mainSrc: null });
  browser.run();

  assert.equal(browser.appended.length, 0);
  assert.equal(browser.animationFrameCallbacks.length, 0);
  assert.equal(browser.timers.length, 0);
});

test("boot tag round-trips through extractMainScriptBootHrefs", () => {
  const tag = buildMainScriptBootTag({
    bootLoaderHref: "/js/boot.AAAA.js",
    mainScriptHref: MAIN_SRC,
  });

  assert.equal(
    tag,
    `<script defer src="/js/boot.AAAA.js" ${MAIN_SCRIPT_SRC_ATTRIBUTE}="${MAIN_SRC}"></script>`
  );
  assert.deepEqual(extractMainScriptBootHrefs(`<body>${tag}</body>`), {
    bootLoaderHref: "/js/boot.AAAA.js",
    mainScriptHref: MAIN_SRC,
    scriptHrefs: [MAIN_SRC],
  });
  assert.equal(extractMainScriptBootHrefs(`<script defer src="${MAIN_SRC}"></script>`), null);
});

test("boot tag lists main's dependency modules first and round-trips them", () => {
  const tag = buildMainScriptBootTag({
    bootLoaderHref: "/js/boot.AAAA.js",
    mainScriptHref: MAIN_SRC,
    dependencyScriptHrefs: ["/js/boot_lib.1.js", "/js/boot_domain.2.js"],
  });

  assert.deepEqual(extractMainScriptBootHrefs(tag), {
    bootLoaderHref: "/js/boot.AAAA.js",
    mainScriptHref: MAIN_SRC,
    scriptHrefs: ["/js/boot_lib.1.js", "/js/boot_domain.2.js", MAIN_SRC],
  });
});

test("boot loader inserts every module of the boot chain in order, once", () => {
  const browser = createBrowserStub({ mainSrc: `/js/boot_lib.1.js  /js/boot_domain.2.js ${MAIN_SRC}` });
  browser.run();
  browser.fireAnimationFrame();
  browser.flushMessages();
  browser.fireTimers(MAIN_SCRIPT_FALLBACK_DELAY_MS);

  assert.deepEqual(
    browser.appended.map((script) => [script.src, script.async]),
    [
      ["/js/boot_lib.1.js", false],
      ["/js/boot_domain.2.js", false],
      [MAIN_SRC, false],
    ]
  );
});

test("boot loader prefetches with ordinary low-priority requests once main has run and the page is idle", async () => {
  const network = createFetchStub();
  const idle = createIdleStub();
  const browser = createBrowserStub({
    mainSrc: `/js/boot_lib.1.js ${MAIN_SRC}`,
    prefetchSrc: `${ORDERS_SRC}  ${POSITIONS_SRC}`,
    globals: { fetch: network.fetch, requestIdleCallback: idle.requestIdleCallback },
  });
  runUntilMainInserted(browser);

  const [dependencyScript, mainScript] = browser.appended;
  assert.equal(dependencyScript.onload, undefined);
  assert.equal(idle.requests.length, 0);

  mainScript.onload();
  assert.deepEqual(network.requests, []);
  assert.deepEqual(
    idle.requests.map(({ options }) => options),
    [{ timeout: PREFETCH_IDLE_TIMEOUT_MS }]
  );

  idle.fire();
  assert.deepEqual(network.requests, [
    [ORDERS_SRC, { priority: "low" }],
    [POSITIONS_SRC, { priority: "low" }],
  ]);

  await new Promise(setImmediate);
  assert.deepEqual(network.readBodies, [ORDERS_SRC, POSITIONS_SRC]);
  assert.equal(browser.appended.length, 2);
});

test("a failed prefetch stays silent", async () => {
  const network = createFetchStub({ rejects: true });
  const idle = createIdleStub();
  const unhandled = [];
  const onUnhandled = (reason) => unhandled.push(reason);
  process.on("unhandledRejection", onUnhandled);
  try {
    const browser = createBrowserStub({
      prefetchSrc: `${ORDERS_SRC} ${POSITIONS_SRC}`,
      globals: { fetch: network.fetch, requestIdleCallback: idle.requestIdleCallback },
    });
    runUntilMainInserted(browser);
    browser.appended[0].onload();
    idle.fire();
    await new Promise(setImmediate);
  } finally {
    process.off("unhandledRejection", onUnhandled);
  }

  assert.equal(network.requests.length, 2);
  assert.deepEqual(unhandled, []);
});

test("boot loader prefetches nothing without a list, without fetch, or without requestIdleCallback", () => {
  const network = createFetchStub();
  const idle = createIdleStub();
  const { fetch } = network;
  const { requestIdleCallback } = idle;

  for (const options of [
    { globals: { requestIdleCallback, fetch } },
    { globals: { requestIdleCallback }, prefetchSrc: ORDERS_SRC },
    { globals: { fetch }, prefetchSrc: ORDERS_SRC },
  ]) {
    const browser = createBrowserStub(options);
    runUntilMainInserted(browser);
    browser.appended[0].onload?.();
    idle.fire();
    browser.timers.forEach(({ callback }) => callback());
    assertLoadedMainOnce(browser.appended);
  }

  assert.deepEqual(network.requests, []);
});

test("boot tag carries the prefetch list without changing the boot hrefs", () => {
  const tag = buildMainScriptBootTag({
    bootLoaderHref: "/js/boot.AAAA.js",
    mainScriptHref: MAIN_SRC,
    prefetchHrefs: [ORDERS_SRC, POSITIONS_SRC],
  });

  assert.equal(
    tag,
    `<script defer src="/js/boot.AAAA.js" ${MAIN_SCRIPT_SRC_ATTRIBUTE}="${MAIN_SRC}" ${PREFETCH_SRC_ATTRIBUTE}="${ORDERS_SRC} ${POSITIONS_SRC}"></script>`
  );
  assert.deepEqual(extractMainScriptBootHrefs(tag), {
    bootLoaderHref: "/js/boot.AAAA.js",
    mainScriptHref: MAIN_SRC,
    scriptHrefs: [MAIN_SRC],
  });
});

test("boot tag escapes attribute values", () => {
  assert.match(
    buildMainScriptBootTag({ bootLoaderHref: '/js/"boot".js', mainScriptHref: "/js/<main>&.js" }),
    /src="\/js\/&quot;boot&quot;\.js" data-hyperopen-main-src="\/js\/&lt;main&gt;&amp;\.js"/
  );
});

test("rewriteAppIndexHtml requires both the boot loader and main script hrefs", () => {
  assert.throws(
    () => rewriteAppIndexHtml("<html></html>", { mainScriptHref: MAIN_SRC }),
    /boot loader script href and a main script href/
  );
});
