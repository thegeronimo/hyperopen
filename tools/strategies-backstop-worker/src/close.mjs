const MAX_SIGNIFICANT_FIGURES = 5;
const PERP_MAX_DECIMALS = 6;
const ORDER_KEYS = ["a", "b", "p", "s", "r", "t", "c"];
const ACTION_KEYS = ["type", "orders", "grouping"];

export function parseDecimal(value) {
  const text = String(value).trim();
  const match = /^(-?)(\d*)(?:\.(\d*))?$/.exec(text);
  if (!match || (match[2] === "" && (match[3] ?? "") === "")) return null;
  const [, sign, intPart, fracPart = ""] = match;
  const units = BigInt((intPart || "0") + fracPart) * (sign === "-" ? -1n : 1n);
  return { units, scale: fracPart.length };
}

function pow10(n) {
  return 10n ** BigInt(n);
}

function align(a, b) {
  const scale = Math.max(a.scale, b.scale);
  return [a.units * pow10(scale - a.scale), b.units * pow10(scale - b.scale), scale];
}

export function stripZeros(d) {
  let { units, scale } = d;
  while (scale > 0 && units % 10n === 0n) {
    units /= 10n;
    scale -= 1;
  }
  return { units, scale };
}

export function renderDecimal(d) {
  const { units, scale } = stripZeros(d);
  const negative = units < 0n;
  const digits = (negative ? -units : units).toString().padStart(scale + 1, "0");
  const intPart = digits.slice(0, digits.length - scale);
  const fracPart = digits.slice(digits.length - scale);
  const body = scale > 0 ? `${intPart}.${fracPart}` : intPart;
  return negative && units !== 0n ? `-${body}` : body;
}

export function quantize(d, scale, mode) {
  if (d.scale <= scale) return { units: d.units * pow10(scale - d.scale), scale };
  const divisor = pow10(d.scale - scale);
  const quotient = d.units / divisor;
  const remainder = d.units % divisor;
  if (remainder === 0n) return { units: quotient, scale };
  if (mode === "floor") return { units: remainder < 0n ? quotient - 1n : quotient, scale };
  return { units: remainder > 0n ? quotient + 1n : quotient, scale };
}

function compare(a, b) {
  const [x, y] = align(a, b);
  return x < y ? -1 : x > y ? 1 : 0;
}

function significantFigures(d) {
  const clean = stripZeros(d);
  const digits = (clean.units < 0n ? -clean.units : clean.units).toString().replace(/^0+/, "");
  return digits.length;
}

export function maxPriceDecimals(szDecimals) {
  return Math.max(0, PERP_MAX_DECIMALS - szDecimals);
}

export function isLegalPerpPrice(d, szDecimals) {
  if (d.units <= 0n) return false;
  const clean = stripZeros(d);
  if (clean.scale === 0) return true;
  return clean.scale <= maxPriceDecimals(szDecimals) && significantFigures(clean) <= MAX_SIGNIFICANT_FIGURES;
}

function allowedScale(d, maxDecimals) {
  const text = renderDecimal(d);
  const dot = text.indexOf(".");
  const intPart = dot < 0 ? text : text.slice(0, dot);
  if (compare(d, { units: 1n, scale: 0 }) >= 0) {
    return Math.min(maxDecimals, Math.max(0, MAX_SIGNIFICANT_FIGURES - intPart.length));
  }
  const frac = dot < 0 ? "" : text.slice(dot + 1);
  const leadingZeros = frac.length - frac.replace(/^0+/, "").length;
  return Math.min(maxDecimals, leadingZeros + MAX_SIGNIFICANT_FIGURES);
}

export function quantizePerpPrice(raw, isBuy, szDecimals) {
  if (!raw || raw.units <= 0n) return null;
  const mode = isBuy ? "floor" : "ceil";
  const maxDecimals = maxPriceDecimals(szDecimals);
  let candidate = raw;
  for (let attempt = 0; attempt < 3; attempt += 1) {
    candidate = quantize(candidate, allowedScale(candidate, maxDecimals), mode);
    if (candidate.units <= 0n) return null;
    if (isLegalPerpPrice(candidate, szDecimals)) return stripZeros(candidate);
  }
  return null;
}

export function capPrice(mid, capBps, isBuy) {
  const factor = BigInt(10000 + (isBuy ? capBps : -capBps));
  return { units: mid.units * factor, scale: mid.scale + 4 };
}

export function closeLimitPrice(mid, capBps, isBuy, szDecimals) {
  return quantizePerpPrice(capPrice(mid, capBps, isBuy), isBuy, szDecimals);
}

export function midFromBook(book) {
  const bids = book?.levels?.[0];
  const asks = book?.levels?.[1];
  const bestBid = bids?.[0]?.px !== undefined ? parseDecimal(bids[0].px) : null;
  const bestAsk = asks?.[0]?.px !== undefined ? parseDecimal(asks[0].px) : null;
  if (!bestBid || !bestAsk || bestBid.units <= 0n || bestAsk.units <= 0n) return null;
  const [x, y, scale] = align(bestBid, bestAsk);
  return stripZeros({ units: (x + y) * 5n, scale: scale + 1 });
}

export function closeSize(szi, szDecimals) {
  const parsed = parseDecimal(szi);
  if (!parsed) return null;
  const absolute = { units: parsed.units < 0n ? -parsed.units : parsed.units, scale: parsed.scale };
  const sized = quantize(absolute, szDecimals, "floor");
  return sized.units > 0n ? stripZeros(sized) : null;
}

export function parseUniverse(text) {
  return String(text ?? "")
    .split(",")
    .map((s) => s.trim())
    .filter((s) => s !== "");
}

function bareName(coin) {
  const colon = coin.indexOf(":");
  return colon < 0 ? coin : coin.slice(colon + 1);
}

export function positionsFromClearinghouse(state, universe = []) {
  const wanted = new Set(universe);
  const rows = Array.isArray(state?.assetPositions) ? state.assetPositions : [];
  return rows
    .map((row) => row?.position)
    .filter((p) => p && typeof p.coin === "string" && p.szi !== undefined)
    .filter((p) => {
      const d = parseDecimal(p.szi);
      return d && d.units !== 0n;
    })
    .filter((p) => wanted.size === 0 || wanted.has(p.coin))
    .map((p) => ({ coin: p.coin, szi: String(p.szi) }));
}

export function dexIndexOf(perpDexs, dex) {
  if (!dex) return 0;
  if (!Array.isArray(perpDexs)) return null;
  const index = perpDexs.findIndex((entry) => entry && entry.name === dex);
  return index > 0 ? index : null;
}

export function assetId(dexIndex, universeIndex) {
  return dexIndex === 0 ? universeIndex : 100000 + dexIndex * 10000 + universeIndex;
}

export function resolveAssets(meta, dex, dexIndex) {
  const assets = new Map();
  const universe = Array.isArray(meta?.universe) ? meta.universe : [];
  universe.forEach((entry, index) => {
    if (!entry || typeof entry.name !== "string") return;
    const info = { asset: assetId(dexIndex, index), szDecimals: Number(entry.szDecimals) };
    const fullName = dex && !entry.name.includes(":") ? `${dex}:${entry.name}` : entry.name;
    assets.set(fullName, info);
    if (!dex) assets.set(bareName(entry.name), info);
  });
  return assets;
}

export function cloidSeed(dateKey, coin, pass) {
  return `backstop|${dateKey}|${coin}|${pass}`;
}

export function buildCloseAction({ positions, assets, books, capBps, dateKey, pass, cloidOf }) {
  const orders = [];
  const summary = [];
  const skipped = [];
  for (const position of positions) {
    const info = assets.get(position.coin);
    if (!info || !Number.isInteger(info.asset) || !Number.isInteger(info.szDecimals)) {
      skipped.push({ coin: position.coin, reason: "unknown-asset" });
      continue;
    }
    const isLong = parseDecimal(position.szi).units > 0n;
    const isBuy = !isLong;
    const size = closeSize(position.szi, info.szDecimals);
    if (!size) {
      skipped.push({ coin: position.coin, reason: "size-rounds-to-zero" });
      continue;
    }
    const mid = midFromBook(books.get(position.coin));
    if (!mid) {
      skipped.push({ coin: position.coin, reason: "no-mid" });
      continue;
    }
    const price = closeLimitPrice(mid, capBps, isBuy, info.szDecimals);
    if (!price) {
      skipped.push({ coin: position.coin, reason: "no-legal-price" });
      continue;
    }
    const cloid = cloidOf(cloidSeed(dateKey, position.coin, pass));
    orders.push({
      a: info.asset,
      b: isBuy,
      p: renderDecimal(price),
      s: renderDecimal(size),
      r: true,
      t: { limit: { tif: "Ioc" } },
      c: cloid,
    });
    summary.push({
      coin: position.coin,
      side: isBuy ? "buy" : "sell",
      size: renderDecimal(size),
      mid: renderDecimal(mid),
      limitPx: renderDecimal(price),
      cloid,
    });
  }
  const action = orders.length > 0 ? { type: "order", orders, grouping: "na" } : null;
  return { action, summary, skipped };
}

function sameKeys(object, keys) {
  const actual = Object.keys(object);
  return actual.length === keys.length && actual.every((k, i) => k === keys[i]);
}

export function assertCloseOnly(action) {
  const fail = (why) => {
    throw new Error(`close-only invariant violated: ${why}`);
  };
  if (!action || typeof action !== "object" || Array.isArray(action)) fail("action is not an object");
  if (action.type !== "order") fail(`action type ${JSON.stringify(action.type)}`);
  if (!sameKeys(action, ACTION_KEYS)) fail(`action keys ${Object.keys(action).join(",")}`);
  if (action.grouping !== "na") fail(`grouping ${JSON.stringify(action.grouping)}`);
  if (!Array.isArray(action.orders) || action.orders.length === 0) fail("no orders");
  for (const order of action.orders) {
    if (!order || typeof order !== "object") fail("order is not an object");
    if (!sameKeys(order, ORDER_KEYS)) fail(`order keys ${Object.keys(order).join(",")}`);
    if (order.r !== true) fail("order is not reduce-only");
    if (!Number.isInteger(order.a) || order.a < 0) fail("bad asset");
    if (typeof order.b !== "boolean") fail("bad side");
    if (typeof order.p !== "string" || typeof order.s !== "string") fail("bad price or size");
    if (!order.t || !sameKeys(order.t, ["limit"]) || !sameKeys(order.t.limit, ["tif"]) || order.t.limit.tif !== "Ioc") {
      fail("order is not a limit IOC");
    }
    if (typeof order.c !== "string" || !/^0x[0-9a-f]{32}$/.test(order.c)) fail("bad cloid");
  }
  return action;
}
