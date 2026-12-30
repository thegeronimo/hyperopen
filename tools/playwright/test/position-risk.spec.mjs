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

async function expectResponsivePlot(chart) {
  await expect(role(chart,"risk-curve")).toBeVisible();
  const layout = await chart.evaluate(node => {
    const rect = element => element.getBoundingClientRect();
    const svg = node.querySelector('svg[role="img"]');
    const slider = rect(node.querySelector('input[type="range"]'));
    const cursor = rect(node.querySelector('[data-role="risk-cursor"]'));
    const curve = node.querySelector('[data-role="risk-curve"]');
    const plot = rect(curve);
    const path = rect(curve.querySelector('path[fill^="url"]'));
    const text = [...svg.querySelectorAll("text")].filter(el => rect(el).width > 0);
    return {
      unused: rect(node).width - path.width,
      left: plot.left - slider.left,
      right: slider.right - plot.right,
      cursorRatio: cursor.width / cursor.height,
      fits: text.every(el => rect(el).left >= rect(node).left - 1 && rect(el).right <= rect(node).right + 1),
      labels: text.filter(el => /^\d{4}-/.test(el.textContent)).length
    };
  });
  expect(layout.unused).toBeLessThan(100);
  expect(layout.left).toBeCloseTo(8, 0);
  expect(layout.right).toBeCloseTo(8, 0);
  expect(layout.cursorRatio).toBeCloseTo(1, 2);
  expect(layout.fits).toBe(true);
  return layout;
}

async function fixtures(page, opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000, deltaOne = false, book = null) {
  const position = { coin: "BTC", szi: "1", entryPx: "95000", positionValue: "100000",
    liquidationPx: "85000", unrealizedPnl: "5000", markPx: "100000", returnOnEquity: "0.25",
    leverage: { type: "cross", value: 5 }, marginUsed: "20000", cumFunding: { sinceOpen: "18" } };
  const market = { key: "perp:BTC", coin: "BTC", base: "BTC", symbol: "BTC",
    "market-type": "perp", category: "crypto", mark: 100000, volume24h: 4200000000, openInterest: 1800000000 };
  const spot = {
    tokens: ["USDC", "PURR", "HYPE", "USDH"].map((name,index) => ({name,index,szDecimals:4,weiDecimals:8})),
    universe: [
      {name:"PURR/USDC", index:0, tokens:[1,0]},
      {name:"@1", index:1, tokens:[2,0]},
      {name:"@2", index:2, tokens:[2,3]}
    ]
  };
  const markets = [market, {...market, key:"perp:ETH", coin:"ETH", base:"ETH", symbol:"ETH", mark:3500, szDecimals:4}];
  if (deltaOne) {
    for (const dex of ["xyz", "other"]) {
      markets.push({...market, key:"perp:"+dex+":GOLD", coin:dex+":GOLD", base:"GOLD", quote:"USDC", symbol:"GOLD-USDC", dex});
    }
    for (const {name:coin,index,tokens} of spot.universe) {
      const [base,quote] = tokens.map(i => spot.tokens[i].name);
      markets.push({coin,base,quote,idx:index,symbol:base+"/"+quote,key:"spot:"+coin,"market-type":"spot",mark:100});
    }
  }
  await page.addInitScript(rows => {
    window.localStorage.setItem("asset-selector-markets-cache", JSON.stringify({
      id: "asset-selector-markets-cache", version: 1, "saved-at-ms": Date.now(),
      rows
    }));
  }, markets);
  const queries = [], subscriptions = [];
  await page.routeWebSocket("wss://api.hyperliquid.xyz/ws", ws => {
    ws.onMessage(msg => {
      const payload = JSON.parse(msg);
      if (payload.method === "subscribe" && payload.subscription?.type === "activeAssetCtx")
        subscriptions.push(payload.subscription.coin);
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
    if (deltaOne) {
      if (body.type === "perpDexs") json = ["xyz","other"];
      if (body.type === "metaAndAssetCtxs" && body.dex) {
        json = [{universe:[{name:body.dex+":GOLD", szDecimals:3, maxLeverage:10}], collateralToken:0}, [context]];
      }
      if (body.type === "spotMeta") json = spot;
      if (body.type === "spotMetaAndAssetCtxs") json = [spot,spot.universe.map(() => context)];
    }
    if (body.type === "clearinghouseState") json = { time: Date.now(), assetPositions: deltaOne ? [] : [{position}] };
    if (body.type === "userFillsByTime" && body.aggregateByTime === false) {
      queries.push(body);
      json = (book || [deltaOne ? "xyz:GOLD" : "BTC"]).map((coin,i) =>
        ({tid:i+1, time:opened, coin, startPosition:"0", sz:"1", px:"95000", side:"B", fee:"45", feeToken:"USDC"}));
    }
    if (body.type === "candleSnapshot") {
      const {startTime, endTime, interval} = body.req;
      const hourly = interval === "1h";
      if (hourly) queries.push(body);
      const step = hourly ? hour : 60000;
      const amplitude = {BTC:1200,ETH:book ? 750 : 0,"xyz:GOLD":600,"other:GOLD":500,"@1":900,"@2":1100,"PURR/USDC":1500}[body.req.coin];
      if ((hourly && amplitude) || (interval === "1m" && ["BTC","ETH","xyz:GOLD","@1"].includes(body.req.coin))) {
        for (let t = startTime; t < endTime && json.length < 2500; t += step) {
          const i = (t-opened)/60000;
          const close = hourly ? 100000 + amplitude * Math.sin(t/hour) :
            95000 + (i < 155 ? -2500 * Math.sin(i/50) : 9000 * Math.sin((i-155)/30)) + 400 * Math.sin(i/6);
          json.push({t, T:t+step-1, s:body.req.coin, i:interval, o:String(close), c:String(close),
            h:String(i === 204 ? 107000 : close+100), l:String(i === 62 ? 91000 : close-100), v:"1", n:1});
        }
      }
    }
    await route.fulfill({ json });
  });
  await visitRoute(page, "/trade/BTC", {idleOptions:{quietMs:0}});
  return {position, queries, subscriptions};
}

async function startPosition(page, position, named = null) {
  await dispatch(page, [":actions/start-spectate-mode", owner]);
  await dispatch(page, [":actions/select-account-info-tab", ":positions"]);
  await page.evaluate(([p, extra]) => {
    const c = globalThis.cljs.core, store = globalThis.hyperopen.system.store;
    const k = c.keyword, path = (...args) => c.PersistentVector.fromArray(args.map(v => k(v)), true);
    const opts = c.PersistentArrayMap.fromArray([k("keywordize-keys"), true], true);
    const pulse = () => {
      const now = Date.now() - (window.stalePosition ? 20000 : 0);
      let state = c.deref(store);
      state = c.assoc_in(state, path("webdata2","clearinghouseState"),
        c.js__GT_clj({time:now, assetPositions:[].concat(p || []).map(position=>({position}))},opts));
      if (extra) {
        state = c.assoc_in(state,c.conj(path("perp-dex-clearinghouse"),"xyz"),
          c.js__GT_clj({time:now, assetPositions:[{position:extra}]},opts));
      }
      state = c.assoc_in(state,path("websocket","health","transport","state"),k("connected"));
      state = c.assoc_in(state,path("account-info","loading"),false);
      state = c.assoc_in(state,path("account-info","error"),null);
      const atCoin = (...args) => c.conj(path(...args), "BTC");
      state = c.assoc_in(state,atCoin("active-assets","contexts"),
        c.js__GT_clj({coin:"BTC",mark:window.markPrice || 100000,oracle:99999,volume24h:4200000000,change24h:1300,
          change24hPct:1.32,openInterest:18000,fundingRate:0.01},opts));
      if (!window.pricesHeld) state = c.assoc_in(state,atCoin("market-observations","active-asset-ctx"),now);
      c.reset_BANG_(store,state);
    };
    pulse();
    window.setInterval(pulse, 500);
  }, [position, named]);
}

async function controlTimer(page) {
  await page.addInitScript(()=>{
    const start=window.setInterval.bind(window), timers=[];
    let held=false;
    window.setInterval=(run,ms,...args)=>{
      if (ms!==1000) return start(run,ms,...args);
      timers.push(run);
      return start(()=>{ if (!held) run(); },ms);
    };
    window.beat=()=>{ held=window.pricesHeld=true; timers.forEach(run=>run()); };
  });
  return async ()=>{
    await expect(role(page,"market-volatility-trigger")).toContainText("%",{timeout:15000});
    await page.evaluate(()=>window.beat());
  };
}

async function startHolding(page) {
  await dispatch(page, [":actions/select-account-info-tab", ":balances"]);
  await page.evaluate(() => {
    const c = globalThis.cljs.core, store = globalThis.hyperopen.system.store;
    const path = (...args) => c.PersistentVector.fromArray(args.map(v => c.keyword(v)), true);
    const opts = c.PersistentArrayMap.fromArray([c.keyword("keywordize-keys"), true], true);
    const pulse = () => {
      let state = c.deref(store);
      const account = {balances:[{coin:"HYPE",token:2,total:"1",hold:"0",entryNtl:"95045"},
        {coin:"USDC",token:0,total:"424",hold:"0"}]};
      state = c.assoc_in(state,path("spot","clearinghouse-state"),c.js__GT_clj(account,opts));
      state = c.assoc_in(state,c.conj(path("active-assets","contexts"),"@1"),c.js__GT_clj({mark:100000},opts));
      if (!window.pricesHeld) state = c.assoc_in(state,c.conj(path("market-observations","active-asset-ctx"),"@1"),Date.now());
      c.reset_BANG_(store,state);
    };
    pulse();
    window.setInterval(pulse,500);
  });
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
    await expect(row).toContainText("Open P&L");
    await page.getByRole("button",{name:"BTC position details"}).click();
    await expect(row).toContainText("5,000", {timeout:16000});
    await expect(row).toContainText("7,000", {timeout:16000});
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
    await expectResponsivePlot(chart);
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
  await page.getByRole("button", {name:"BTC position details"}).click();
  await expect(role(page, "position-risk-row")).toContainText("3h 42m", {timeout:15000});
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

test("a reminder outlives a switch to another account and back", async ({page, context}) => {
  test.setTimeout(120000);
  const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
  const second = await context.newPage();
  const tabs = [page, second];
  const minute = async at => {
    for (const tab of tabs) await tab.clock.setFixedTime(new Date(opened + at * 60000));
  };
  const reminder = role(page, "risk-reminder"), expand = page.getByRole("button", {name:"BTC position details"});
  await minute(222);
  for (const tab of tabs) {
    const {position} = await fixtures(tab, opened);
    await startPosition(tab, position);
    await showDetails(tab);
  }
  await reminder.click();
  await role(page, "position-risk-detail").getByRole("button", {name:"4h", exact:true}).click();
  for (const tab of tabs) await expect(role(tab, "position-risk-detail")).toContainText("Review in 18m");

  await dispatch(page, [":actions/start-spectate-mode", "0x4444444444444444444444444444444444444444"]);
  await expect(role(page, "position-risk-detail")).toHaveCount(0);
  await expand.click();
  await expect(reminder).toHaveText("Set reminder");
  await expect(role(second, "risk-reminder")).toHaveText("Edit reminder");
  await minute(252);
  await expect(second.getByText(/Review BTC/)).toBeVisible();
  await expect(page.getByText(/Review BTC/)).toHaveCount(0);

  await dispatch(page, [":actions/start-spectate-mode", owner]);
  await expect(role(page, "position-risk-detail")).toHaveCount(0);
  await expand.click();
  await expect(role(page, "position-risk-detail")).toContainText("Overdue by 12m");
  await expect(reminder).toHaveText("Edit reminder");
  await expect(page.getByText(/Review BTC/)).toHaveCount(0);
  await second.close();
});

for (const width of [1440, 390]) {
  test("a due reminder shows on every page at " + width, async ({page}, info) => {
    test.setTimeout(120000);
    await page.setViewportSize({width,height:width === 390 ? 844 : 960});
    const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
    await page.clock.setFixedTime(new Date(opened + 222 * 60000));
    const {position} = await fixtures(page, opened);
    await startPosition(page, position);
    const detail = await showDetails(page);
    await role(page, "risk-reminder").click();
    await detail.getByRole("button", {name:"4h", exact:true}).click();
    await expect(detail).toContainText("Review in 18m");

    const notice = page.getByRole("alert").filter({hasText:"Review BTC"});
    const visit = async path => {
      await dispatch(page, [":actions/navigate", path]);
      await expect(page).toHaveURL(url => url.pathname === path);
      await expect(page.locator('[data-parity-id="app-route-module-shell"]')).toHaveCount(0, {timeout:15000});
    };
    await visit("/portfolio");
    await expect(page.locator('[data-parity-id="trade-root"]')).toHaveCount(0);
    await expect(notice).toHaveCount(0);
    await page.clock.setFixedTime(new Date(opened + 252 * 60000));
    await expect(notice).toBeVisible();
    for (const path of ["/portfolio", "/leaderboard", "/vaults", "/staking", "/trade/BTC"]) {
      await visit(path);
      await expect(notice).toHaveCount(1);
      await expect(notice).toBeInViewport({ratio:1});
      await page.screenshot({path:info.outputPath(path.split("/")[1] + ".png")});
    }
    await visit("/leaderboard");
    await page.getByRole("button", {name:"Dismiss BTC"}).click();
    await expect(notice).toHaveCount(0);
    await visit("/trade/BTC");
    await expect(role(page, "risk-reminder").or(role(page, "position-risk-row")).first()).toBeVisible();
    await expect(notice).toHaveCount(0);
  });
}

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

for (const width of [1440, 390]) {
  test("Delta One volatility uses exact venue and spot pair at "+width, async ({page}, info) => {
    await page.setViewportSize({width, height:width === 390 ? 844 : 960});
    const {queries} = await fixtures(page, undefined, true);
    const trigger = role(page, "market-volatility-trigger");
    const panel = role(page, "market-volatility-panel");
    const quotes = new Set();
    const cases = width === 390 ? [["@2","HYPE/USDH"]] :
      [["xyz:GOLD","xyz:GOLD"], ["other:GOLD","other:GOLD"], ["@1","HYPE/USDC"],
       ["@2","HYPE/USDH"], ["PURR/USDC","PURR/USDC"]];
    for (const [coin,label] of cases) {
      await dispatch(page, [":actions/select-asset", coin]);
      await expect(panel).toBeHidden();
      if (width === 390) await role(page,"trade-mobile-asset-details-toggle").click();
      await expect(trigger).toHaveAccessibleName(new RegExp("^" + label + " volatility"));
      await expect(trigger).toContainText("%", {timeout:10000});
      if (coin.startsWith("@") || coin.includes("/")) {
        const stats = role(page, width === 390 ? "trade-mobile-asset-details-panel" : "active-asset-statistics-scroll");
        await expect(stats).toContainText("24h Volume");
        await expect(stats).not.toContainText(/Oracle|Open Interest|Funding/);
      }
      const value = await trigger.innerText();
      expect(quotes.has(value)).toBe(false);
      quotes.add(value);
      await trigger.click();
      await expect(panel).toBeVisible();
      await expect(panel).toHaveAccessibleName(label + " volatility");
      await expect(panel).toContainText("±");
      await expectSoftFill(panel, "market-volatility-fill");
      if (coin === "@2" || coin === "xyz:GOLD") {
        await page.screenshot({path:info.outputPath(coin === "@2" ? "spot.png" : "hip3.png")});
      }
    }
    for (const [coin] of cases) {
      expect(queries.filter(q => q.req?.coin === coin && q.req.interval === "1h")).toHaveLength(1);
    }
    expect(queries.some(q => ["GOLD", "HYPE", "HYPE/USDC", "HYPE/USDH"].includes(q.req?.coin))).toBe(false);
  });
}

test("Delta One HIP-3 position supports full trade history and venue volatility", async ({page}, info) => {
  await page.setViewportSize({width:1440,height:960});
  const {position, queries} = await fixtures(page, undefined, true);
  await startPosition(page, null, {...position, coin:"xyz:GOLD"});
  await role(page,"positions-risk").click();
  const row = role(page,"position-risk-row").filter({hasText:"GOLD"});
  await expect(row).toContainText("Open P&L");
  await row.getByRole("button",{name:"GOLD position details"}).click();
  await expect(row).toContainText("5,000", {timeout:16000});
  await expect(row).toContainText("7,000", {timeout:16000});
  const panel = role(page,"position-risk-detail");
  await expect(panel).toContainText("1h Risk");
  await expect(panel).toContainText("EWMA · annualized");
  await expect(panel).toContainText("4,937");
  await expect(panel).toContainText("σ");
  await expect(panel).not.toContainText("Checking fills");
  await expectSoftFill(role(page,"risk-chart"), "position-risk-gain");
  await expect(role(page,"risk-reminder")).toBeVisible();
  await expect(panel).toContainText("Time underwater");
  expect(queries.filter(q => q.req?.coin === "xyz:GOLD")).toHaveLength(1);
  expect(queries.some(q => q.type === "userFillsByTime")).toBe(true);
  await panel.getByRole("slider").press("Home");
  await expect(panel.getByRole("slider")).toHaveValue("0");
  await role(page,"risk-reminder").click();
  await panel.getByRole("button", {name:"1d",exact:true}).click();
  await expect(panel).toContainText("Review in");
  await page.screenshot({path:info.outputPath("hip3-risk.png")});
  await page.setViewportSize({width:390,height:844});
  await expect(role(page,"risk-chart")).toBeInViewport();
  await expect(panel).toContainText("σ");
  await page.screenshot({path:info.outputPath("hip3-risk-mobile.png")});
  await page.evaluate(() => { window.stalePosition = true; });
  await expect(panel).toContainText("Waiting for a fresh mark.");
  await expect(panel).not.toContainText("σ");
});

for (const transfer of [false, true]) {
  test("Spot holding analytics " + (transfer ? "explain an unpriced transfer" : "track purchases under Balances"), async ({page}, info) => {
    await page.setViewportSize({width:1440,height:960});
    const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
    const {queries} = await fixtures(page, opened, true);
    let requests = 0;
    await page.route("https://api.hyperliquid.xyz/info", async route => {
      const body = route.request().postDataJSON();
      if (body.type === "userFillsByTime" && body.aggregateByTime === false) {
        requests++;
        return route.fulfill({json: [{tid:42, time:opened, coin:"@1", startPosition:"0",
          sz:transfer ? "0.5" : "1", px:"95000", side:"B", fee:"45", feeToken:"USDC"}]});
      }
      if (body.type === "userNonFundingLedgerUpdates") {
        const incoming = {time:opened+60000, hash:"0xabc", delta:{type:"spotTransfer", token:"HYPE",
          user:"0x1234", destination:owner, amount:"0.5"}};
        return route.fulfill({json: transfer && body.startTime <= incoming.time ? [incoming] : []});
      }
      return route.fallback();
    });
    await startPosition(page, null);
    await startHolding(page);
    const trigger = page.getByRole("button",{name:"HYPE holding analytics"});
    await expect(trigger).toBeVisible();
    await expect(page.getByRole("button",{name:"USDC holding analytics"})).toHaveCount(0);
    expect(queries.filter(q => q.req?.coin === "@1")).toHaveLength(0);
    await trigger.click();
    const panel = role(page,"spot-analytics");
    await expect(panel).toContainText("95,045", {timeout:16000});
    await expect(panel).toContainText("4,955");
    await expect(panel).toContainText("EWMA · annualized", {timeout:16000});
    await expect(panel).toContainText("1h Risk");
    await expect(panel).not.toContainText("Liquidation");
    await expect(panel).not.toContainText("Funding");
    if (transfer) {
      await expect(panel).toContainText("without a verified purchase price", {timeout:16000});
      await expect(panel).toContainText("Reported cost basis");
      await expect(panel).toContainText(/3h 4[23]m/);
      await expect(role(page,"risk-chart")).toHaveCount(0);
      await expect(role(page,"risk-reminder")).toHaveCount(0);
      await page.screenshot({path:info.outputPath("holding-coverage.png")});
      return;
    }
    await expect(panel).toContainText("7,000", {timeout:16000});
    await expect(panel).toContainText("MAE");
    await expect(panel).toContainText("MFE");
    await expect(panel).toContainText("Time underwater");
    await expect(panel).toContainText("45.00");
    await expectSoftFill(role(page,"risk-chart"), "position-risk-gain");
    await expectResponsivePlot(role(page,"risk-chart"));
    const slider = panel.getByRole("slider", {name:"Inspect holding history"});
    await slider.press("Home");
    await expect(slider).toHaveValue("0");
    await slider.press("End");
    await role(page,"risk-reminder").click();
    await panel.getByRole("button", {name:"1d",exact:true}).click();
    await expect(panel).toContainText("Review in");
    await panel.evaluate(node => node.scrollTop = 0);
    await page.screenshot({path:info.outputPath("holding-desktop.png")});
    await panel.getByRole("button",{name:"Back to balances"}).click();
    await page.setViewportSize({width:390,height:844});
    await page.getByRole("button",{name:/Coin HYPE USDC Value/}).click({timeout:8000});
    await trigger.click();
    await expect(role(page,"risk-chart")).toBeInViewport();
    await expect(panel).toContainText("Review in");
    expect(await panel.evaluate(node => node.scrollWidth - node.clientWidth)).toBeLessThanOrEqual(1);
    await page.screenshot({path:info.outputPath("holding-mobile.png")});
    expect(requests).toBe(1);
    await dispatch(page, [":actions/start-spectate-mode","0x4444444444444444444444444444444444444444"]);
    await expect(panel).toHaveCount(0);
    await expect(role(page,"risk-chart")).toHaveCount(0);
  });
}

test("rounded ETH entry shows the measured part of an older trade", async ({page}, info) => {
  const now=Math.floor(Date.now()/hour)*hour;
  const opened=now-124*24*hour;
  await page.setViewportSize({width:1650,height:1050});
  await page.clock.setFixedTime(new Date(now));
  const {position}=await fixtures(page, opened);
  const requests=[];
  await page.route("https://api.hyperliquid.xyz/info", async route=>{
    const body=route.request().postDataJSON();
    if (body.type==="userFillsByTime" && body.aggregateByTime===false) {
      const fills=[["0","B","1","100"],["1","B","2","101"],["3","A","1","103"]];
      return route.fulfill({json:fills.map(([startPosition,side,sz,px],i)=>({
        coin:"ETH",tid:i+1,time:opened+i*hour,startPosition,side,sz,px,fee:"0.05",feeToken:"USDC"
      }))});
    }
    const req=body.req;
    if (body.type==="candleSnapshot" && req.coin==="ETH" && req.interval==="15m") {
      requests.push(req);
      const json=[];
      for (let t=req.startTime;t<req.endTime;t+=hour/4) {
        const close=100+9*Math.sin(t/(hour*43))+4*Math.cos(t/(hour*7));
        json.push({t,T:t+hour/4-1,s:"ETH",i:"15m",o:String(close),c:String(close),
          h:String(close+1),l:String(close-1),v:"1",n:1});
      }
      return route.fulfill({json});
    }
    await route.fallback();
  });
  await startPosition(page, {...position,coin:"ETH",entryPx:"100.66",szi:"2",markPx:"96",
    positionValue:"192",unrealizedPnl:"-9.32",liquidationPx:null,cumFunding:{sinceOpen:"0.2"}});
  await role(page,"positions-risk").click();
  await page.getByRole("button",{name:"ETH position details"}).click();
  const panel=role(page,"position-risk-detail"), chart=role(page,"risk-chart");
  const row=role(page,"position-risk-row");
  await expect(row).toContainText("124d",{timeout:12000});
  await expect(role(page,"risk-coverage")).toContainText("Observed since",{timeout:15000});
  await expect(panel).toContainText("15m");
  await expect(panel).toContainText("Time underwater");
  await expect(panel).toContainText("Net P&L−$7.35");
  await expect(row).toContainText("Partial");
  await expect(row).not.toContainText("Position history incomplete");
  for (const name of ["MAE","MFE","giveback"]) {
    await expect(role(page,"risk-excursions")).toContainText(new RegExp("Observed "+name+"[+−]?[$]"));
  }
  expect(requests).toHaveLength(1);
  expect(requests[0].startTime).toBeGreaterThan(opened);
  await expectSoftFill(chart,"position-risk-gain");
  await expectSoftFill(chart,"position-risk-loss");
  await expect(role(page,"risk-reminder")).toBeVisible();
  await panel.screenshot({path:info.outputPath("older-position.png")});
  await page.setViewportSize({width:2630,height:1100});
  await expect(chart).toHaveCSS("visibility","visible");
  await expect.poll(async ()=>(await chart.boundingBox()).width).toBeGreaterThan(1900);
  expect((await expectResponsivePlot(chart)).labels).toBe(5);
  await panel.screenshot({path:info.outputPath("older-position-wide.png")});
  const slider=panel.getByRole("slider");
  const plot=chart.getByRole("img");
  const bounds=await plot.boundingBox();
  await plot.hover({position:{x:bounds.width*0.8,y:bounds.height/2}});
  await expect.poll(()=>slider.evaluate(el=>Number(el.value)/Number(el.max))).toBeCloseTo(0.8,1);
  await expect.poll(()=>role(chart,"risk-cursor").evaluate(el=>{
    const r=el.getBoundingClientRect(), frame=el.ownerSVGElement.getBoundingClientRect();
    return (r.x+r.width/2-frame.x)/frame.width;
  })).toBeCloseTo(0.8,1);
  await slider.press("Home");
  await expect(slider).toHaveAttribute("aria-valuetext",/15m trade candle/);
  await page.setViewportSize({width:390,height:844});
  await expect(chart).toBeInViewport();
  expect((await expectResponsivePlot(chart)).labels).toBe(2);
  expect(await panel.evaluate(node=>node.scrollWidth-node.clientWidth)).toBeLessThanOrEqual(1);
});

test("retry restores a failed trading chart without changing timeframe", async ({page}) => {
  await fixtures(page);
  await expect(role(page,"market-volatility-trigger")).toContainText("%",{timeout:15000});
  await page.evaluate(()=>{
    const c=globalThis.cljs.core, store=globalThis.hyperopen.system.store, k=c.keyword;
    const path=c.PersistentVector.fromArray([k("candles"),"BTC",k("1d")],true);
    c.reset_BANG_(store,c.assoc_in(c.deref(store),path,c.hash_map(k("error"),"unavailable")));
  });
  const retry=role(page,"chart-retry");
  await expect(retry).toBeVisible();
  await retry.click();
  await expect(role(page,"trading-chart-canvas")).toBeVisible();
  await expect(retry).toHaveCount(0);
  expect(await page.evaluate(()=>{
    const c=globalThis.cljs.core, k=c.keyword, state=c.deref(globalThis.hyperopen.system.store);
    return c.name(c.get(c.get(state,k("chart-options")),k("selected-timeframe")));
  })).toBe("1d");
});

for (const width of [1440, 1024]) {
  test("risk columns explain themselves on hover and keyboard focus at " + width, async ({page}) => {
    await page.setViewportSize({width,height:768});
    const {position} = await fixtures(page);
    await startPosition(page,position);
    await role(page,"positions-risk").click();
    const column = name=>page.getByRole("button",{name:"Sort by "+name});
    for (const [name,text] of [["Trade P&L","partial closes"],["MAE","Maximum adverse excursion"],
      ["MFE","Maximum favorable excursion"],["Giveback","best point"],["1h Risk","standard deviation"]]) {
      await column(name).hover();
      const tip = column(name).getByRole("tooltip");
      await expect(tip).toContainText(text);
      await expect(tip).toHaveCSS("opacity","1");
      expect(await tip.evaluate(node=>{
        const r=node.getBoundingClientRect();
        node.style.pointerEvents="auto";
        const covered=[];
        for (let x=r.left+8; x<r.right-8; x+=8) for (let y=r.top+8; y<r.bottom-8; y+=2) {
          const top=document.elementFromPoint(x,y);
          if (!node.contains(top)) covered.push([x,y,top?.className]);
        }
        node.style.pointerEvents="";
        return covered;
      })).toEqual([]);
    }
    await page.mouse.move(5,5);
    await expect(role(page,"position-risk-book").getByRole("tooltip").filter({visible:true})).toHaveCount(0);
    await column("MAE").focus();
    await page.keyboard.press("Tab");
    await expect(column("MFE").getByRole("tooltip")).toBeVisible();
    await page.mouse.move(5,5);
    await page.getByRole("button",{name:"BTC position details"}).click();
    await expect(role(page,"position-risk-row")).toContainText("7,000",{timeout:16000});
    const headers=await role(page,"position-risk-row").evaluate(row=>{
      const cells=[...row.children].flatMap(node=>node.matches(".contents") ? [...node.children] : [node]);
      return [...document.querySelectorAll('[aria-label^="Sort by"]')].map((node,i)=>{
        const header=node.getBoundingClientRect(), cell=cells[i].getBoundingClientRect();
        return {name:node.ariaLabel,height:header.height,drift:Math.abs(header.right-cell.right)};
      });
    });
    expect(headers).toHaveLength(7);
    for (const {name,height,drift} of headers) {
      expect(height,name).toBeGreaterThanOrEqual(24);
      expect(drift,name).toBeLessThan(0.5);
    }
  });
}

for (const width of [1440, 390]) {
  test("loading details name each step without shifting or guessing at " + width, async ({page}) => {
    await page.setViewportSize({width,height:width === 390 ? 844 : 960});
    const {position} = await fixtures(page);
    const gate = ()=>{ let open; const wait=new Promise(r=>{open=r;}); return {open,wait}; };
    const fills=gate(), candles=gate();
    await page.route("https://api.hyperliquid.xyz/info", async route=>{
      const body=route.request().postDataJSON();
      if (body.type==="userFillsByTime" && body.aggregateByTime===false) await fills.wait;
      if (body.type==="candleSnapshot" && body.req.interval==="1m") await candles.wait;
      await route.fallback();
    });
    await startPosition(page,position);
    await role(page,"positions-risk").click();
    await page.getByRole("button",{name:"BTC position details"}).click();
    const panel=role(page,"position-risk-detail"), row=role(page,"position-risk-row");
    const loading=role(page,"risk-chart-loading"), figures=role(page,"risk-excursions");
    const height=()=>panel.evaluate(node=>Math.round(node.getBoundingClientRect().height));
    try {
      await expect(loading.getByRole("status")).toContainText("Finding your opening trade…");
      await expect(panel).not.toContainText("—");
      await expect(panel).toContainText("EWMA · annualized");
      const first=await height();
      fills.open();
      await expect(loading.getByRole("status")).toContainText("Loading price history…",{timeout:10000});
      await expect(panel).toContainText("4,937",{timeout:10000});
      await expect.poll(()=>page.evaluate(()=>{
        const c=globalThis.cljs.core, k=c.keyword, state=c.deref(globalThis.hyperopen.system.store);
        const path=["account-info","positions","analytics","detail","now"].map(v=>k(v));
        return c.get_in(state,c.PersistentVector.fromArray(path,true));
      }),{timeout:10000}).toBeGreaterThan(Date.now()+1500);
      await expect(loading).toBeVisible();
      await expect(role(page,"risk-chart")).toHaveCount(0);
      await expect(figures).not.toContainText("$");
      await expect(row).not.toContainText("Partial");
      expect(Math.abs(await height()-first)).toBeLessThanOrEqual(2);
      candles.open();
      await expect(role(page,"risk-chart")).toBeVisible({timeout:10000});
      await expect(loading).toHaveCount(0);
      await expect(figures).toContainText("7,000");
      expect(Math.abs(await height()-first)).toBeLessThanOrEqual(2);
    } finally {
      fills.open();
      candles.open();
    }
  });
}

for (const [market,label] of [["BTC","BTC position details"],["xyz:GOLD","GOLD position details"],["@1","HYPE holding analytics"]]) {
  test("details fill in as data arrives without waiting for the timer for " + market, async ({page}) => {
    const beat=await controlTimer(page);
    const spot=market==="@1", named=market==="xyz:GOLD";
    const {position,queries} = await fixtures(page,undefined,spot || named,spot ? ["@1"] : null);
    await startPosition(page,spot || named ? null : position,named ? {...position,coin:market} : null);
    await (spot ? startHolding(page) : role(page,"positions-risk").click());
    const expand=page.getByRole("button",{name:label});
    await expect(expand).toBeVisible();
    await beat();
    const panel=role(page,spot ? "spot-analytics" : "position-risk-detail");
    const loaded=async()=>{
      await expect(panel).toContainText("7,000",{timeout:5000});
      await expect(role(page,"risk-chart")).toBeVisible();
      await expect(panel).toContainText("EWMA · annualized");
      await expect(panel.getByText("Loading")).toHaveCount(0);
    };
    await expand.click();
    await loaded();
    await (spot ? panel.getByRole("button",{name:"Back to balances"}) : expand).click();
    await expect(panel).toHaveCount(0);
    await expand.click();
    await loaded();
    expect(queries.filter(r=>r.type==="userFillsByTime")).toHaveLength(1);
  });
}

test("prices keep the figures current while the timer is held back", async ({page}) => {
  const beat=await controlTimer(page);
  const {position,queries} = await fixtures(page);
  await startPosition(page,position);
  await role(page,"positions-risk").click();
  await beat();
  const row=role(page,"position-risk-row");
  await page.getByRole("button",{name:"BTC position details"}).click();
  await expect(role(page,"risk-excursions")).toContainText("7,000");
  for (const [price,gain] of [[104000,"9,000"],[106000,"11,000"],[103000,"8,000"]]) {
    await page.evaluate(mark=>{ window.markPrice=mark; window.pricesHeld=false; },price);
    await expect(row).toContainText(gain);
  }
  expect(queries.filter(r=>r.type==="userFillsByTime")).toHaveLength(1);
});

test("rapid fills are requested once per timer beat", async ({page}) => {
  const beat=await controlTimer(page);
  const {position,queries} = await fixtures(page);
  await startPosition(page,position);
  await role(page,"positions-risk").click();
  await beat();
  await page.getByRole("button",{name:"BTC position details"}).click();
  await expect(role(page,"risk-excursions")).toContainText("7,000");
  const requests=()=>queries.filter(r=>r.type==="userFillsByTime").length;
  const stream=()=>page.evaluate(async ()=>{
    const c=globalThis.cljs.core, store=globalThis.hyperopen.system.store, k=c.keyword;
    const path=c.PersistentVector.fromArray([k("orders"),k("fills")],true);
    for (let i=0; i<60; i++) {
      window.fillId=(window.fillId || 0)+1;
      c.reset_BANG_(store,c.assoc_in(c.deref(store),path,c.vector(c.hash_map(k("tid"),window.fillId))));
      await new Promise(resolve=>requestAnimationFrame(resolve));
    }
  });
  expect(requests()).toBe(1);
  for (const expected of [2,3]) {
    await stream();
    expect(requests()).toBe(expected-1);
    await beat();
    await expect.poll(requests).toBe(expected);
  }
  await stream();
  expect(requests()).toBe(3);
  await expect(role(page,"risk-excursions")).toContainText("7,000");
});

for (const [failing,message] of [["fills","Trying again automatically"],["candles",/Partial (history|·)/]]) {
  test("failed " + failing + " end the loading state with a reason", async ({page}) => {
    const {position} = await fixtures(page);
    let fail;
    const seen=new Promise(resolve=>{ fail=resolve; });
    await page.route("https://api.hyperliquid.xyz/info", async route=>{
      const body=route.request().postDataJSON();
      const fails=failing==="fills" ? body.type==="userFillsByTime" && body.aggregateByTime===false :
        body.type==="candleSnapshot" && body.req.interval==="1m";
      if (fails) await seen;
      await (fails ? route.fulfill({status:400,json:{error:"unavailable"}}) : route.fallback());
    });
    await startPosition(page,position);
    await role(page,"positions-risk").click();
    await page.getByRole("button",{name:"BTC position details"}).click();
    await expect(role(page,"risk-chart-loading")).toBeVisible();
    fail();
    await expect(role(page,"position-risk-detail")).toContainText(message,{timeout:2000});
    await expect(role(page,"risk-chart-loading")).toHaveCount(0);
  });
}

test("a closed row with a reminder keeps the best and worst prices", async ({page}) => {
  const opened = Math.floor(Date.now() / 60000) * 60000 - 222 * 60000;
  let now = opened + 222 * 60000;
  await page.clock.setFixedTime(new Date(now));
  const {position} = await fixtures(page,opened);
  await startPosition(page,position);
  await role(page,"positions-risk").click();
  const expand=page.getByRole("button",{name:"BTC position details"});
  const row=role(page,"position-risk-row"), detail=role(page,"position-risk-detail");
  const candles=[];
  page.on("request",r=>{
    if (!r.url().endsWith("/info") || r.method()!=="POST") return;
    const body=r.postDataJSON();
    if (body.type==="candleSnapshot" && body.req.interval==="1m") candles.push(body.req);
  });
  const updated=()=>page.evaluate(()=>{
    const c=globalThis.cljs.core, path=["account-info","positions","analytics","rows"].map(v=>c.keyword(v));
    return c.get_in(c.deref(globalThis.hyperopen.system.store),c.PersistentVector.fromArray([...path,"BTC",c.keyword("now")],true));
  });
  const price=async value=>{
    await page.evaluate(v=>{ window.markPrice=v; },value);
    now+=5000;
    await page.clock.setFixedTime(new Date(now));
    await expect.poll(updated).toBe(now);
  };
  await expand.click();
  await expect(row).toContainText("$7,000.00");
  await role(page,"risk-reminder").click();
  await detail.getByRole("button",{name:"1d",exact:true}).click();
  await expect(role(page,"risk-reminder")).toHaveText("Edit reminder");
  await expand.click();
  await expect(detail).toHaveCount(0);
  await expect(row).toContainText("Reminder active");
  candles.length=0;
  for (const value of [112000,112000,88000,88000,100000,100000]) await price(value);
  for (const text of ["+$5,000.00","−$7,000.00","+$17,000.00","$12,000.00"]) await expect(row).toContainText(text);
  expect(candles).toEqual([]);
  await expand.click();
  await expect(role(page,"risk-chart")).toBeVisible();
  for (const text of ["−$7,000.00","+$17,000.00","$12,000.00"]) {
    await expect(row).toContainText(text);
    await expect(role(page,"risk-excursions")).toContainText(text);
  }
});

for (const [coin,outcome] of [["ETH","keeps"],["BTC","reloads"]]) {
  test("a new " + coin + " fill " + outcome + " the open BTC figures", async ({page}) => {
    const {position} = await fixtures(page);
    let release, held=0, holding=false;
    const hold=new Promise(resolve=>{ release=resolve; });
    await page.route("https://api.hyperliquid.xyz/info", async route=>{
      const body=route.request().postDataJSON();
      if (holding && body.type==="userFillsByTime" && body.aggregateByTime===false) {
        held++;
        await hold;
      }
      await route.fallback();
    });
    await startPosition(page,position);
    await role(page,"positions-risk").click();
    await page.getByRole("button",{name:"BTC position details"}).click();
    const figures=role(page,"risk-excursions"), loading=role(page,"risk-chart-loading");
    await expect(figures).toContainText("7,000");
    await page.evaluate(()=>{
      window.loadings=0;
      new MutationObserver(()=>{
        if (document.querySelector('[data-role="risk-chart-loading"]')) window.loadings++;
      }).observe(document.body,{childList:true,subtree:true});
    });
    holding=true;
    try {
      await page.evaluate(coin=>{
        const c=globalThis.cljs.core, store=globalThis.hyperopen.system.store, k=c.keyword;
        const path=c.PersistentVector.fromArray([k("orders"),k("fills")],true);
        const fill=c.hash_map(k("coin"),coin,k("tid"),900,k("time"),Date.now());
        c.reset_BANG_(store,c.assoc_in(c.deref(store),path,c.vector(fill)));
      },coin);
      await expect.poll(()=>held).toBeGreaterThan(0);
      if (coin==="ETH") await expect(figures).toContainText("7,000");
      else await expect(loading.getByRole("status")).toContainText("Finding your opening trade…");
    } finally {
      release();
    }
    await expect(role(page,"risk-chart")).toBeVisible();
    await expect(figures).toContainText("7,000");
    expect(await page.evaluate(()=>window.loadings>0)).toBe(coin==="BTC");
  });
}

test("closing a position while fills are pending prevents late price history", async ({page}) => {
  await page.clock.install();
  const {position,queries:requests}=await fixtures(page);
  const fills=()=>requests.filter(r=>r.type==="userFillsByTime").length;
  await startPosition(page,position);
  const candles=[];
  let release, waiting=false;
  const hold = new Promise(resolve=>{release=resolve;});
  await page.route("https://api.hyperliquid.xyz/info", async route=>{
    const body=route.request().postDataJSON();
    if (body.type==="userFillsByTime" && body.aggregateByTime===false) {
      waiting=true;
      await hold;
    }
    if (body.type==="candleSnapshot" && body.req.interval==="1m") candles.push(body.req);
    await route.fallback();
  });
  await role(page,"positions-risk").click();
  await page.getByRole("button",{name:"BTC position details"}).click();
  try {
    await expect.poll(()=>waiting).toBe(true);
    await page.getByRole("button",{name:"Close position details"}).click();
  } finally {
    release();
  }
  await expect.poll(fills).toBe(1);
  await page.clock.fastForward(2000);
  await expect(role(page,"position-risk-detail")).toHaveCount(0);
  expect(candles).toEqual([]);
});

test("18 positions request history only for the expanded market", async ({page},info) => {
  const coins = ["BTC","ETH",...Array.from({length:15},(_,i)=>"TEST"+(i+1)),"xyz:GOLD"];
  const errors = [], candles = [];
  page.on("pageerror", e=>errors.push(e.message));
  page.on("request", r=>{
    if (!r.url().endsWith("/info") || r.method()!=="POST") return;
    const body=r.postDataJSON();
    if (body.type==="candleSnapshot") candles.push(body.req);
  });
  await page.setViewportSize({width:1600,height:1040});
  const opened=Math.floor(Date.now()/60000)*60000 - 222*60000;
  await page.clock.install({time:new Date(opened + 222*60000)});
  const {position,queries,subscriptions} = await fixtures(page,opened,true,coins);
  await expect(role(page,"market-volatility-trigger")).toContainText("%",{timeout:15000});
  await startPosition(page, coins.slice(0,-1).map(coin=>({...position,coin})), {...position,coin:"xyz:GOLD"});
  const fills = ()=>queries.filter(q=>q.type==="userFillsByTime").length;
  const others = ()=>candles.filter(q=>q.coin!=="BTC").map(q=>[q.coin,q.interval]);
  await page.clock.fastForward(2000);
  expect(fills()).toBe(0);
  await role(page,"positions-risk").click();
  const rows=role(page,"position-risk-row");
  await expect(rows).toHaveCount(18);
  await page.clock.fastForward(2000);
  expect(fills()).toBe(0);
  expect(others()).toEqual([]);
  expect(subscriptions.filter(c=>coins.includes(c)&&c!=="BTC")).toEqual([]);
  const expand=name=>page.getByRole("button",{name:name+" position details",exact:true}).click({timeout:8000});
  const panel=role(page,"position-risk-detail");
  await page.screenshot({path:info.outputPath("18-collapsed.png")});
  await page.getByRole("button",{name:"View risk for GOLD",exact:true}).click({timeout:8000});
  await expect(panel).toContainText("GOLD",{timeout:6000});
  await expect(panel).toContainText("7,000",{timeout:15000});
  await expect(panel).toBeInViewport();
  await expect(panel).toContainText("EWMA · annualized");
  await page.screenshot({path:info.outputPath("18-expanded.png")});
  expect(fills()).toBe(1);
  expect(others().sort()).toEqual([["xyz:GOLD","1h"],["xyz:GOLD","1m"]]);
  expect(subscriptions).toContain("xyz:GOLD");
  await expand("ETH");
  await expect(panel).toContainText("ETH");
  await expect(panel).toContainText("7,000",{timeout:15000});
  expect(fills()).toBe(1);
  expect(others().sort()).toEqual([["ETH","1h"],["ETH","1m"],["xyz:GOLD","1h"],["xyz:GOLD","1m"]]);
  await panel.getByRole("button",{name:"Close position details"}).click();
  await expect(panel).toHaveCount(0);
  await expect(rows.filter({hasText:"ETH"})).toContainText("As of");
  await expand("GOLD");
  await expect(panel).toContainText("7,000",{timeout:13000});
  await role(page,"positions-standard").click();
  await expect(role(page,"position-risk-book")).toHaveCount(0);
  await page.clock.fastForward(2000);
  expect(others()).toHaveLength(4);
  expect(fills()).toBe(1);
  expect(errors).toEqual([]);
});
