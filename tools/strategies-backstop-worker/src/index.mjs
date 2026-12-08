import {
  assertCloseOnly,
  buildCloseAction,
  dexIndexOf,
  parseUniverse,
  positionsFromClearinghouse,
  resolveAssets,
} from "./close.mjs";
import { addressOfPrivateKey, cloidFor, isAddress, signL1Action } from "./signing.mjs";
import { createVenue } from "./venue.mjs";

const NEW_YORK = "America/New_York";
const WINDOW_START_MINUTE = 20 * 60;
const WINDOW_END_MINUTE = 20 * 60 + 30;
const WIDEN_STEP_BPS = 10;
const EXPIRES_AFTER_MS = 30000;
const RUN_HISTORY_LIMIT = 20;

export function newYorkClock(date) {
  const parts = Object.fromEntries(
    new Intl.DateTimeFormat("en-US", {
      timeZone: NEW_YORK,
      weekday: "short",
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      hourCycle: "h23",
    })
      .formatToParts(date)
      .map((p) => [p.type, p.value]),
  );
  const hour = Number(parts.hour) % 24;
  const minute = Number(parts.minute);
  return {
    weekday: parts.weekday,
    dateKey: `${parts.year}-${parts.month}-${parts.day}`,
    minuteOfDay: hour * 60 + minute,
    label: `${parts.year}-${parts.month}-${parts.day} ${parts.weekday} ${String(hour).padStart(2, "0")}:${parts.minute} ET`,
  };
}

export function inExitWindow(date) {
  const clock = newYorkClock(date);
  return clock.weekday === "Sun" && clock.minuteOfDay >= WINDOW_START_MINUTE && clock.minuteOfDay < WINDOW_END_MINUTE;
}

function positiveInt(text, fallback) {
  const n = Number(String(text ?? "").trim());
  return Number.isInteger(n) && n > 0 ? n : fallback;
}

export function readConfig(env) {
  const vault = String(env.VAULT_ADDRESS ?? "").trim();
  return {
    privateKey: String(env.AGENT_PRIVATE_KEY ?? "").trim(),
    account: String(env.STRATEGY_ACCOUNT ?? "").trim(),
    vaultAddress: vault === "" ? undefined : vault,
    dex: String(env.DEX ?? "xyz").trim(),
    universe: parseUniverse(env.UNIVERSE),
    capBps: positiveInt(env.CAP_BPS, 50),
    maxPasses: positiveInt(env.MAX_PASSES, 5),
    infoUrl: String(env.INFO_URL ?? "").trim() || "https://api.hyperliquid.xyz/info",
    exchangeUrl: String(env.EXCHANGE_URL ?? "").trim() || "https://api.hyperliquid.xyz/exchange",
    allowedOrigin: String(env.ALLOWED_ORIGIN ?? "").trim() || "https://hyperopen.xyz",
    statusToken: String(env.STATUS_TOKEN ?? "").trim(),
  };
}

export function configError(config) {
  if (!/^0x[0-9a-fA-F]{64}$/.test(config.privateKey)) return "AGENT_PRIVATE_KEY missing or not 0x + 64 hex";
  if (!isAddress(config.account)) return "STRATEGY_ACCOUNT missing or not a 0x address";
  if (config.vaultAddress !== undefined) {
    if (!isAddress(config.vaultAddress)) return "VAULT_ADDRESS is not a 0x address";
    if (config.vaultAddress.toLowerCase() !== config.account.toLowerCase()) {
      return "VAULT_ADDRESS must equal STRATEGY_ACCOUNT (the subaccount being closed)";
    }
  }
  if (config.universe.length === 0) return "UNIVERSE missing: name every coin the worker may close";
  const badCoin = config.universe.find((coin) => !coin.startsWith(`${config.dex}:`) || coin.length <= config.dex.length + 1);
  if (badCoin !== undefined) return `UNIVERSE coin "${badCoin}" is not prefixed with "${config.dex}:"`;
  return null;
}

export function signCloseOnly(action, nonce, config) {
  assertCloseOnly(action);
  const expiresAfter = nonce + EXPIRES_AFTER_MS;
  const signature = signL1Action(action, nonce, config.privateKey, {
    vaultAddress: config.vaultAddress,
    expiresAfter,
    isMainnet: true,
  });
  const payload = { action, nonce, signature };
  if (config.vaultAddress) payload.vaultAddress = config.vaultAddress;
  payload.expiresAfter = expiresAfter;
  return payload;
}

async function safeKv(kv, fn, log) {
  if (!kv) return;
  try {
    await fn(kv);
  } catch (error) {
    log(`status write failed: ${error.message}`);
  }
}

async function persistStatus(kv, record, log) {
  await safeKv(kv, (store) => store.put("last-run", JSON.stringify(record)), log);
}

async function appendRunSummary(kv, record, log) {
  await safeKv(
    kv,
    async (store) => {
      const existing = JSON.parse((await store.get("runs")) ?? "[]");
      const summary = {
        startedAt: record.startedAt,
        finishedAt: record.finishedAt,
        window: record.window,
        positionsBefore: record.positionsBefore.length,
        positionsAfter: record.positionsAfter ? record.positionsAfter.length : null,
        passes: record.passes.length,
        error: record.error,
      };
      const runs = [summary, ...(Array.isArray(existing) ? existing : [])].slice(0, RUN_HISTORY_LIMIT);
      await store.put("runs", JSON.stringify(runs));
    },
    log,
  );
}

async function readBooks(venue, coins) {
  const books = new Map();
  const failures = [];
  for (const coin of coins) {
    try {
      books.set(coin, await venue.l2Book(coin));
    } catch (error) {
      failures.push({ coin, reason: `l2Book failed: ${error.message}` });
    }
  }
  return { books, failures };
}

async function checkSubaccountRole(venue, config, warnings) {
  try {
    const role = await venue.userRole(config.account);
    if (role?.role === "subAccount" && config.vaultAddress === undefined) {
      return "STRATEGY_ACCOUNT is a subaccount but VAULT_ADDRESS is not set; refusing to close the master's positions";
    }
  } catch (error) {
    warnings.push(`userRole check failed: ${error.message}`);
  }
  return null;
}

export async function runBackstop({ env, now = () => new Date(), fetchImpl = fetch, sleep, log = console.log }) {
  const pause = sleep ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms)));
  const config = readConfig(env);
  const started = now();
  const clock = newYorkClock(started);
  const record = {
    startedAt: started.toISOString(),
    finishedAt: null,
    window: clock.label,
    account: config.account,
    vaultAddress: config.vaultAddress ?? null,
    dex: config.dex,
    positionsBefore: [],
    passes: [],
    positionsAfter: null,
    warnings: [],
    error: null,
  };
  const finish = async () => {
    record.finishedAt = now().toISOString();
    await persistStatus(env.STATUS, record, log);
    await appendRunSummary(env.STATUS, record, log);
    return record;
  };
  try {
    const invalid = configError(config);
    if (invalid) {
      record.error = invalid;
      return await finish();
    }
    record.signer = addressOfPrivateKey(config.privateKey);
    const venue = createVenue({
      infoUrl: config.infoUrl,
      exchangeUrl: config.exchangeUrl,
      fetchImpl,
      backoff: (attempt) => pause(400 * attempt),
    });
    const readPositions = async () =>
      positionsFromClearinghouse(await venue.clearinghouseState(config.account, config.dex), config.universe);

    record.positionsBefore = await readPositions();
    if (record.positionsBefore.length === 0) {
      record.positionsAfter = [];
      return await finish();
    }
    const roleError = await checkSubaccountRole(venue, config, record.warnings);
    if (roleError) {
      record.error = roleError;
      return await finish();
    }
    const dexIndex = dexIndexOf(await venue.perpDexs(), config.dex);
    if (dexIndex === null) {
      record.error = `dex ${config.dex} not found in perpDexs`;
      return await finish();
    }
    const assets = resolveAssets(await venue.meta(config.dex), config.dex, dexIndex);

    let remaining = record.positionsBefore;
    let lastNonce = 0;
    for (let pass = 1; pass <= config.maxPasses && remaining.length > 0; pass += 1) {
      const capBps = config.capBps + (pass - 1) * WIDEN_STEP_BPS;
      const { books, failures } = await readBooks(venue, remaining.map((p) => p.coin));
      const { action, summary, skipped } = buildCloseAction({
        positions: remaining,
        assets,
        books,
        capBps,
        dateKey: clock.dateKey,
        pass,
        cloidOf: cloidFor,
      });
      const passRecord = { pass, capBps, orders: summary, skipped: [...failures, ...skipped], response: null };
      record.passes.push(passRecord);
      if (action) {
        const nonce = Math.max(Date.now(), lastNonce + 1);
        lastNonce = nonce;
        try {
          passRecord.response = await venue.exchange(signCloseOnly(action, nonce, config));
        } catch (error) {
          passRecord.response = { error: error.message };
        }
      }
      await persistStatus(env.STATUS, record, log);
      await pause(1500);
      try {
        remaining = await readPositions();
        record.positionsAfter = remaining;
      } catch (error) {
        record.warnings.push(`pass ${pass} re-read failed, retrying with the last known positions: ${error.message}`);
      }
    }
    if (remaining.length > 0) {
      record.error = `${remaining.length} position(s) still open after ${record.passes.length} pass(es)`;
    }
    return await finish();
  } catch (error) {
    record.error = error.message;
    return await finish();
  }
}

function corsHeaders(origin) {
  return {
    "access-control-allow-origin": origin,
    "access-control-allow-methods": "GET",
    "access-control-allow-headers": "authorization",
    vary: "Origin",
  };
}

function statusAuthorized(request, config) {
  if (config.statusToken === "") return false;
  const header = request.headers.get("authorization") ?? "";
  return header === `Bearer ${config.statusToken}`;
}

export async function handleFetch(request, env) {
  const url = new URL(request.url);
  const config = readConfig(env);
  if (request.method === "GET" && url.pathname === "/health") {
    return Response.json({ ok: true });
  }
  if (request.method === "OPTIONS" && url.pathname === "/status") {
    return new Response(null, { status: 204, headers: corsHeaders(config.allowedOrigin) });
  }
  if (request.method === "GET" && url.pathname === "/status") {
    if (!statusAuthorized(request, config)) {
      return new Response("unauthorized", { status: 401, headers: corsHeaders(config.allowedOrigin) });
    }
    const stored = env.STATUS ? await env.STATUS.get("last-run") : null;
    return new Response(stored ?? "null", {
      status: 200,
      headers: { "content-type": "application/json", "cache-control": "no-store", ...corsHeaders(config.allowedOrigin) },
    });
  }
  return new Response("not found", { status: 404 });
}

export default {
  async scheduled(controller, env, ctx) {
    const firedAt = new Date(controller?.scheduledTime ?? Date.now());
    if (!inExitWindow(firedAt)) {
      console.log(`outside window: ${newYorkClock(firedAt).label} (cron ${controller?.cron ?? "?"})`);
      return;
    }
    const run = runBackstop({ env }).then((record) => console.log(JSON.stringify(record)));
    if (ctx?.waitUntil) ctx.waitUntil(run);
    await run;
  },
  fetch: handleFetch,
};
