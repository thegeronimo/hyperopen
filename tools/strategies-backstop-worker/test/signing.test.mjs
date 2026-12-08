import { describe, expect, it } from "vitest";
import { bytesToHex, connectionId, signL1Action } from "../src/signing.mjs";

const SDK_KEY = "0x0123456789012345678901234567890123456789012345678901234567890123";
const sdkVectorsSource = "hyperliquid-python-sdk tests/signing_test.py (master, fetched 2026-12-08)";

function expectSignature(actual, expected) {
  expect(BigInt(actual.r)).toBe(BigInt(expected.r));
  expect(BigInt(actual.s)).toBe(BigInt(expected.s));
  expect(actual.v).toBe(expected.v);
  expect(actual.r).toMatch(/^0x[0-9a-f]{64}$/);
  expect(actual.s).toMatch(/^0x[0-9a-f]{64}$/);
}

const dummyAction = () => ({ type: "dummy", num: 100000000000 });
const gtcOrder = (extra = {}) => ({
  type: "order",
  orders: [{ a: 1, b: true, p: "100", s: "100", r: false, t: { limit: { tif: "Gtc" } }, ...extra }],
  grouping: "na",
});

describe(`L1 signing reproduces ${sdkVectorsSource}`, () => {
  it("test_phantom_agent_creation_matches_production", () => {
    const action = {
      type: "order",
      orders: [{ a: 4, b: true, p: "1670.1", s: "0.0147", r: false, t: { limit: { tif: "Ioc" } } }],
      grouping: "na",
    };
    expect(bytesToHex(connectionId(action, 1677777606040))).toBe(
      "0x0fcbeda5ae3c4950a548021552a4fea2226858c4453571bf3f24ba017eac2908",
    );
  });

  it("test_l1_action_signing_matches", () => {
    expectSignature(signL1Action(dummyAction(), 0, SDK_KEY, { isMainnet: true }), {
      r: "0x53749d5b30552aeb2fca34b530185976545bb22d0b3ce6f62e31be961a59298",
      s: "0x755c40ba9bf05223521753995abb2f73ab3229be8ec921f350cb447e384d8ed8",
      v: 27,
    });
    expectSignature(signL1Action(dummyAction(), 0, SDK_KEY, { isMainnet: false }), {
      r: "0x542af61ef1f429707e3c76c5293c80d01f74ef853e34b76efffcb57e574f9510",
      s: "0x17b8b32f086e8cdede991f1e2c529f5dd5297cbe8128500e00cbaf766204a613",
      v: 28,
    });
  });

  it("test_l1_action_signing_order_matches", () => {
    expectSignature(signL1Action(gtcOrder(), 0, SDK_KEY, { isMainnet: true }), {
      r: "0xd65369825a9df5d80099e513cce430311d7d26ddf477f5b3a33d2806b100d78e",
      s: "0x2b54116ff64054968aa237c20ca9ff68000f977c93289157748a3162b6ea940e",
      v: 28,
    });
    expectSignature(signL1Action(gtcOrder(), 0, SDK_KEY, { isMainnet: false }), {
      r: "0x82b2ba28e76b3d761093aaded1b1cdad4960b3af30212b343fb2e6cdfa4e3d54",
      s: "0x6b53878fc99d26047f4d7e8c90eb98955a109f44209163f52d8dc4278cbbd9f5",
      v: 27,
    });
  });

  it("test_l1_action_signing_order_with_cloid_matches", () => {
    const action = gtcOrder({ c: "0x00000000000000000000000000000001" });
    expectSignature(signL1Action(action, 0, SDK_KEY, { isMainnet: true }), {
      r: "0x41ae18e8239a56cacbc5dad94d45d0b747e5da11ad564077fcac71277a946e3",
      s: "0x3c61f667e747404fe7eea8f90ab0e76cc12ce60270438b2058324681a00116da",
      v: 27,
    });
    expectSignature(signL1Action(action, 0, SDK_KEY, { isMainnet: false }), {
      r: "0xeba0664bed2676fc4e5a743bf89e5c7501aa6d870bdb9446e122c9466c5cd16d",
      s: "0x7f3e74825c9114bc59086f1eebea2928c190fdfbfde144827cb02b85bbe90988",
      v: 28,
    });
  });

  it("test_l1_action_signing_matches_with_vault", () => {
    const vaultAddress = "0x1719884eb866cb12b2287399b15f7db5e7d775ea";
    expectSignature(signL1Action(dummyAction(), 0, SDK_KEY, { vaultAddress, isMainnet: true }), {
      r: "0x3c548db75e479f8012acf3000ca3a6b05606bc2ec0c29c50c515066a326239",
      s: "0x4d402be7396ce74fbba3795769cda45aec00dc3125a984f2a9f23177b190da2c",
      v: 28,
    });
    expectSignature(signL1Action(dummyAction(), 0, SDK_KEY, { vaultAddress, isMainnet: false }), {
      r: "0xe281d2fb5c6e25ca01601f878e4d69c965bb598b88fac58e475dd1f5e56c362b",
      s: "0x7ddad27e9a238d045c035bc606349d075d5c5cd00a6cd1da23ab5c39d4ef0f60",
      v: 27,
    });
  });

  it("test_l1_action_signing_tpsl_order_matches", () => {
    const action = {
      type: "order",
      orders: [
        { a: 1, b: true, p: "100", s: "100", r: false, t: { trigger: { isMarket: true, triggerPx: "103", tpsl: "sl" } } },
      ],
      grouping: "na",
    };
    expectSignature(signL1Action(action, 0, SDK_KEY, { isMainnet: true }), {
      r: "0x98343f2b5ae8e26bb2587daad3863bc70d8792b09af1841b6fdd530a2065a3f9",
      s: "0x6b5bb6bb0633b710aa22b721dd9dee6d083646a5f8e581a20b545be6c1feb405",
      v: 27,
    });
    expectSignature(signL1Action(action, 0, SDK_KEY, { isMainnet: false }), {
      r: "0x971c554d917c44e0e1b6cc45d8f9404f32172a9d3b3566262347d0302896a2e4",
      s: "0x206257b104788f80450f8e786c329daa589aa0b32ba96948201ae556d5637eac",
      v: 28,
    });
  });
});

describe("connection id matches the app's hl_signing parity vectors", () => {
  it("order without vault or expiresAfter", () => {
    const action = {
      type: "order",
      orders: [{ a: 0, b: true, p: "100", s: "0.1", r: false, t: { limit: { tif: "Gtc" } } }],
      grouping: "na",
    };
    expect(bytesToHex(connectionId(action, 1700000000123))).toBe(
      "0xd7567be22b72cdf306bcd6dee16555ed17e5f49ff477f59cb0ed032d283fa064",
    );
  });

  it("with vault and expiresAfter", () => {
    const action = { type: "cancel", cancels: [{ a: 0, o: 12345678 }] };
    const cid = connectionId(action, 1700001234567, {
      vaultAddress: "0x1234567890abcdef1234567890abcdef12345678",
      expiresAfter: 1700002234567,
    });
    expect(bytesToHex(cid)).toBe("0x18a9dfb8109ee9401dd124caf447c474138e558b5b6759b5df096f1a8bdee2dd");
  });

  it("cancel with a large oid", () => {
    const action = { type: "cancel", cancels: [{ a: 5, o: 317776454141 }] };
    expect(bytesToHex(connectionId(action, 1770824619171))).toBe(
      "0x4b3f03be6a802e9484c28b9ca31353e7e097059fa40f46f243f531ebf44fd57c",
    );
  });
});
