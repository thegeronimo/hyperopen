import { describe, expect, it, vi } from "vitest";
import worker, { handleFetch, inExitWindow, newYorkClock, runBackstop, signCloseOnly, readConfig } from "../src/index.mjs";

const KEY = "0x0123456789012345678901234567890123456789012345678901234567890123";
const ACCOUNT = "0x1111111111111111111111111111111111111111";

function memoryKv({ failing = false } = {}) {
  const data = new Map();
  return {
    data,
    async get(key) {
      if (failing) throw new Error("kv down");
      return data.has(key) ? data.get(key) : null;
    },
    async put(key, value) {
      if (failing) throw new Error("kv down");
      data.set(key, value);
    },
  };
}

describe("exit window", () => {
  it("EDT: the 00:05 UTC cron is in window, the 01:05 UTC cron is not", () => {
    expect(inExitWindow(new Date("2026-10-05T00:05:00Z"))).toBe(true);
    expect(inExitWindow(new Date("2026-10-05T01:05:00Z"))).toBe(false);
  });

  it("EST: the 01:05 UTC cron is in window, the 00:05 UTC cron is not", () => {
    expect(inExitWindow(new Date("2026-12-14T01:05:00Z"))).toBe(true);
    expect(inExitWindow(new Date("2026-12-14T00:05:00Z"))).toBe(false);
  });

  it("window edges are Sunday 20:00 inclusive to 20:30 exclusive New York time", () => {
    expect(inExitWindow(new Date("2026-12-14T01:00:00Z"))).toBe(true);
    expect(inExitWindow(new Date("2026-12-14T00:59:00Z"))).toBe(false);
    expect(inExitWindow(new Date("2026-12-14T01:29:00Z"))).toBe(true);
    expect(inExitWindow(new Date("2026-12-14T01:30:00Z"))).toBe(false);
    expect(inExitWindow(new Date("2026-12-15T01:05:00Z"))).toBe(false);
  });

  it("the date key is the New York date, not the UTC date", () => {
    expect(newYorkClock(new Date("2026-12-14T01:05:00Z")).dateKey).toBe("2026-12-13");
  });

  it("a scheduled run outside the window makes no request", async () => {
    const fetchSpy = vi.spyOn(globalThis, "fetch").mockRejectedValue(new Error("must not fetch"));
    const log = vi.spyOn(console, "log").mockImplementation(() => {});
    await worker.scheduled({ scheduledTime: Date.parse("2026-12-14T00:05:00Z"), cron: "5 0 * * 1" }, {}, {});
    expect(fetchSpy).not.toHaveBeenCalled();
    expect(log.mock.calls[0][0]).toMatch(/^outside window/);
    fetchSpy.mockRestore();
    log.mockRestore();
  });
});

describe("fetch handler", () => {
  it("serves /health and /status, and 404s everything else without outbound calls", async () => {
    const fetchSpy = vi.spyOn(globalThis, "fetch").mockRejectedValue(new Error("must not fetch"));
    const kv = memoryKv();
    await kv.put("last-run", JSON.stringify({ ok: 1 }));
    const env = { STATUS: kv, ALLOWED_ORIGIN: "https://hyperopen.xyz", STATUS_TOKEN: "s3cret" };
    const health = await handleFetch(new Request("https://w.example/health"), env);
    expect(await health.json()).toEqual({ ok: true });
    const status = await handleFetch(new Request("https://w.example/status", { headers: { authorization: "Bearer s3cret" } }), env);
    expect(await status.json()).toEqual({ ok: 1 });
    expect(status.headers.get("access-control-allow-origin")).toBe("https://hyperopen.xyz");
    const bare = await handleFetch(new Request("https://w.example/status"), env);
    expect(bare.status).toBe(401);
    const wrong = await handleFetch(new Request("https://w.example/status", { headers: { authorization: "Bearer nope" } }), env);
    expect(wrong.status).toBe(401);
    const noToken = await handleFetch(new Request("https://w.example/status", { headers: { authorization: "Bearer s3cret" } }), { STATUS: kv });
    expect(noToken.status).toBe(401);
    const preflight = await handleFetch(new Request("https://w.example/status", { method: "OPTIONS" }), env);
    expect(preflight.status).toBe(204);
    for (const [method, path] of [
      ["POST", "/status"],
      ["POST", "/run"],
      ["GET", "/run"],
      ["GET", "/__scheduled"],
      ["PUT", "/"],
    ]) {
      const res = await handleFetch(new Request(`https://w.example${path}`, { method, body: method === "GET" ? undefined : "{}" }), env);
      expect(res.status).toBe(404);
    }
    expect(fetchSpy).not.toHaveBeenCalled();
    fetchSpy.mockRestore();
  });
});

describe("signCloseOnly", () => {
  it("refuses to sign anything but reduce-only IOC orders", () => {
    const config = readConfig({ AGENT_PRIVATE_KEY: KEY, STRATEGY_ACCOUNT: ACCOUNT });
    expect(() => signCloseOnly({ type: "withdraw3", amount: "1" }, 1, config)).toThrow(/close-only/);
    const opening = {
      type: "order",
      orders: [{ a: 1, b: true, p: "1", s: "1", r: false, t: { limit: { tif: "Ioc" } }, c: "0x" + "00".repeat(16) }],
      grouping: "na",
    };
    expect(() => signCloseOnly(opening, 1, config)).toThrow(/close-only/);
  });

  it("adds vaultAddress and expiresAfter to the payload", () => {
    const config = readConfig({ AGENT_PRIVATE_KEY: KEY, STRATEGY_ACCOUNT: ACCOUNT, VAULT_ADDRESS: ACCOUNT });
    const action = {
      type: "order",
      orders: [{ a: 1, b: true, p: "1", s: "1", r: true, t: { limit: { tif: "Ioc" } }, c: "0x" + "00".repeat(16) }],
      grouping: "na",
    };
    const payload = signCloseOnly(action, 1000, config);
    expect(Object.keys(payload)).toEqual(["action", "nonce", "signature", "vaultAddress", "expiresAfter"]);
    expect(payload.expiresAfter).toBe(31000);
  });
});

function fakeVenue({ positionsByRead, role = { role: "user" }, failFirst = {} }) {
  const calls = [];
  let reads = 0;
  const failuresLeft = { ...failFirst };
  const fetchImpl = async (url, init) => {
    const body = JSON.parse(init.body);
    calls.push({ url, body });
    if (failuresLeft[body.type] > 0) {
      failuresLeft[body.type] -= 1;
      return new Response("rate limited", { status: 429 });
    }
    const respond = (data) => new Response(JSON.stringify(data), { status: 200 });
    if (url.endsWith("/exchange")) return respond({ status: "ok", response: { type: "order", data: { statuses: [] } } });
    switch (body.type) {
      case "clearinghouseState": {
        const positions = positionsByRead[Math.min(reads, positionsByRead.length - 1)];
        reads += 1;
        return respond({ assetPositions: positions.map((position) => ({ position })) });
      }
      case "userRole":
        return respond(role);
      case "perpDexs":
        return respond([null, { name: "flx" }, { name: "xyz" }]);
      case "meta":
        return respond({ universe: [{ name: "xyz:AAA", szDecimals: 1 }, { name: "xyz:NVDA", szDecimals: 3 }] });
      case "l2Book":
        return respond({ coin: body.coin, levels: [[{ px: "180", sz: "5", n: 1 }], [{ px: "180.1", sz: "5", n: 1 }]] });
      default:
        return new Response("bad", { status: 400 });
    }
  };
  return { calls, fetchImpl };
}

const baseEnv = (kv) => ({ AGENT_PRIVATE_KEY: KEY, STRATEGY_ACCOUNT: ACCOUNT, DEX: "xyz", UNIVERSE: "xyz:NVDA,xyz:TSLA", STATUS: kv });
const at = () => new Date("2026-12-14T01:05:00Z");
const quiet = () => {};

describe("runBackstop", () => {
  it("closes, re-reads, widens the cap by 10 bps per pass and records status", async () => {
    const kv = memoryKv();
    const venue = fakeVenue({
      positionsByRead: [[{ coin: "xyz:NVDA", szi: "2" }], [{ coin: "xyz:NVDA", szi: "0.5" }], []],
    });
    const record = await runBackstop({ env: baseEnv(kv), now: at, fetchImpl: venue.fetchImpl, sleep: async () => {}, log: quiet });
    expect(record.error).toBe(null);
    expect(record.passes.map((p) => p.capBps)).toEqual([50, 60]);
    expect(record.positionsAfter).toEqual([]);
    const exchanges = venue.calls.filter((c) => c.url.endsWith("/exchange"));
    expect(exchanges).toHaveLength(2);
    for (const { body } of exchanges) {
      expect(body.action.type).toBe("order");
      expect(body.action.orders.every((o) => o.r === true && o.a === 120001)).toBe(true);
      expect(body.expiresAfter).toBe(body.nonce + 30000);
      expect(body.vaultAddress).toBeUndefined();
    }
    expect(exchanges[0].body.action.orders[0]).toMatchObject({ b: false, s: "2", p: "179.15" });
    expect(exchanges[1].body.action.orders[0]).toMatchObject({ s: "0.5", p: "178.97" });
    expect(exchanges[1].body.nonce).toBeGreaterThan(exchanges[0].body.nonce);
    expect(JSON.parse(kv.data.get("last-run")).passes).toHaveLength(2);
    expect(JSON.parse(kv.data.get("runs"))).toHaveLength(1);
  });

  it("stops after MAX_PASSES and records the residual", async () => {
    const kv = memoryKv();
    const venue = fakeVenue({ positionsByRead: [[{ coin: "xyz:NVDA", szi: "-1" }]] });
    const record = await runBackstop({
      env: { ...baseEnv(kv), MAX_PASSES: "3" },
      now: at,
      fetchImpl: venue.fetchImpl,
      sleep: async () => {},
      log: quiet,
    });
    expect(record.passes.map((p) => p.capBps)).toEqual([50, 60, 70]);
    expect(record.error).toMatch(/still open/);
  });

  it("does nothing when there are no positions in the universe", async () => {
    const kv = memoryKv();
    const venue = fakeVenue({ positionsByRead: [[{ coin: "xyz:TSLA", szi: "1" }]] });
    const record = await runBackstop({
      env: { ...baseEnv(kv), UNIVERSE: "xyz:NVDA" },
      now: at,
      fetchImpl: venue.fetchImpl,
      sleep: async () => {},
      log: quiet,
    });
    expect(record.passes).toEqual([]);
    expect(venue.calls.some((c) => c.url.endsWith("/exchange"))).toBe(false);
  });

  it("transient info failures are retried and do not abort the close", async () => {
    const venue = fakeVenue({
      positionsByRead: [[{ coin: "xyz:NVDA", szi: "1" }], []],
      failFirst: { clearinghouseState: 2, perpDexs: 1, meta: 2, l2Book: 1 },
    });
    const record = await runBackstop({ env: baseEnv(memoryKv()), now: at, fetchImpl: venue.fetchImpl, sleep: async () => {}, log: quiet });
    expect(record.error).toBe(null);
    expect(venue.calls.filter((c) => c.url.endsWith("/exchange"))).toHaveLength(1);
  });

  it("a failed re-read keeps the last known positions and tries again", async () => {
    let reads = 0;
    const base = fakeVenue({ positionsByRead: [[{ coin: "xyz:NVDA", szi: "1" }], [{ coin: "xyz:NVDA", szi: "1" }], []] });
    const fetchImpl = async (url, init) => {
      const body = JSON.parse(init.body);
      if (body.type === "clearinghouseState") {
        reads += 1;
        if (reads >= 2 && reads <= 4) return new Response("down", { status: 503 });
      }
      return base.fetchImpl(url, init);
    };
    const record = await runBackstop({ env: baseEnv(memoryKv()), now: at, fetchImpl, sleep: async () => {}, log: quiet });
    expect(record.warnings.some((w) => /re-read failed/.test(w))).toBe(true);
    expect(record.passes.length).toBeGreaterThanOrEqual(2);
    expect(base.calls.filter((c) => c.url.endsWith("/exchange")).length).toBeGreaterThanOrEqual(2);
  });

  it("a failing KV never blocks the close", async () => {
    const venue = fakeVenue({ positionsByRead: [[{ coin: "xyz:NVDA", szi: "1" }], []] });
    const record = await runBackstop({
      env: baseEnv(memoryKv({ failing: true })),
      now: at,
      fetchImpl: venue.fetchImpl,
      sleep: async () => {},
      log: quiet,
    });
    expect(record.error).toBe(null);
    expect(venue.calls.filter((c) => c.url.endsWith("/exchange"))).toHaveLength(1);
  });

  it("fails closed on bad config and on a subaccount without VAULT_ADDRESS", async () => {
    const venue = fakeVenue({ positionsByRead: [[{ coin: "xyz:NVDA", szi: "1" }]], role: { role: "subAccount", data: { master: "0x2" } } });
    const noUniverse = await runBackstop({ env: { ...baseEnv(memoryKv()), UNIVERSE: "" }, now: at, fetchImpl: venue.fetchImpl, log: quiet });
    expect(noUniverse.error).toMatch(/UNIVERSE missing/);
    const wrongDex = await runBackstop({ env: { ...baseEnv(memoryKv()), UNIVERSE: "xyz:NVDA,NVDA" }, now: at, fetchImpl: venue.fetchImpl, log: quiet });
    expect(wrongDex.error).toMatch(/not prefixed/);
    expect(venue.calls.some((c) => c.url.endsWith("/exchange"))).toBe(false);
    const badKey = await runBackstop({ env: { ...baseEnv(memoryKv()), AGENT_PRIVATE_KEY: "nope" }, now: at, fetchImpl: venue.fetchImpl, log: quiet });
    expect(badKey.error).toMatch(/AGENT_PRIVATE_KEY/);
    const mismatch = await runBackstop({
      env: { ...baseEnv(memoryKv()), VAULT_ADDRESS: "0x2222222222222222222222222222222222222222" },
      now: at,
      fetchImpl: venue.fetchImpl,
      log: quiet,
    });
    expect(mismatch.error).toMatch(/VAULT_ADDRESS must equal/);
    const sub = await runBackstop({ env: baseEnv(memoryKv()), now: at, fetchImpl: venue.fetchImpl, sleep: async () => {}, log: quiet });
    expect(sub.error).toMatch(/subaccount/);
    expect(venue.calls.some((c) => c.url.endsWith("/exchange"))).toBe(false);
  });

  it("signs with vaultAddress when the strategy account is a subaccount", async () => {
    const venue = fakeVenue({ positionsByRead: [[{ coin: "xyz:NVDA", szi: "1" }], []], role: { role: "subAccount" } });
    const record = await runBackstop({
      env: { ...baseEnv(memoryKv()), VAULT_ADDRESS: ACCOUNT },
      now: at,
      fetchImpl: venue.fetchImpl,
      sleep: async () => {},
      log: quiet,
    });
    expect(record.error).toBe(null);
    expect(venue.calls.find((c) => c.url.endsWith("/exchange")).body.vaultAddress).toBe(ACCOUNT);
  });
});
