import { deflateRawSync } from "node:zlib";
import { test, expect } from "../support/guarded_test.mjs";
import { dispatch, visitRoute } from "../support/hyperopen.mjs";

async function openBook(page) {
  let feed;
  const subscriptions = [];
  await page.routeWebSocket("wss://api.hyperliquid.xyz/**", socket => {
    socket.onMessage(message => {
      const { method, subscription } = JSON.parse(message);
      if (["l2", "l2Book"].includes(subscription?.type)) subscriptions.push({ method, subscription });
      if (method === "subscribe" && subscription.type === "l2" && subscription.c === "BTC") {
        feed = socket;
      }
    });
  });
  await page.route("https://api.hyperliquid.xyz/info", route => route.fulfill({ json: [] }));
  await visitRoute(page, "/trade");
  await expect.poll(() => Boolean(feed)).toBe(true);

  const time = Date.now();
  const levels = [[{ px: "50100", sz: "1" }], [{ px: "50102", sz: "2" }]];
  const bestBid = page.locator('[data-role="orderbook-bids-pane"] [data-role="orderbook-level-price-cell"]').first();
  const book = { coin: "BTC", time, levels };
  feed.send(JSON.stringify({ channel: "l2Book", data: book }));
  await expect(bestBid).toHaveText("50,100");
  feed.send(JSON.stringify({ channel: "l2", data: { s: book } }));
  return { feed, getFeed: () => feed, time, bestBid, subscriptions };
}

function sendCompressedDelta(feed, delta) {
  const compressed = deflateRawSync(JSON.stringify(delta)).toString("base64");
  feed.send(JSON.stringify({ channel: "l2", data: { c: compressed } }));
}

function sendBid(feed, time) {
  sendCompressedDelta(feed, { c: "BTC", t: time, r: [[0], []], l: [[{ p: "50101", s: "3" }], []] });
}

async function orderbookRowFlashes(page) {
  return page.evaluate(() => Object.fromEntries(["bid", "ask"].map(side => {
    const row = document.querySelector(`[data-role="orderbook-${side}s-pane"] [data-role="orderbook-level-row"]`);
    const style = getComputedStyle(row);
    return [side, {
      className: [...row.classList].find(name => name.startsWith("ob-flash-")),
      animationName: style.animationName,
      animationDuration: style.animationDuration
    }];
  })));
}

test("BTC book follows compressed updates while animation frames are paused @regression", async ({ page }) => {
  const { feed, time, bestBid } = await openBook(page);
  await page.evaluate(() => {
    const request = window.requestAnimationFrame;
    const held = [];
    window.requestAnimationFrame = callback => -held.push(callback);
    window.resumeMarketTestFrames = () => {
      window.requestAnimationFrame = request;
      held.forEach(callback => window.requestAnimationFrame(callback));
      delete window.resumeMarketTestFrames;
    };
  });
  try {
    sendBid(feed, time + 1);
    await expect.poll(() => page.evaluate(() => {
      const snapshot = window.HYPEROPEN_DEBUG.snapshot();
      return snapshot["app-state"].orderbooks?.BTC?.timestamp;
    })).toBe(time + 1);
  } finally {
    await page.evaluate(() => window.resumeMarketTestFrames());
  }
  await expect(bestBid).toHaveText("50,101");
});

test("BTC book resubscribes and accepts a fresh snapshot after a real socket reconnect @regression", async ({ page }) => {
  const { feed, getFeed, time, bestBid, subscriptions } = await openBook(page);
  const l2Subscribe = message => message.method === "subscribe" && message.subscription.type === "l2" && message.subscription.c === "BTC";
  const beforeReconnect = subscriptions.filter(l2Subscribe).length;
  expect(beforeReconnect).toBe(1);
  await feed.close({ code: 4000, reason: "test reconnect" });
  await expect.poll(() => subscriptions.filter(l2Subscribe).length).toBe(beforeReconnect + 1);
  await expect.poll(() => getFeed() !== feed).toBe(true);
  getFeed().send(JSON.stringify({ channel: "l2Book", data: {
    coin: "BTC", time: time + 1,
    levels: [[{ px: "50099", sz: "3" }], [{ px: "50102", sz: "2" }]]
  } }));
  await expect(bestBid).toHaveText("50,099");
});

test("real bid and ask changes flash for 120ms and honor reduced motion @regression", async ({ page }) => {
  await page.emulateMedia({ reducedMotion: "no-preference" });
  const { feed, time } = await openBook(page);
  const bookTimestamp = () => page.evaluate(() => window.HYPEROPEN_DEBUG.snapshot()["app-state"].orderbooks.BTC.timestamp);
  const update = (timestamp, bidSize, askSize) => sendCompressedDelta(feed, {
    c: "BTC", t: timestamp, r: [[], []],
    l: [[{ p: "50100", s: bidSize }], [{ p: "50102", s: askSize }]]
  });
  const flash = (bid, ask) => ({
    bid: { className: bid, animationName: `ob-level-flash-${bid.at(-1)}`, animationDuration: "0.12s" },
    ask: { className: ask, animationName: `ob-level-flash-${ask.at(-1)}`, animationDuration: "0.12s" }
  });

  update(time + 1, "3", "4");
  await expect.poll(bookTimestamp).toBe(time + 1);
  await expect.poll(() => orderbookRowFlashes(page)).toEqual(flash("ob-flash-bid-b", "ob-flash-ask-b"));
  update(time + 2, "5", "6");
  await expect.poll(bookTimestamp).toBe(time + 2);
  await expect.poll(() => orderbookRowFlashes(page)).toEqual(flash("ob-flash-bid-a", "ob-flash-ask-a"));

  await page.emulateMedia({ reducedMotion: "reduce" });
  update(time + 3, "7", "8");
  await expect.poll(bookTimestamp).toBe(time + 3);
  await expect.poll(() => orderbookRowFlashes(page)).toEqual({
    bid: { className: "ob-flash-bid-b", animationName: "none", animationDuration: "0s" },
    ask: { className: "ob-flash-ask-b", animationName: "none", animationDuration: "0s" }
  });
});

async function bookHealth(page) {
  return page.evaluate(() => {
    const { health } = window.HYPEROPEN_DEBUG.snapshot()["app-state"].websocket;
    const book = Object.values(health.streams).find(s => s.topic === "l2Book" && s.descriptor.coin === "BTC");
    return { book: book?.status, age: book?.["age-ms"], market: health.groups.market_data["worst-status"] };
  });
}

async function btcL2Metrics(page) {
  return page.evaluate(() => {
    const streams = Object.values(window.HYPEROPEN_DEBUG.snapshot()["app-state"].websocket.health.streams);
    const stream = topic => streams.find(item => item.topic === topic && (item.descriptor.c === "BTC" || item.descriptor.coin === "BTC"));
    const book = stream("l2Book");
    return { bookAge: book?.["age-ms"], bookLastPayloadAtMs: book?.["last-payload-at-ms"], rawCount: stream("l2")?.["message-count"] };
  });
}

test("only applied fast updates keep a quiet BTC snapshot stream fresh @regression", async ({ page }) => {
  const { feed, time, bestBid } = await openBook(page);
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "live" });
  await page.clock.setFixedTime(time + 8000);
  sendBid(feed, time + 8000);
  await expect(bestBid).toHaveText("50,101");
  await page.clock.setFixedTime(time + 9000);
  await expect.poll(() => bookHealth(page)).toEqual({ book: "live", age: 1000, market: "live" });

  await page.clock.setFixedTime(time + 15000);
  feed.send(JSON.stringify({ channel: "l2", data: { c: "bad-data" } }));
  await expect.poll(() => bookHealth(page)).toEqual({ book: "delayed", age: 7000, market: "delayed" });
});

test("buffered BTC updates cannot clear a book delay until exchange time catches up @regression", async ({ page }) => {
  const { feed, time, bestBid } = await openBook(page);
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "live" });
  await page.clock.setFixedTime(time + 15000);
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "delayed" });

  const expectStillDelayed = async now => {
    await page.clock.setFixedTime(now);
    await expect.poll(() => page.evaluate(() =>
      window.HYPEROPEN_DEBUG.snapshot()["app-state"].websocket.health["generated-at-ms"]
    )).toBeGreaterThanOrEqual(now);
    expect(await bookHealth(page)).toMatchObject({ book: "delayed", market: "delayed" });
  };
  sendBid(feed, time + 500);
  await expect(bestBid).toHaveText("50,101");
  await expectStillDelayed(time + 16000);
  await expectStillDelayed(time + 17000);

  const levels = [[{ px: "50099", sz: "1" }], [{ px: "50102", sz: "2" }]];
  feed.send(JSON.stringify({ channel: "l2Book", data: { coin: "BTC", time: time + 1000, levels } }));
  await expect(bestBid).toHaveText("50,099");
  await expectStillDelayed(time + 18000);
  await expectStillDelayed(time + 19000);

  sendBid(feed, time + 18900);
  await expect(bestBid).toHaveText("50,101");
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "live", market: "live" });
});

test("grouped BTC keeps a matching incremental feed while snapshots are quiet @regression", async ({ page }) => {
  const { feed, time, bestBid, subscriptions } = await openBook(page);
  await dispatch(page, [":actions/select-orderbook-price-aggregation", ":sf3"]);
  await expect.poll(() => subscriptions).toEqual(expect.arrayContaining([
    { method: "unsubscribe", subscription: { type: "l2", c: "BTC" } },
    { method: "subscribe", subscription: { type: "l2Book", coin: "BTC", nSigFigs: 3 } },
    { method: "subscribe", subscription: { type: "l2", c: "BTC", s: 3 } },
  ]));
  const acknowledge = s => feed.send(JSON.stringify({
    channel: "subscriptionResponse",
    data: { method: "subscribe", subscription: { type: "l2", c: "BTC", s, m: null } },
  }));
  acknowledge(null);
  const previous = [[{ px: "50101", sz: "1" }], [{ px: "50102", sz: "2" }]];
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: time + 2, levels: previous } } }));
  acknowledge(3);
  const levels = [[{ px: "50000", sz: "1" }], [{ px: "50400", sz: "2" }]];
  const book = { coin: "BTC", time: time + 1, levels };
  feed.send(JSON.stringify({ channel: "l2Book", data: book }));
  feed.send(JSON.stringify({ channel: "l2", data: { s: book } }));
  await expect(bestBid).toHaveText("50,000");
  await page.clock.setFixedTime(time + 13000);
  const diff = { c: "BTC", t: time + 13000, r: [[0], []], l: [[{ p: "50200", s: "3" }], []] };
  feed.send(JSON.stringify({ channel: "l2", data: { u: diff } }));
  await expect(bestBid).toHaveText("50,200");
  await page.clock.setFixedTime(time + 14000);
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "live", age: 1000 });
});

test("grouped fast corruption keeps the fallback book and bounds recovery traffic @regression", async ({ page }) => {
  const { feed, time, bestBid, subscriptions } = await openBook(page);
  await dispatch(page, [":actions/select-orderbook-price-aggregation", ":sf3"]);
  await expect.poll(() => subscriptions).toEqual(expect.arrayContaining([
    { method: "subscribe", subscription: { type: "l2Book", coin: "BTC", nSigFigs: 3 } },
    { method: "subscribe", subscription: { type: "l2", c: "BTC", s: 3 } }
  ]));

  const acknowledge = subscription => feed.send(JSON.stringify({
    channel: "subscriptionResponse",
    data: { method: "subscribe", subscription }
  }));
  const groupedBook = { type: "l2Book", coin: "BTC", nSigFigs: 3 };
  const groupedFast = { type: "l2", c: "BTC", s: 3 };
  const levels = [[{ px: "46800", sz: "1" }, { px: "46700", sz: "2" }], [{ px: "46900", sz: "3" }]];
  acknowledge(groupedBook);
  acknowledge(groupedFast);
  feed.send(JSON.stringify({ channel: "l2Book", data: { coin: "BTC", time: time + 1, levels } }));
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: time + 1, levels } } }));
  await expect(bestBid).toHaveText("46,800");

  await page.clock.setFixedTime(time + 15_000);
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "delayed", market: "delayed" });
  const recoveryStart = subscriptions.length;
  const corrupt = timestamp => ({
    c: "BTC", t: timestamp, r: [[0], []], l: [[{ p: "46877", s: "9" }], []]
  });
  const recoveryTraffic = () => subscriptions.slice(recoveryStart);
  const bookTimestamp = () => page.evaluate(() =>
    window.HYPEROPEN_DEBUG.snapshot()["app-state"].orderbooks.BTC.timestamp
  );
  sendCompressedDelta(feed, corrupt(time + 15_000));
  await expect.poll(recoveryTraffic).toEqual([
    { method: "unsubscribe", subscription: groupedFast },
    { method: "subscribe", subscription: groupedFast }
  ]);
  await expect(bestBid).toHaveText("46,800");
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "delayed", market: "delayed" });
  const fallbackLevels = [[{ px: "46800", sz: "5" }, { px: "46700", sz: "2" }], [{ px: "46900", sz: "3" }]];
  feed.send(JSON.stringify({ channel: "l2Book", data: { coin: "BTC", time: time + 15_001, levels: fallbackLevels } }));
  await expect.poll(bookTimestamp).toBe(time + 15_001);
  acknowledge(groupedFast);
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: time + 15_002, levels } } }));
  await expect.poll(bookTimestamp).toBe(time + 15_002);
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: time + 15_003,
    levels: [[{ px: "46877", sz: "9" }], [{ px: "46900", sz: "3" }]] } } }));
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: time + 15_004, levels } } }));
  await page.clock.setFixedTime(time + 15_005);
  sendCompressedDelta(feed, { c: "BTC", t: time + 15_005, r: [[1], []], l: [[{ p: "46600", s: "4" }], []] });
  await expect.poll(bookTimestamp).toBe(time + 15_005);
  await expect(bestBid).toHaveText("46,800");
  expect(recoveryTraffic()).toEqual([
    { method: "unsubscribe", subscription: groupedFast },
    { method: "subscribe", subscription: groupedFast }
  ]);
  await expect.poll(() => bookHealth(page)).toMatchObject({ book: "live", market: "live" });
});

test("compressed BTC delta represented by its fast seed is ignored @regression", async ({ page }) => {
  const { feed, time, bestBid, subscriptions } = await openBook(page);
  const seedTime = Math.ceil(time / 1_000) * 1_000 + 2_900;
  const bids = Array.from({ length: 20 }, (_, index) => ({ px: String(50100 - index), sz: "1" }));
  const asks = Array.from({ length: 20 }, (_, index) => ({ px: String(50102 + index), sz: "2" }));
  const book = () => page.evaluate(() => window.HYPEROPEN_DEBUG.snapshot()["app-state"].orderbooks.BTC);
  await page.clock.setFixedTime(seedTime);
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: seedTime, levels: [bids, asks] } } }));
  await expect.poll(async () => (await book()).timestamp).toBe(seedTime);
  await page.clock.setFixedTime(seedTime + 100);
  await expect.poll(() => btcL2Metrics(page)).toMatchObject({ bookLastPayloadAtMs: seedTime, bookAge: 100 });
  const { rawCount } = await btcL2Metrics(page);
  const subscriptionCount = subscriptions.length;
  await page.clock.setFixedTime(seedTime + 500);
  sendCompressedDelta(feed, {
    c: "BTC", t: seedTime, r: [[], []],
    l: [[{ p: "50093", s: "9" }, { p: "49900", s: "9" }, { p: "49800", s: "9" }, { p: "49700", s: "9" }], [{ p: "50104", s: "9" }]]
  });
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await page.clock.setFixedTime(seedTime + 1_100);
  await expect.poll(() => btcL2Metrics(page)).toEqual({ bookLastPayloadAtMs: seedTime, bookAge: 1_100, rawCount: rawCount + 1 });
  expect(subscriptions.slice(subscriptionCount)).toEqual([]);
  await page.clock.setFixedTime(seedTime + 2_000);
  sendCompressedDelta(feed, { c: "BTC", t: seedTime + 2_000, r: [[0], []], l: [[{ p: "50101", s: "3" }], []] });
  await expect.poll(async () => {
    const current = await book();
    return { timestamp: current.timestamp, bids: current.bids.map(level => level.px) };
  }).toEqual({ timestamp: seedTime + 2_000, bids: ["50101", ...bids.slice(1).map(level => level.px)] });
  await page.clock.setFixedTime(seedTime + 3_100);
  await expect.poll(() => btcL2Metrics(page)).toEqual({ bookLastPayloadAtMs: seedTime + 2_000, bookAge: 1_100, rawCount: rawCount + 2 });
  await expect(bestBid).toHaveText("50,101");
});

test("a pending delta cannot edit a replacement seed at the same exchange time @regression", async ({ page }) => {
  const { feed, time, bestBid } = await openBook(page);
  await page.evaluate(() => {
    const Decoder = window.DecompressionStream;
    window.DecompressionStream = class {
      constructor(format) {
        window.DecompressionStream = Decoder;
        const decoder = new Decoder(format);
        this.writable = decoder.writable;
        this.readable = decoder.readable.pipeThrough(new TransformStream({
          async transform(chunk, controller) {
            await new Promise(resolve => { window.releaseDelta = resolve; });
            controller.enqueue(chunk);
          }
        }));
      }
    };
  });
  sendBid(feed, time + 1);
  await page.waitForFunction(() => typeof window.releaseDelta === "function");
  const levels = [[{ px: "50000", sz: "1" }, { px: "49900", sz: "2" }], [{ px: "50400", sz: "3" }]];
  feed.send(JSON.stringify({ channel: "l2", data: { s: { coin: "BTC", time: time + 1, levels } } }));
  await expect(bestBid).toHaveText("50,000");
  await page.evaluate(() => window.releaseDelta());
  const next = { c: "BTC", t: time + 2, r: [[1], []], l: [[{ p: "49800", s: "2" }], []] };
  feed.send(JSON.stringify({ channel: "l2", data: { u: next } }));
  await expect.poll(() => page.evaluate(() =>
    window.HYPEROPEN_DEBUG.snapshot()["app-state"].orderbooks.BTC.timestamp
  )).toBe(time + 2);
  await expect(bestBid).toHaveText("50,000");
});
