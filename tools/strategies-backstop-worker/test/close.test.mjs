import { describe, expect, it } from "vitest";
import {
  assertCloseOnly,
  assetId,
  buildCloseAction,
  closeLimitPrice,
  closeSize,
  dexIndexOf,
  isLegalPerpPrice,
  midFromBook,
  parseDecimal,
  positionsFromClearinghouse,
  renderDecimal,
  resolveAssets,
} from "../src/close.mjs";
import { cloidFor } from "../src/signing.mjs";

const price = (mid, cap, isBuy, sz) => renderDecimal(closeLimitPrice(parseDecimal(mid), cap, isBuy, sz));
const book = (bid, ask) => ({ coin: "x", levels: [[{ px: bid, sz: "1", n: 1 }], [{ px: ask, sz: "1", n: 1 }]] });

describe("price rounding", () => {
  it("a 10 bps cap on 102 is quantized toward the mid", () => {
    expect(price("102", 10, true, 2)).toBe("102.1");
    expect(price("102", 10, false, 2)).toBe("101.9");
  });

  it("caps at 50 bps on both sides and keeps five significant figures", () => {
    expect(price("183.455", 50, true, 3)).toBe("184.37");
    expect(price("183.455", 50, false, 3)).toBe("182.54");
  });

  it("respects 6 - szDecimals decimals for sub-unit prices", () => {
    expect(price("0.123456", 50, true, 4)).toBe("0.12");
    expect(price("0.123456", 50, false, 4)).toBe("0.13");
    expect(price("0.123456", 50, true, 0)).toBe("0.12407");
  });

  it("integer prices are always legal", () => {
    expect(price("123456", 50, true, 0)).toBe("124073");
    expect(isLegalPerpPrice(parseDecimal("123456"), 0)).toBe(true);
    expect(isLegalPerpPrice(parseDecimal("1234.56"), 0)).toBe(false);
  });

  it("every produced price is legal and never beyond the cap", () => {
    for (const mid of ["0.000123", "0.5", "1.23456", "45.6789", "250.125", "9999.95", "31415.9"]) {
      for (const sz of [0, 1, 2, 3, 4]) {
        for (const isBuy of [true, false]) {
          const result = closeLimitPrice(parseDecimal(mid), 50, isBuy, sz);
          if (!result) continue;
          expect(isLegalPerpPrice(result, sz)).toBe(true);
          const value = Number(renderDecimal(result));
          const m = Number(mid);
          if (isBuy) {
            expect(value).toBeLessThanOrEqual(m * 1.005 + 1e-12);
          } else {
            expect(value).toBeGreaterThanOrEqual(m * 0.995 - 1e-12);
          }
        }
      }
    }
  });

  it("wire strings carry no trailing zeros or exponent", () => {
    expect(renderDecimal(parseDecimal("1.50"))).toBe("1.5");
    expect(renderDecimal(parseDecimal("100.000"))).toBe("100");
    expect(renderDecimal(parseDecimal("0.0000001"))).toBe("0.0000001");
  });
});

describe("sizes, mids and assets", () => {
  it("size is |szi| floored to szDecimals", () => {
    expect(renderDecimal(closeSize("-1.2345", 2))).toBe("1.23");
    expect(renderDecimal(closeSize("3", 3))).toBe("3");
    expect(closeSize("0.0004", 3)).toBe(null);
  });

  it("mid is the exact average of best bid and ask", () => {
    expect(renderDecimal(midFromBook(book("100.1", "100.2")))).toBe("100.15");
    expect(midFromBook({ levels: [[], [{ px: "1" }]] })).toBe(null);
  });

  it("dex index is the raw perpDexs position", () => {
    expect(dexIndexOf([null, { name: "test" }, { name: "xyz" }], "xyz")).toBe(2);
    expect(dexIndexOf([null, { name: "test" }], "xyz")).toBe(null);
    expect(assetId(2, 7)).toBe(120007);
    expect(assetId(0, 7)).toBe(7);
  });

  it("resolves both bare and prefixed universe names", () => {
    const bare = resolveAssets({ universe: [{ name: "AAA", szDecimals: 1 }, { name: "NVDA", szDecimals: 3 }] }, "xyz", 1);
    expect(bare.get("xyz:NVDA")).toEqual({ asset: 110001, szDecimals: 3 });
    const prefixed = resolveAssets({ universe: [{ name: "xyz:NVDA", szDecimals: 3 }] }, "xyz", 1);
    expect(prefixed.get("xyz:NVDA")).toEqual({ asset: 110000, szDecimals: 3 });
  });

  it("filters positions to the universe and drops zero sizes", () => {
    const state = {
      assetPositions: [
        { position: { coin: "xyz:NVDA", szi: "1.5" } },
        { position: { coin: "xyz:TSLA", szi: "-2" } },
        { position: { coin: "xyz:GOLD", szi: "0.0" } },
      ],
    };
    expect(positionsFromClearinghouse(state).map((p) => p.coin)).toEqual(["xyz:NVDA", "xyz:TSLA"]);
    expect(positionsFromClearinghouse(state, ["xyz:TSLA"]).map((p) => p.coin)).toEqual(["xyz:TSLA"]);
  });
});

const assets = new Map([
  ["xyz:NVDA", { asset: 110000, szDecimals: 3 }],
  ["xyz:TSLA", { asset: 110001, szDecimals: 2 }],
]);
const books = new Map([
  ["xyz:NVDA", book("180.00", "180.10")],
  ["xyz:TSLA", book("400.0", "400.2")],
]);

describe("buildCloseAction", () => {
  it("builds one reduce-only IOC order action in canonical key order", () => {
    const { action, skipped } = buildCloseAction({
      positions: [
        { coin: "xyz:NVDA", szi: "1.5" },
        { coin: "xyz:TSLA", szi: "-2" },
        { coin: "xyz:MISSING", szi: "1" },
      ],
      assets,
      books,
      capBps: 50,
      dateKey: "2026-12-13",
      pass: 1,
      cloidOf: cloidFor,
    });
    expect(Object.keys(action)).toEqual(["type", "orders", "grouping"]);
    expect(action.orders[0]).toEqual({
      a: 110000,
      b: false,
      p: "179.15",
      s: "1.5",
      r: true,
      t: { limit: { tif: "Ioc" } },
      c: cloidFor("backstop|2026-12-13|xyz:NVDA|1"),
    });
    expect(Object.keys(action.orders[0])).toEqual(["a", "b", "p", "s", "r", "t", "c"]);
    expect(action.orders[1]).toMatchObject({ a: 110001, b: true, p: "402.1", s: "2", r: true });
    expect(skipped).toEqual([{ coin: "xyz:MISSING", reason: "unknown-asset" }]);
    expect(action.orders[0].c).toMatch(/^0x[0-9a-f]{32}$/);
    expect(() => assertCloseOnly(action)).not.toThrow();
  });

  it("returns no action when nothing can be priced", () => {
    const { action } = buildCloseAction({
      positions: [{ coin: "xyz:NVDA", szi: "1" }],
      assets,
      books: new Map(),
      capBps: 50,
      dateKey: "d",
      pass: 1,
      cloidOf: cloidFor,
    });
    expect(action).toBe(null);
  });
});

describe("close-only invariant", () => {
  it("the builder can only emit reduce-only IOC order actions, for any input", () => {
    let seed = 7;
    const rand = () => {
      seed = (seed * 1103515245 + 12345) % 2147483648;
      return seed / 2147483648;
    };
    let built = 0;
    for (let i = 0; i < 500; i += 1) {
      const positions = ["xyz:NVDA", "xyz:TSLA", "xyz:NOPE"]
        .filter(() => rand() > 0.3)
        .map((coin) => ({ coin, szi: ((rand() - 0.5) * 1000).toFixed(Math.floor(rand() * 5)) }));
      const midBase = (rand() * 5000 + 0.0001).toFixed(4);
      const randomBooks = new Map(positions.map((p) => [p.coin, book(midBase, (Number(midBase) * 1.001).toFixed(4))]));
      const { action } = buildCloseAction({
        positions,
        assets,
        books: randomBooks,
        capBps: Math.floor(rand() * 200),
        dateKey: "2026-12-13",
        pass: 1 + Math.floor(rand() * 5),
        cloidOf: cloidFor,
      });
      if (!action) continue;
      built += 1;
      expect(action.type).toBe("order");
      expect(action.orders.every((o) => o.r === true && o.t.limit.tif === "Ioc")).toBe(true);
      expect(() => assertCloseOnly(action)).not.toThrow();
    }
    expect(built).toBeGreaterThan(100);
  });

  const good = () => ({
    type: "order",
    orders: [{ a: 1, b: true, p: "1", s: "1", r: true, t: { limit: { tif: "Ioc" } }, c: "0x" + "ab".repeat(16) }],
    grouping: "na",
  });

  it.each([
    ["a non-order action", (a) => ({ type: "withdraw3", destination: "0x0", amount: "1" })],
    ["a cancel", () => ({ type: "cancel", cancels: [{ a: 1, o: 1 }] })],
    ["an updateLeverage", () => ({ type: "updateLeverage", asset: 1, isCross: true, leverage: 1 })],
    ["r false", (a) => ((a.orders[0].r = false), a)],
    ["r missing", (a) => (delete a.orders[0].r, a)],
    ["r truthy but not true", (a) => ((a.orders[0].r = 1), a)],
    ["a GTC order", (a) => ((a.orders[0].t = { limit: { tif: "Gtc" } }), a)],
    ["a trigger order", (a) => ((a.orders[0].t = { trigger: { isMarket: true, triggerPx: "1", tpsl: "sl" } }), a)],
    ["a builder fee", (a) => ({ ...a, builder: { b: "0x0", f: 1 } })],
    ["an empty order list", (a) => ((a.orders = []), a)],
    ["an extra order key", (a) => ((a.orders[0].x = 1), a)],
    ["null", () => null],
  ])("assertCloseOnly rejects %s", (_name, mutate) => {
    expect(() => assertCloseOnly(mutate(good()))).toThrow(/close-only invariant violated/);
  });
});
