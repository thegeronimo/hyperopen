import { expect, test } from "../support/guarded_test.mjs";
import { debugCall, dispatch, visitRoute, waitForIdle } from "../support/hyperopen.mjs";
import {
  clearinghouseState,
  hyperCoreInfoFixture,
  routeHyperCoreAccountStreams,
  routeHyperCoreInfo,
  spotBalance
} from "../support/hyperevm_fixtures.mjs";
import { restingOrder } from "../support/outcome_markets_world.mjs";
import { installWsSimulator } from "../support/ws_simulator.mjs";

const OWNER = "0x1234567890abcdef1234567890abcdef12345678";
const SUBACCOUNT = "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd";
const VAULT = "0x3333333333333333333333333333333333333333";
const VALIDATOR = "0x5555555555555555555555555555555555555555";
const AGENT = "0x9999999999999999999999999999999999999999";
const DAY = 24 * 60 * 60 * 1000;

const role = (page, name) => page.locator(`[data-role='${name}']`);
const successNotice = (page) => page.locator("[data-role='global-toast'][data-toast-kind='success']").first();

const reserve = (price) => ({
  borrowYearlyRate: "0.05",
  supplyYearlyRate: "0.04",
  balance: "1000000",
  utilization: "0.5",
  oraclePx: price,
  ltv: "0.5",
  totalSupplied: "1000000",
  totalBorrowed: "100"
});

function vaultDetails() {
  const history = [40, 20, 1].map((days, i) => [Date.now() - days * DAY, `${1000 + i * 100}.0`]);
  const range = { accountValueHistory: history, pnlHistory: history, vlm: "0.0" };
  return {
    name: "Alpha Vault",
    vaultAddress: VAULT,
    leader: SUBACCOUNT,
    description: "",
    tvl: "1000000.0",
    apr: "0.1",
    portfolio: ["day", "week", "month", "allTime"].map((name) => [name, range]),
    followers: [],
    relationship: { type: "normal" },
    allowDeposits: true,
    alwaysCloseOnWithdraw: false,
    followerState: {
      user: OWNER,
      vaultEquity: "500.0",
      pnl: "0",
      allTimePnl: "0",
      daysFollowing: 100,
      vaultEntryTime: 1,
      lockupUntil: null
    }
  };
}

function reads() {
  const uptime = { uptimeFraction: "1.0", predictedApr: "0.02", nSamples: 10 };
  return {
    allBorrowLendReserveStates: [[0, reserve("1.0")], [150, reserve("40.0")]],
    borrowLendUserState: {
      tokenToState: [[0, { supply: { basis: "500", value: "500" }, borrow: { basis: "0", value: "0" } }]],
      health: "healthy",
      healthFactor: "2"
    },
    userBorrowLendInterest: [],
    vaultDetails: vaultDetails(),
    userVaultEquities: [{ vaultAddress: VAULT, equity: "500.0", lockedUntilTimestamp: 1 }],
    validatorSummaries: [{
      validator: VALIDATOR,
      signer: VALIDATOR,
      name: "Validator",
      description: "",
      nRecentBlocks: 10,
      stake: 1000000000,
      isJailed: false,
      unjailableAfter: null,
      isActive: true,
      commission: "0.05",
      stats: ["day", "week", "month"].map((name) => [name, uptime])
    }],
    delegatorSummary: {
      delegated: "10.0",
      undelegated: "20.0",
      totalPendingWithdrawal: "0.0",
      nPendingWithdrawals: 0
    },
    delegations: [{ validator: VALIDATOR, amount: "10.0", lockedUntilTimestamp: 1 }],
    delegatorRewards: [],
    delegatorHistory: []
  };
}

async function routeReads(page) {
  const answers = reads();
  await page.route("https://api.hyperliquid.xyz/info", async (route) => {
    let request = null;
    try {
      request = route.request().postDataJSON();
    } catch {
      request = null;
    }
    if (!request || !Object.hasOwn(answers, request.type)) {
      await route.fallback();
      return;
    }
    await route.fulfill({
      status: 200,
      contentType: "application/json",
      body: JSON.stringify(answers[request.type])
    });
  });
  await page.route(/stats-data.*vaults|vaultSummaries/, (route) =>
    route.fulfill({ status: 200, contentType: "application/json", body: "[]" })
  );
}

async function enableTrading(page) {
  await page.evaluate(
    ({ owner, agent }) => {
      const c = globalThis.cljs.core;
      const store = globalThis.hyperopen.system.store;
      const approvedAt = 1700000000000;
      localStorage.setItem("hyperopen:agent-storage-mode:v1", "local");
      localStorage.setItem("hyperopen:agent-local-protection-mode:v1", "plain");
      localStorage.setItem(
        `hyperopen:agent-session:v1:${owner}`,
        JSON.stringify({
          "agent-address": agent,
          "private-key": `0x${"11".repeat(32)}`,
          "last-approved-at": approvedAt,
          "nonce-cursor": approvedAt
        })
      );
      const values = {
        status: c.keyword("ready"),
        "storage-mode": c.keyword("local"),
        "local-protection-mode": c.keyword("plain"),
        "passkey-supported?": false,
        "agent-address": agent,
        "last-approved-at": approvedAt,
        "nonce-cursor": approvedAt,
        error: null,
        "recovery-modal-open?": false
      };
      const next = Object.entries(values).reduce(
        (state, [name, value]) =>
          c.assoc_in(
            state,
            c.PersistentVector.fromArray(["wallet", "agent", name].map((part) => c.keyword(part)), true),
            value
          ),
        c.deref(store)
      );
      c.reset_BANG_(store, next);
    },
    { owner: OWNER, agent: AGENT }
  );
}

async function countWalletPrompts(page) {
  await page.evaluate(() => {
    const wallet = globalThis.ethereum;
    const request = wallet.request.bind(wallet);
    globalThis.walletPrompts = 0;
    wallet.request = (call) => {
      if (/signTypedData/.test(call?.method ?? "")) {
        globalThis.walletPrompts += 1;
      }
      return request(call);
    };
  });
}

const walletPrompts = (page) => page.evaluate(() => globalThis.walletPrompts);

async function setupAccount(page, route, answers, { positions = [], orders = null } = {}) {
  const info = hyperCoreInfoFixture();
  info.spotStates[OWNER] = { balances: [spotBalance("USDC", "12000"), spotBalance("HYPE", "50")] };
  info.clearinghouseStates[OWNER] = { ...clearinghouseState("5000.0"), assetPositions: positions };
  info.userRoles[OWNER] = { role: "user" };
  info.userAbstractions[OWNER] = "default";
  info.subAccounts[OWNER] = [{
    name: "first",
    master: OWNER,
    subAccountUser: SUBACCOUNT,
    clearinghouseState: clearinghouseState("300.0"),
    spotState: { balances: [] }
  }];
  if (orders) {
    info.userReads.frontendOpenOrders = orders;
    const streams = await installWsSimulator(page, { address: OWNER });
    streams.state.orders = orders;
  } else {
    await routeHyperCoreAccountStreams(page);
  }
  await routeHyperCoreInfo(page, info);
  await routeReads(page);
  await visitRoute(page, route);
  await debugCall(page, "installWalletSimulator", {
    accounts: [OWNER],
    requestAccounts: [OWNER],
    chainId: "0xa4b1",
    typedDataSignature: `0x${"a".repeat(64)}${"b".repeat(64)}1c`
  });
  await countWalletPrompts(page);
  await debugCall(page, "installExchangeSimulator", {
    signedActions: {
      scheduleCancel: { responses: Array.from({ length: 20 }, () => ok()) },
      default: { responses: answers }
    }
  });
  await debugCall(page, "setWalletConnectedHandlerMode", "suppress");
  await dispatch(page, [":actions/connect-wallet"]);
  await enableTrading(page);
  await waitForIdle(page, { quietMs: 250, timeoutMs: 8_000, pollMs: 50 });
}

const ok = (delayMs = 0) => ({ status: "ok", response: { type: "default" }, delayMs });
const lost = () => ({ rejectMessage: "Failed to fetch" });
const resting = (delayMs) => ({
  status: "ok",
  response: { type: "order", data: { statuses: [{ resting: { oid: 77 } }] } },
  delayMs
});

const DIALOGS = {
  "Earn supply": {
    route: "/earn",
    type: "borrowLend",
    load: [":actions/load-borrow-lend"],
    open: (page) => dispatch(page, [":actions/open-borrow-lend-modal", ":supply", 0]),
    close: [":actions/close-borrow-lend-modal"],
    amount: (page) => role(page, "earn-modal-amount"),
    button: (page) => role(page, "earn-modal-submit")
  },
  "subaccount transfer": {
    route: "/subAccounts",
    type: "subAccountTransfer",
    load: [":actions/load-subaccounts-route", "/subAccounts"],
    open: (page) => role(page, `subaccounts-transfer-${SUBACCOUNT}`).first().click(),
    close: [":actions/cancel-transfer-subaccount"],
    amount: (page) => role(page, `subaccounts-transfer-amount-${SUBACCOUNT}`),
    button: (page) => role(page, `subaccounts-transfer-submit-${SUBACCOUNT}`)
  },
  "vault deposit": {
    route: `/vaults/${VAULT}`,
    type: "vaultTransfer",
    open: (page) => dispatch(page, [":actions/open-vault-transfer-modal", VAULT, ":deposit"]),
    close: [":actions/close-vault-transfer-modal"],
    amount: (page) => role(page, "vault-transfer-amount-input"),
    button: (page) => role(page, "vault-transfer-submit")
  },
  "transfer to staking": {
    route: "/staking",
    type: "cDeposit",
    load: [":actions/load-staking"],
    open: async (page) => {
      await role(page, "staking-action-transfer-button").click();
      await expect(role(page, "staking-action-popover")).toContainText("20.00000000 HYPE");
    },
    close: [":actions/close-staking-action-popover"],
    amount: (page) => role(page, "staking-action-popover").locator("input").first(),
    button: (page) =>
      role(page, "staking-action-popover")
        .locator("button")
        .filter({ hasText: /^(Transfer|Confirm|Submit|Deposit)/i })
        .last()
  },
  "perps to spot": {
    route: "/trade",
    type: "usdClassTransfer",
    open: (page) => dispatch(page, [":actions/open-funding-transfer-modal"]),
    close: [":actions/close-funding-modal"],
    amount: (page) => role(page, "funding-transfer-amount-input"),
    button: (page) => role(page, "funding-transfer-submit")
  },
  withdrawal: {
    route: "/trade",
    type: "withdraw3",
    open: async (page) => {
      await dispatch(page, [":actions/open-funding-withdraw-modal"]);
      const assets = role(page, "funding-withdraw-asset-list");
      const details = role(page, "funding-withdraw-detail-step");
      await expect(assets.or(details).first()).toBeVisible();
      if (await assets.count()) {
        await assets.locator("button").filter({ hasText: "USDC" }).first().click();
      }
    },
    close: [":actions/close-funding-modal"],
    amount: (page) => role(page, "funding-withdraw-amount-input"),
    button: (page) =>
      role(page, "funding-withdraw-detail-step").locator("button").filter({ hasText: /withdraw/i }).last()
  }
};

async function posts(page, type) {
  const snapshot = await debugCall(page, "exchangeSimulatorSnapshot");
  return (snapshot?.calls ?? [])
    .map((call) => call?.request)
    .filter((request) => request?.action?.type === type);
}

/**
 * How many different requests the exchange got. It tells them apart by their nonce, so
 * the same request posted again counts once and does nothing.
 */
const requests = async (page, type) => new Set((await posts(page, type)).map(({ nonce }) => nonce)).size;

async function openDialog(page, dialog, answers) {
  await setupAccount(page, dialog.route, answers);
  if (dialog.load) {
    await dispatch(page, dialog.load);
    await waitForIdle(page, { quietMs: 250, timeoutMs: 8_000, pollMs: 50 });
  }
  await dialog.open(page);
  await dialog.amount(page).fill("10");
  await expect(dialog.button(page)).toBeEnabled();
}

for (const [name, dialog] of Object.entries(DIALOGS)) {
  test(`${name}: a double click and a reopened dialog send one request @regression`, async ({ page }) => {
    await openDialog(page, dialog, Array.from({ length: 4 }, () => ok(2500)));

    await dialog.button(page).evaluate((button) => {
      button.click();
      button.click();
    });
    await expect.poll(() => requests(page, dialog.type)).toBe(1);
    expect(await walletPrompts(page)).toBeLessThanOrEqual(1);

    await dispatch(page, dialog.close);
    await expect(dialog.amount(page)).toHaveCount(0);
    await dialog.open(page);
    if (await dialog.amount(page).isEnabled()) {
      await dialog.amount(page).fill("10");
    }
    await dialog.button(page).evaluate((button) => button.click());
    await expect(successNotice(page), "the first request is answered").toBeVisible();
    expect(await requests(page, dialog.type)).toBe(1);
  });

  test(`${name}: a lost answer is asked for again with the same request @regression`, async ({ page }) => {
    await openDialog(page, dialog, [lost(), lost(), ...Array.from({ length: 4 }, () => ok())]);

    await dialog.button(page).click();
    await dialog.button(page).evaluate((button) => button.click(), null, { timeout: 500 }).catch(() => {});
    await expect.poll(async () => (await posts(page, dialog.type)).length, { timeout: 15_000 }).toBe(3);
    expect(await requests(page, dialog.type)).toBe(1);
  });
}

test("USDC deposit: a double click and a reopened dialog ask the wallet for one transaction @regression", async ({ page }) => {
  const deposit = {
    route: "/trade",
    open: async () => {
      await dispatch(page, [":actions/open-funding-deposit-modal"]);
      await dispatch(page, [":actions/select-funding-deposit-asset", "usdc"]);
    },
    amount: () => page.locator("#funding-deposit-amount-input"),
    button: () =>
      role(page, "funding-deposit-amount-step").locator("button").filter({ hasText: /^Deposit/ }).last()
  };
  const transactions = async () => {
    const { transactions: sent } = await debugCall(page, "walletSimulatorSnapshot");
    return sent.length;
  };
  await openDialog(page, deposit, []);

  await deposit.button().evaluate((button) => {
    button.click();
    button.click();
  });
  await expect.poll(transactions).toBe(1);

  await dispatch(page, [":actions/close-funding-modal"]);
  await expect(deposit.amount()).toHaveCount(0);
  await deposit.open();
  await deposit.amount().fill("10");
  await deposit.button().click();
  await expect(role(page, "funding-modal")).toContainText("Your last deposit is not finished.");
  expect(await transactions()).toBe(1);
});

const SHORT_POSITION = {
  type: "oneWay",
  position: {
    coin: "BTC",
    szi: "-0.02",
    entryPx: "50000.0",
    positionValue: "1000.0",
    unrealizedPnl: "0.0",
    returnOnEquity: "0.0",
    liquidationPx: "250000.0",
    marginUsed: "100.0",
    maxLeverage: 40,
    leverage: { type: "cross", value: 10 },
    cumFunding: { allTime: "0.0", sinceOpen: "0.0", sinceChange: "0.0" }
  }
};

const orderNotice = (page) => page.getByText("Order submitted").first();

/**
 * Repeats `press` until the notice about the first request shows, and thirty times more.
 * Then it waits until everything that this may have started is over.
 */
async function pressOn(page, notice, press) {
  for (let more = 30; more > 0; ) {
    await press();
    if (await notice.isVisible()) {
      more -= 1;
    }
  }
  await waitForIdle(page, { quietMs: 1_000, timeoutMs: 2_500, pollMs: 50 });
}

async function holdEnter(page, button, notice) {
  await button.focus();
  await pressOn(page, notice, () => page.keyboard.down("Enter"));
  await page.keyboard.up("Enter");
}

test("subaccount transfer: a held Enter key sends one request @regression", async ({ page }) => {
  const dialog = DIALOGS["subaccount transfer"];
  await openDialog(page, dialog, Array.from({ length: 200 }, () => ok(300)));

  await holdEnter(page, dialog.button(page), successNotice(page));
  expect(await requests(page, dialog.type)).toBe(1);
});

test("closing a position: a held Enter key sends one order @regression", async ({ page }) => {
  await setupAccount(page, "/trade", Array.from({ length: 200 }, () => resting(300)), {
    positions: [SHORT_POSITION]
  });
  await dispatch(page, [":actions/select-account-info-tab", ":positions"]);
  await page.locator("[data-position-reduce-trigger='true']").first().click();
  const close = page.locator("[data-position-reduce-surface='true'] button").filter({ hasText: "Close Short" });
  await expect(close).toBeEnabled();

  await holdEnter(page, close, orderNotice(page));
  expect(await requests(page, "order")).toBe(1);
});

test("open orders: a held Enter key cancels one order @regression", async ({ page }) => {
  const orders = Array.from({ length: 6 }, (_, i) => restingOrder("BTC", { px: 10_000 + i, oid: 100 + i }));
  const cancelled = { status: "ok", response: { type: "cancel", data: { statuses: ["success"] } }, delayMs: 300 };
  await setupAccount(page, "/trade", Array.from({ length: 200 }, () => cancelled), { orders });
  await dispatch(page, [":actions/select-account-info-tab", ":open-orders"]);
  const buttons = page.getByRole("button", { name: "Cancel", exact: true });
  await expect(buttons).toHaveCount(orders.length);

  await holdEnter(page, buttons.nth(1), page.getByText(/^Order canceled/).first());
  expect(await requests(page, "cancel")).toBe(1);
  await expect(buttons).toHaveCount(orders.length - 1);
});

async function fillTicket(page, price) {
  await dispatch(page, [":actions/select-order-entry-mode", ":limit"]);
  await dispatch(page, [":actions/set-order-size-input-mode", ":base"]);
  await dispatch(page, [":actions/update-order-form", [":price"], price]);
  await dispatch(page, [":actions/set-order-size-display", "1"]);
  const button = page.locator("[data-parity-id='trade-submit-order-button']");
  await expect(button).toBeEnabled();
  return button;
}

test("ticket: clicking on until after the answer sends one order @regression", async ({ page }) => {
  await setupAccount(page, "/trade", Array.from({ length: 200 }, () => resting(300)));
  const button = await fillTicket(page, "100");

  const box = await button.boundingBox();
  await pressOn(page, orderNotice(page), () =>
    page.mouse.click(box.x + box.width / 2, box.y + box.height / 2)
  );
  expect(await requests(page, "order")).toBe(1);
});

test("ticket: an order at another price goes out right after the answer @regression", async ({ page }) => {
  await setupAccount(page, "/trade", Array.from({ length: 200 }, () => resting(300)));
  const button = await fillTicket(page, "100");
  const prices = async () => {
    const orders = await posts(page, "order");
    return orders.map(({ action }) => action.orders[0].p);
  };

  const pressedAfterMs = await button.evaluate(async (first) => {
    const submitButton = () => document.querySelector("[data-parity-id='trade-submit-order-button']");
    const priceInput = () => document.querySelector("input[aria-label^='Price (']");
    const until = async (condition) => {
      while (!condition()) {
        await new Promise(requestAnimationFrame);
      }
    };
    first.click();
    await until(() => submitButton().disabled);
    await until(() => !submitButton().disabled);
    const answeredAt = performance.now();
    submitButton().click();
    globalThis.HYPEROPEN_DEBUG.dispatch([":actions/update-order-form", [":price"], "101"]);
    await until(() => priceInput().value === "101");
    submitButton().click();
    return performance.now() - answeredAt;
  });
  expect(pressedAfterMs, "both presses follow on the answer").toBeLessThan(500);
  await expect.poll(prices).toEqual(["100", "101"]);
});

const signedRequests = async (page) =>
  ((await debugCall(page, "exchangeSimulatorSnapshot"))?.calls ?? [])
    .map((call) => call?.request)
    .filter((request) => request?.action);

async function selectAccount(page, address) {
  await dispatch(page, address ? [":actions/select-subaccount", address] : [":actions/select-master-account"]);
  await waitForIdle(page, { quietMs: 250, timeoutMs: 8_000, pollMs: 50 });
}

const MAIN_ACCOUNT_ONLY = {
  send: {
    route: "/trade",
    open: (page) => {
      const context = { token: "USDC", symbol: "USDC", "max-amount": 100, "max-display": "100", "max-input": "100" };
      return dispatch(page, [":actions/open-funding-send-modal", context]);
    },
    close: [":actions/close-funding-modal"],
    fill: async (page) => {
      await role(page, "funding-send-destination-input").fill(VALIDATOR);
      await role(page, "funding-send-amount-input").fill("10");
    },
    dialog: "funding-modal",
    button: (page) => role(page, "funding-send-step").getByRole("button", { name: "Send", exact: true }),
    type: "sendAsset"
  },
  withdrawal: {
    ...DIALOGS.withdrawal,
    fill: (page) => DIALOGS.withdrawal.amount(page).fill("10"),
    dialog: "funding-modal"
  },
  "vault deposit": {
    ...DIALOGS["vault deposit"],
    fill: (page) => DIALOGS["vault deposit"].amount(page).fill("10"),
    dialog: "vault-transfer-modal"
  }
};

for (const [name, dialog] of Object.entries(MAIN_ACCOUNT_ONLY)) {
  test(`${name}: a selected subaccount is told to switch and nothing is sent @regression`, async ({ page }) => {
    await setupAccount(page, dialog.route, Array.from({ length: 4 }, () => ok()));
    await dispatch(page, [":actions/load-subaccounts-route", "/subAccounts"]);
    await waitForIdle(page, { quietMs: 250, timeoutMs: 8_000, pollMs: 50 });
    await selectAccount(page, SUBACCOUNT);

    await dialog.open(page);
    await expect(role(page, dialog.dialog)).toContainText("Switch to your main account");
    await dialog.fill(page);
    await expect(role(page, dialog.dialog)).toContainText("Switch to your main account");
    await expect(dialog.button(page)).toBeDisabled();
    await dialog.button(page).evaluate((button) => {
      button.disabled = false;
      button.click();
    });
    await expect(role(page, dialog.dialog)).toContainText("Switch to your main account");
    expect(await requests(page, dialog.type)).toBe(0);
    expect(await walletPrompts(page)).toBe(0);

    await dispatch(page, dialog.close);
    await selectAccount(page, null);
    await dialog.open(page);
    await dialog.fill(page);
    await expect(role(page, dialog.dialog)).not.toContainText("Switch to your main account");
    await expect(dialog.button(page)).toBeEnabled();
    await dialog.button(page).click();
    await expect.poll(() => requests(page, dialog.type)).toBe(1);
  });
}

/** Holds back the timers of half a minute, until `halfMinute` lets them ring. */
async function holdHalfMinuteTimers(page) {
  await page.addInitScript(() => {
    const later = globalThis.setTimeout.bind(globalThis);
    const cancel = globalThis.clearTimeout.bind(globalThis);
    const held = new Map();
    let lastId = 0;
    globalThis.setTimeout = (f, ms, ...args) => {
      if (ms !== 30_000) return later(f, ms, ...args);
      lastId -= 1;
      held.set(lastId, () => f(...args));
      return lastId;
    };
    globalThis.clearTimeout = (id) => (held.delete(id) ? undefined : cancel(id));
    globalThis.halfMinute = () => {
      const due = [...held.values()];
      held.clear();
      due.forEach((ring) => ring());
    };
  });
}

test("open order safety: the account that was left is renewed too @regression", async ({ page }) => {
  await holdHalfMinuteTimers(page);
  await setupAccount(page, "/trade", Array.from({ length: 4 }, () => ok()));
  await dispatch(page, [":actions/load-subaccounts-route", "/subAccounts"]);
  await waitForIdle(page, { quietMs: 250, timeoutMs: 8_000, pollMs: 50 });
  const all = async () =>
    (await signedRequests(page))
      .filter(({ action }) => action.type === "scheduleCancel")
      .map(({ action, vaultAddress }) => `${vaultAddress ?? "main"} ${action.time ? "set" : "cleared"}`);
  const expectSent = async (step, expected) => {
    const seen = (await all()).length;
    const sent = async () => (await all()).slice(seen).sort();
    await step();
    await expect.poll(sent).toEqual(expected);
    await waitForIdle(page, { quietMs: 500, timeoutMs: 1_500, pollMs: 50 });
    expect(await sent()).toEqual(expected);
  };
  const halfMinute = () => page.evaluate(() => globalThis.halfMinute());
  const both = (what) => [`${SUBACCOUNT} ${what}`, `main ${what}`];

  const setMode = (mode) => () => dispatch(page, [":actions/set-open-order-safety-mode", mode]);

  await expectSent(setMode("strict"), ["main set"]);
  await expectSent(() => dispatch(page, [":actions/select-subaccount", SUBACCOUNT]), both("set"));
  await expectSent(halfMinute, both("set"));
  await expectSent(halfMinute, both("set"));
  await expectSent(setMode("off"), both("cleared"));
  await expectSent(halfMinute, []);
});
