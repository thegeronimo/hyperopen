# strategies-backstop-worker

The Sunday exit backstop for HyperOpen Strategies (HO-SPEC-015 section 7, ExecPlan
`docs/exec-plans/active/2026-12-07-strategies-weekend-reversal.md`, Milestone 5).

The browser runs the weekend cycle. If the browser is closed, asleep or locked at the
Sunday 20:00 New York exit, positions would stay open into Monday. This Cloudflare Worker
fires at Sunday 20:05 New York time and closes whatever the strategy account still holds
on the configured dex with reduce-only IOC orders.

## What it does

1. Cron fires at `5 0 * * 1` and `5 1 * * 1` (UTC). Cron has no daylight saving, so one of
   the two lands at 20:05 New York time (EDT uses 00:05 UTC, EST uses 01:05 UTC). The worker
   converts the trigger time to New York wall-clock time and runs only when it is Sunday
   from 20:00 up to 20:30. The other trigger logs `outside window` and exits without a request.
2. Reads `clearinghouseState` for `STRATEGY_ACCOUNT` on `DEX`, filtered to `UNIVERSE` (required).
   No positions: it records the run and stops.
3. Resolves asset ids from `perpDexs` and `meta`, reads `l2Book` per coin, and sends one
   `order` action: per position the opposite side, size `|szi|`, a limit price `CAP_BPS` past
   the mid rounded toward the mid onto a legal tick, `r: true`, `tif: Ioc`, and a
   deterministic client id.
4. Re-reads positions. While any remain and fewer than `MAX_PASSES` passes have run, the cap
   widens by 10 bps and it tries again.
5. Writes the run to KV `last-run` and a summary to `runs` (last 20).

`GET /status` returns `last-run` to a request carrying `Authorization: Bearer <STATUS_TOKEN>`
(CORS for `ALLOWED_ORIGIN`); without the secret configured, or without the header, it is a 401.
`GET /health` returns `{"ok":true}`. Every other request is a 404.

## What it can never do

- Open or increase a position. The only action the code builds is `order`, every order has
  `r: true` and `tif: Ioc`, and `assertCloseOnly` runs right before signing and throws
  otherwise (`test/close.test.mjs` proves the builder cannot emit anything else).
- Withdraw, transfer, change leverage, cancel, approve agents or sign any other action type.
- Be triggered from the web. The fetch handler only reads status; there is no manual trigger.
- Act outside Sunday 20:00 to 20:30 New York time. **A run outside the window does nothing.**
  That includes a dry run fired at the wrong time.

The API wallet itself can trade the whole master account and all its subaccounts (the venue
cannot scope it). This code is the only limit, so keep the key in this worker only.

## Configuration

| Name | Kind | Default | Meaning |
| --- | --- | --- | --- |
| `AGENT_PRIVATE_KEY` | secret | none | API wallet private key, `0x` + 64 hex. |
| `STRATEGY_ACCOUNT` | secret or var | none | Account whose positions are closed. |
| `VAULT_ADDRESS` | var | empty | Set to the subaccount address when `STRATEGY_ACCOUNT` is a subaccount. Must equal `STRATEGY_ACCOUNT`. |
| `DEX` | var | `xyz` | Perp dex name. |
| `UNIVERSE` | var | none | Required. Comma-separated coins, each prefixed with `DEX:`, e.g. `xyz:NVDA,xyz:TSLA`. Only these positions are ever closed; the worker refuses to run without it. |
| `CAP_BPS` | var | `50` | First-pass limit distance from mid. |
| `MAX_PASSES` | var | `5` | Passes before it gives up and records the residual. |
| `INFO_URL` / `EXCHANGE_URL` | var | Hyperliquid mainnet | Venue endpoints. |
| `ALLOWED_ORIGIN` | var | `https://hyperopen.xyz` | CORS origin for `/status`. |
| `STATUS_TOKEN` | secret | none | Bearer token `/status` requires. Unset means `/status` answers 401. |
| `STATUS` | KV binding | none | Status storage. |

If the strategy account is a subaccount and `VAULT_ADDRESS` is unset, orders would be signed
for the master account. The worker checks `userRole` and refuses in that case. Still, set
`VAULT_ADDRESS` deliberately.

## API wallet: create and revoke

1. On app.hyperliquid.xyz, connect the **master** wallet that owns the strategy subaccount.
2. Open More > API, enter a name (for example `backstop valid_until <ms timestamp>` to make it
   expire, 180 days at most), generate the wallet, copy its private key, and authorize it.
3. Store the key only with `npx wrangler secret put AGENT_PRIVATE_KEY`.
4. To revoke, remove the API wallet on the same page (or approve a new one under the same
   name, which replaces it), then `npx wrangler secret delete AGENT_PRIVATE_KEY`.

## Setup and deploy

```sh
cd tools/strategies-backstop-worker
npm install
npm test
npx wrangler kv namespace create STATUS     # paste the id into wrangler.toml, replacing REPLACE_ME
npx wrangler secret put AGENT_PRIVATE_KEY
npx wrangler secret put STRATEGY_ACCOUNT
npx wrangler secret put STATUS_TOKEN
npx wrangler deploy
```

Set `VAULT_ADDRESS` and `UNIVERSE` in `wrangler.toml` `[vars]` or as secrets before deploying.

## Dry run

```sh
npx wrangler dev --test-scheduled
curl "http://localhost:8787/__scheduled?cron=5+0+*+*+1"
curl -H "Authorization: Bearer $STATUS_TOKEN" http://localhost:8787/status
```

The local trigger uses the current time, so outside Sunday 20:00 to 20:30 New York time it
only logs `outside window`. To exercise the close path without the venue, use the tests
(`test/index.test.mjs` drives `runBackstop` against a fake venue). A dev session with a real
key in `.dev.vars`, inside the window, sends real orders.

## Files

- `src/index.mjs`: cron and fetch handlers, window check, pass loop, KV status.
- `src/close.mjs`: pure position-to-order builder, price and size rounding, `assertCloseOnly`.
- `src/signing.mjs`: Hyperliquid L1 agent signing (msgpack, keccak, EIP-712, secp256k1).
- `src/venue.mjs`: info and exchange HTTP.
