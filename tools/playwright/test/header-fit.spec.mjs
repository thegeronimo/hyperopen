import { expect, test } from "../support/guarded_test.mjs";
import { dispatch, visitRoute, waitForIdle } from "../support/hyperopen.mjs";

const OWNER = "0x1111111111111111111111111111111111111111";
const SUBACCOUNT = "0x2222222222222222222222222222222222222222";
const LONGEST_SUBACCOUNT_NAME = "Market Making 01";
const CLASSIC_SCROLLBAR_WIDTH = 15;
const LIMITS = [1024, 1280, 1360, 1440, 1536, 1680, 1728, 1920, 2240];
const DESKTOP_WIDTHS = [768, ...LIMITS.flatMap((limit) => [limit - 1, limit]), 2560];
const PHONE_WIDTHS = [320, 360, 375, 430, 640, 767];
const DESTINATIONS = [
  "/API",
  "/earn",
  "/funding-comparison",
  "/leaderboard",
  "/portfolio",
  "/portfolio/optimize",
  "/referrals",
  "/staking",
  "/strategies",
  "/subAccounts",
  "/trade",
  "/vaults"
].map((route) => route.toLowerCase());

async function openTradeOffline(page) {
  const own = new URL(test.info().project.use.baseURL ?? "http://127.0.0.1:8080").host;
  await page.route(
    (url) => url.host !== own,
    (route) => route.abort()
  );
  await visitRoute(page, "/trade");
}

async function connectWallet(page, { selected = null } = {}) {
  await page.evaluate(
    ({ owner, subaccount, name, selectedAddress }) => {
      const c = globalThis.cljs.core;
      const store = globalThis.hyperopen.system.store;
      const path = (...segments) =>
        c.PersistentVector.fromArray(segments.map((segment) => c.keyword(segment)), true);
      const options = c.PersistentArrayMap.fromArray([c.keyword("keywordize-keys"), true], true);
      const rows = c.js__GT_clj(
        [{ name, master: owner, subAccountUser: subaccount }],
        options
      );
      const changes = [
        [path("wallet", "address"), owner],
        [path("wallet", "connected?"), true],
        [path("account-context", "subaccounts", "rows"), rows],
        [path("account-context", "subaccounts", "status"), c.keyword("loaded")],
        [path("account-context", "subaccounts", "loaded-for-owner"), owner],
        [path("account-context", "subaccounts", "selected-address"), selectedAddress],
        [path("account-context", "subaccounts", "selection-loaded?"), true]
      ];
      c.reset_BANG_(
        store,
        changes.reduce((state, [at, value]) => c.assoc_in(state, at, value), c.deref(store))
      );
    },
    {
      owner: OWNER,
      subaccount: SUBACCOUNT,
      name: LONGEST_SUBACCOUNT_NAME,
      selectedAddress: selected
    }
  );
  await expect(page.locator('[data-role="wallet-menu-trigger"]')).toContainText(
    selected ? `Sub: ${LONGEST_SUBACCOUNT_NAME}` : "0x1111"
  );
}

async function headerProblems(page, width) {
  await page.setViewportSize({ width, height: 900 });
  return page.evaluate(
    ({ destinations, scrollbar }) => {
      document.body.style.paddingRight = `${scrollbar}px`;
      const shown = (node) => getComputedStyle(node).display !== "none";
      const header = document.querySelector('[data-parity-id="header"]');
      const nav = header.querySelector('[data-parity-id="header-nav"]');
      const right = header.querySelector('[data-parity-id="header-wallet-control"]');
      const row = nav.parentElement;
      const links = shown(nav) ? [...nav.children].filter(shown) : [];
      const label = (node) =>
        (node.querySelector("summary") ?? node).textContent.trim().slice(0, 24) ||
        node.dataset.role ||
        node.tagName;
      const brandParts = [...row.firstElementChild.children].filter(shown);
      const parts = [...brandParts, ...links, ...[...right.children].filter(shown)].map((node) => {
        const box = node.getBoundingClientRect();
        return { name: label(node), left: box.left, right: links.includes(node) ? box.right : Math.max(box.right, box.left + node.scrollWidth) };
      });
      const problems = [];
      parts.forEach((part, index) => {
        const next = parts[index + 1];
        if (next && next.left < part.right - 0.5) {
          problems.push(`"${next.name}" starts ${Math.round(part.right - next.left)}px inside "${part.name}"`);
        }
      });
      const edge = window.innerWidth - scrollbar;
      const last = parts.at(-1);
      if (last.right > edge) {
        problems.push(`the right side runs ${Math.round(last.right - edge)}px off the screen`);
      }
      for (const node of [...links, ...right.querySelectorAll("button, summary")].filter(shown)) {
        const text = document.createRange();
        text.selectNodeContents(node.querySelector("summary") ?? node);
        const lines = [...text.getClientRects()].filter((box) => box.width > 0);
        const tops = lines.map((box) => box.top);
        const wrapped = Math.max(...tops) - Math.min(...tops) > 10 && node.textContent.trim() !== "";
        if (wrapped && !node.closest('[data-role$="-panel"], [data-role$="-menu"]')) {
          problems.push(`"${label(node)}" breaks onto a second line`);
        }
      }
      if (shown(nav)) {
        const inRow = links
          .filter((node) => node.getAttribute("role") === "link")
          .map((node) => node.getAttribute("href"));
        const inMore = [...nav.querySelectorAll('[data-role="header-more-menu-panel"] [role="link"]')]
          .filter(shown)
          .map((node) => node.getAttribute("href"));
        const offered = [...inRow, ...inMore].map((href) => href.toLowerCase()).sort();
        if (JSON.stringify(offered) !== JSON.stringify(destinations)) {
          problems.push(`row [${inRow}] and More [${inMore}] do not offer each page exactly once`);
        }
      }
      return problems;
    },
    { destinations: DESTINATIONS, scrollbar: width < 768 ? 0 : CLASSIC_SCROLLBAR_WIDTH }
  );
}

for (const theme of ["dark", "institutional", "hyperdegen"]) {
  test(`the header fits every window width in the ${theme} theme @regression`, async ({ page }) => {
    await openTradeOffline(page);
    await dispatch(page, [":actions/set-ui-theme", theme]);
    await waitForIdle(page);
    await page.evaluate(() => document.fonts.ready);

    const problems = {};
    for (const account of ["no wallet", "wallet", "subaccount"]) {
      if (account !== "no wallet") {
        await connectWallet(page, { selected: account === "subaccount" ? SUBACCOUNT : null });
      }
      for (const width of [...PHONE_WIDTHS, ...DESKTOP_WIDTHS]) {
        const found = await headerProblems(page, width);
        if (found.length > 0) {
          problems[`${account} at ${width}px`] = found;
        }
      }
    }
    expect(problems).toEqual({});
  });
}

test("a page that has no room in the header opens from the More menu @regression", async ({ page }) => {
  await openTradeOffline(page);
  await page.setViewportSize({ width: 1024, height: 900 });

  const nav = page.locator('[data-parity-id="header-nav"]');
  const leaderboard = nav.getByRole("link", { name: "Leaderboard", exact: true });
  await expect(leaderboard).toHaveCount(0);

  await page.locator('[data-role="header-more-trigger"]').click();
  await expect(leaderboard).toBeVisible();
  await expect(leaderboard).toBeInViewport({ ratio: 1 });
  await leaderboard.click();
  await expect(page).toHaveURL(/\/leaderboard$/);
  await expect(page.locator('[data-role="header-more-menu-panel"]')).toBeHidden();
});

test("More looks like the open page's link while it holds that page @regression", async ({ page }) => {
  await openTradeOffline(page);
  await page.addStyleTag({ content: "* { transition: none !important; }" });
  await dispatch(page, [":actions/navigate", "/leaderboard"]);
  await page.mouse.move(500, 700);

  const link = page
    .locator('[data-parity-id="header-nav"] > [role="link"]')
    .filter({ hasText: "Leaderboard" });
  const more = page.locator('[data-role="header-more-trigger"]');
  const look = (locator) =>
    locator.evaluate((node) => {
      const { backgroundColor, borderColor, color, opacity } = getComputedStyle(node);
      return { backgroundColor, borderColor, color, opacity };
    });

  for (const theme of ["dark", "institutional", "hyperdegen"]) {
    await dispatch(page, [":actions/set-ui-theme", theme]);
    await waitForIdle(page);
    await page.setViewportSize({ width: 2400, height: 900 });
    await expect(link).toBeVisible();
    const active = await look(link);
    expect(await look(more), theme).not.toEqual(active);
    await page.setViewportSize({ width: 1024, height: 900 });
    await expect(link).toBeHidden();
    expect(await look(more), theme).toEqual(active);
  }
});
