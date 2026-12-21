import { expect, test } from "../support/guarded_test.mjs";
import { dispatch, visitRoute } from "../support/hyperopen.mjs";

const hour = 3_600_000;
const owner = "0x1234567890abcdef1234567890abcdef12345678";
const role = (page, value) => page.locator('[data-role="' + value + '"]');

async function expectSoftFill(chart, id) {
  const gradient = chart.locator("#" + id);
  await expect(gradient).toHaveAttribute("gradientUnits", "userSpaceOnUse");
  const stops = await gradient.locator("stop").evaluateAll(nodes =>
    nodes.map(node => Number(getComputedStyle(node).stopOpacity)));
  expect(stops).toHaveLength(2);
  expect(stops[0]).toBeGreaterThan(stops[1]);
  const area = chart.locator('path[fill="url(#' + id + ')"]');
  await expect(area).toHaveAttribute("d", /Z$/);
  await expect(area).toHaveCSS("pointer-events", "none");
}

async function fixtures(page, opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000) {
  const position = { coin: "BTC", szi: "1", entryPx: "95000", positionValue: "100000",
    liquidationPx: "85000", unrealizedPnl: "5000", markPx: "100000", returnOnEquity: "0.25",
    leverage: { type: "cross", value: 5 }, marginUsed: "20000", cumFunding: { sinceOpen: "18" } };
  const market = { key: "perp:BTC", coin: "BTC", base: "BTC", symbol: "BTC",
    "market-type": "perp", category: "crypto", mark: 100000, volume24h: 4200000000, openInterest: 1800000000 };
  await page.addInitScript(row => {
    window.localStorage.setItem("asset-selector-markets-cache", JSON.stringify({
      id: "asset-selector-markets-cache", version: 1, "saved-at-ms": Date.now(),
      rows: [row, {...row, key:"perp:ETH", coin:"ETH", base:"ETH", symbol:"ETH", mark:3500}]
    }));
  }, market);
  const queries = [];
  await page.routeWebSocket("wss://api.hyperliquid.xyz/ws", ws => {
    ws.onMessage(msg => {
      const payload = JSON.parse(msg);
      if (payload.method === "ping") ws.send(JSON.stringify({channel:"pong"}));
    });
  });
  await page.route("https://api.hyperliquid.xyz/info", async route => {
    const body = route.request().postDataJSON();
    let json = [];
    const context = { markPx: "100000", oraclePx: "99999", dayNtlVlm: "4200000000",
      prevDayPx: "98700", funding: "0.0001", openInterest: "18000" };
    if (body.type === "metaAndAssetCtxs") json = [
      {universe: [{name:"BTC", szDecimals:5, maxLeverage:40}, {name:"ETH", szDecimals:4, maxLeverage:25}]},
      [context, {...context, markPx:"3500", oraclePx:"3499"}]
    ];
    if (body.type === "spotMeta") json = {tokens: [], universe: []};
    if (body.type === "clearinghouseState") json = { time: Date.now(), assetPositions: [{position}] };
    if (body.type === "userFillsByTime" && body.aggregateByTime === false) {
      queries.push(body);
      json = [{tid:1, time:opened, coin:"BTC", startPosition:"0", sz:"1", px:"95000", side:"B", fee:"45", feeToken:"USDC"}];
    }
    if (body.type === "candleSnapshot") {
      const {startTime, endTime, interval} = body.req;
      const hourly = interval === "1h";
      if (hourly) queries.push(body);
      const step = hourly ? hour : 60000;
      if (body.req.coin === "BTC" && (hourly || interval === "1m")) {
        for (let t = startTime; t < endTime && json.length < 2500; t += step) {
          const i = (t-opened)/60000;
          const close = hourly ? 100000 + 1200 * Math.sin(t/hour) :
            95000 + (i < 155 ? -2500 * Math.sin(i/50) : 9000 * Math.sin((i-155)/30)) + 400 * Math.sin(i/6);
          json.push({t, T:t+step-1, s:"BTC", i:interval, o:String(close), c:String(close),
            h:String(i === 204 ? 107000 : close+100), l:String(i === 62 ? 91000 : close-100), v:"1", n:1});
        }
      }
    }
    await route.fulfill({ json });
  });
  await visitRoute(page, "/trade/BTC", {idleOptions:{quietMs:0}});
  return {position, queries};
}

async function startPosition(page, position) {
  await dispatch(page, [":actions/start-spectate-mode", owner]);
  await dispatch(page, [":actions/select-account-info-tab", ":positions"]);
  await page.evaluate(p => {
    const c = globalThis.cljs.core, store = globalThis.hyperopen.system.store;
    const k = c.keyword, path = (...args) => c.PersistentVector.fromArray(args.map(v => k(v)), true);
    const opts = c.PersistentArrayMap.fromArray([k("keywordize-keys"), true], true);
    const pulse = () => {
      const now = Date.now() - (window.stalePosition ? 20000 : 0);
      let state = c.deref(store);
      state = c.assoc_in(state, path("webdata2","clearinghouseState"),
        c.js__GT_clj({time:now, assetPositions:[{position:p}]},opts));
      state = c.assoc_in(state,path("websocket","health","transport","state"),k("connected"));
      state = c.assoc_in(state,path("account-info","loading"),false);
      state = c.assoc_in(state,path("account-info","error"),null);
      const atCoin = (...args) => c.conj(path(...args), "BTC");
      state = c.assoc_in(state,atCoin("active-assets","contexts"),
        c.js__GT_clj({coin:"BTC",mark:100000,oracle:99999,volume24h:4200000000,change24h:1300,
          change24hPct:1.32,openInterest:18000,fundingRate:0.01},opts));
      state = c.assoc_in(state,atCoin("market-observations","active-asset-ctx"),now);
      c.reset_BANG_(store,state);
    };
    pulse();
    window.setInterval(pulse, 500);
  }, position);
}

for (const width of [1440, 390]) {
  test("position analytics and EWMA at " + width + "px", async ({page}, info) => {
    const errors = [];
    page.on("pageerror", e => errors.push(e.message));
    await page.setViewportSize({width,height:width === 390 ? 844 : 960});
    const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
    await page.clock.setFixedTime(new Date(opened + 222 * 60000));
    const {position, queries} = await fixtures(page, opened);
    if (width === 390) await role(page,"trade-mobile-asset-details-toggle").click();
    const trigger = role(page,"market-volatility-trigger");
    await expect(trigger).toContainText("%", {timeout:15000});
    if (width === 1440) {
      await trigger.focus();
      await expect(role(page, "market-volatility-panel")).toBeVisible();
    }
    await trigger.click();
    const panel = role(page,"market-volatility-panel");
    await expect(panel).toBeVisible();
    await expect(panel).toContainText("Realized 30D");
    await expectSoftFill(panel, "market-volatility-fill");
    await page.screenshot({path:info.outputPath("volatility.png")});
    await panel.screenshot({path:info.outputPath("volatility-panel.png")});
    await page.keyboard.press("Escape");
    await expect(panel).toBeHidden();
    if (width === 390) {
      await expect(trigger).toBeFocused();
      await role(page,"trade-mobile-asset-details-toggle").click();
    }
    await startPosition(page,position);
    await expect(role(page,"positions-standard")).toHaveAttribute("aria-pressed","true");
    await role(page,"positions-risk").click();
    const row = role(page,"position-risk-row");
    await expect(row).toContainText("5,000", {timeout:16000});
    await expect(row).toContainText("7,000", {timeout:16000});
    await page.getByRole("button",{name:"BTC position details"}).click();
    const detail = role(page,"position-risk-detail");
    await expect(detail).toContainText("4,937");
    const chart = role(page,"risk-chart");
    await expect(chart).toBeVisible();
    await expectSoftFill(chart, "position-risk-gain");
    await expectSoftFill(chart, "position-risk-loss");
    await expect(chart.locator('path[stroke-dasharray="5 4"]').first()).toBeAttached();
    await role(page,"risk-reminder").click();
    await detail.getByRole("button",{name:"4h",exact:true}).click();
    await expect(detail).toContainText("Review in 18m");
    await expect(detail.getByRole("button", {name: "Close position details"})).toBeVisible();
    await expect(detail).toContainText("Cross · snapshot");
    await expect(detail).toContainText("58.3%");
    await expect(detail).toContainText("lower confidence");
    await expect(detail.getByRole("button", {name:"TP/SL"})).toHaveCount(0);
    await page.screenshot({path:info.outputPath("risk.png")});
    const plot = chart.getByRole("img");
    const bounds = await plot.boundingBox();
    const section = await detail.boundingBox();
    await page.screenshot({
      path:info.outputPath("pnl-panel.png"),
      clip:{x:section.x, y:section.y, width:bounds.x + bounds.width - section.x + 12,
            height:bounds.y + bounds.height - section.y}
    });
    await expect(page.getByRole("slider",{name:"Inspect trade history"})).toBeVisible();
    const slider = page.getByRole("slider",{name:"Inspect trade history"});
    await expect.poll(() => slider.evaluate(el => el.value === el.max)).toBe(true);
    await slider.press("ArrowLeft");
    await expect.poll(() => slider.evaluate(el => Number(el.value) < Number(el.max))).toBe(true);
    await plot.hover();
    await expect.poll(() => slider.evaluate(el => Number(el.value) / Number(el.max))).toBeLessThan(0.75);
    await detail.getByRole("button", {name:"Close position details"}).click();
    await expect(detail).toBeHidden();
    await role(page,"positions-standard").click();
    await expect(role(page,"position-risk-book")).toBeHidden();
    const preview = page.locator('[data-role="position-pnl-details"]:visible').first();
    if (width === 390) {
      await preview.click();
      await expect(page.getByRole("button", {name:"BTC position actions"})).toHaveAttribute("aria-expanded", "false");
    } else await preview.focus();
    await expect(page.getByRole("tooltip").filter({hasText:"Best"})).toBeVisible();
    expect(queries.some(q => q.aggregateByTime === false)).toBe(true);
    expect(errors).toEqual([]);
  });
}

async function showDetails(page) {
  await role(page, "positions-risk").click();
  await expect(role(page, "position-risk-row")).toContainText("3h 42m", {timeout:15000});
  await page.getByRole("button", {name:"BTC position details"}).click();
  return role(page, "position-risk-detail");
}

test("reminder recovery waits for fresh data and only alerts in one tab", async ({page, context}) => {
  test.setTimeout(120000);
  const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
  await page.clock.setFixedTime(new Date(opened + 222 * 60000));
  const {position} = await fixtures(page, opened);
  await startPosition(page, position);
  const detail = await showDetails(page);
  await role(page, "risk-reminder").click();
  await detail.getByRole("button", {name:"4h", exact:true}).click();
  await expect(detail).toContainText("Review in 18m");
  await expect.poll(() => page.evaluate(async () => {
    const idb = req => new Promise((resolve, reject) => {
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
    const db = await idb(indexedDB.open("hyperopen-position-risk"));
    const stores = ["marks", "trades"];
    const counts = await Promise.all(stores.map(s => idb(db.transaction(s).objectStore(s).count())));
    db.close();
    return counts;
  }), {timeout:10000}).toEqual([1, 1]);

  await page.evaluate(() => { window.stalePosition = true; });
  const second = await context.newPage();
  const tabs = [page, second];
  for (const tab of tabs) {
    await tab.clock.setFixedTime(new Date(opened + 252 * 60000));
    await tab.addInitScript(() => { window.stalePosition = true; });
    if (tab === page) await visitRoute(tab, "/trade/BTC", {idleOptions:{quietMs:0}});
    else await fixtures(tab, opened);
    await startPosition(tab, position);
    await role(tab,"positions-risk").click();
    const row = role(tab,"position-risk-row");
    await expect(row).toContainText("4h 12m", {timeout:15000});
    await expect(row).toContainText("Mark unavailable");
    await expect(row).not.toContainText("5,000");
    await tab.getByRole("button", {name:"BTC position details"}).click();
    await expect(role(tab,"position-risk-detail")).toContainText("Overdue by 12m");
    await expect(tab.getByText(/Review BTC/)).toHaveCount(0);
  }
  await Promise.all(tabs.map(tab => tab.evaluate(() => { window.stalePosition = false; })));
  for (const tab of tabs) await expect(role(tab, "position-risk-row")).toContainText("5,000");
  const delivered = async () => (await Promise.all(tabs.map(tab => tab.getByText(/Review BTC/).count())))
    .reduce((a,b) => a+b);
  await expect.poll(delivered).toBe(1);
  await role(page,"risk-reminder").click();
  await detail.getByRole("button", {name:"Clear", exact:true}).click();
  for (const tab of tabs) await expect(role(tab,"risk-reminder")).toHaveText("Set reminder");
  await second.close();
});

test("storage failures keep positions usable and require consent for a tab-only reminder", async ({page}) => {
  await page.addInitScript(() => {
    const open = IDBFactory.prototype.open;
    IDBFactory.prototype.open = function(name, ...args) {
      if (name === "hyperopen-position-risk") throw new DOMException("Full","QuotaExceededError");
      return open.call(this, name, ...args);
    };
  });
  const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
  await page.clock.setFixedTime(new Date(opened + 222 * 60000));
  const {position} = await fixtures(page, opened);
  await startPosition(page, position);
  const detail = await showDetails(page);
  await role(page, "risk-reminder").click();
  await expect(detail).toContainText("Storage unavailable");
  const notice = page.waitForEvent("dialog");
  await detail.getByRole("button", {name:"4h", exact:true}).click();
  const dialog = await notice;
  expect(dialog.message()).toContain("this tab only");
  await dialog.accept();
  await expect(detail).toContainText("Review in 18m");
  await expect(detail).toContainText("4,937");
  await role(page,"positions-standard").click();
  await expect(role(page,"position-risk-book")).toBeHidden();
});

test("market changes dismiss pinned volatility and never borrow another market's estimate", async ({page}) => {
  await page.setViewportSize({width:1440,height:960});
  const {queries} = await fixtures(page);
  const trigger = role(page, "market-volatility-trigger");
  const panel = role(page, "market-volatility-panel");
  await expect(trigger).toContainText("%", {timeout:15000});
  const firstValue = await trigger.innerText();
  const count = () => queries.filter(q => q.req?.coin === "BTC" && q.req.interval === "1h").length;
  const loads = count();
  await trigger.click();
  await expect(panel).toBeVisible();
  await page.mouse.click(200, 300);
  await expect(panel).toBeHidden();
  await trigger.click();
  await expect(panel).toBeVisible();
  await dispatch(page, [":actions/select-asset", "ETH"]);
  await expect(panel).toBeHidden();
  await expect(trigger).toHaveAccessibleName(/ETH volatility/);
  await expect(trigger).toContainText("—");
  await trigger.click();
  await expect(panel).toContainText("No completed hourly prices", {timeout:15000});
  await dispatch(page, [":actions/select-asset", "BTC"]);
  await expect(panel).toBeHidden();
  await expect(trigger).toHaveText(firstValue);
  expect(count()).toBe(loads);
});
