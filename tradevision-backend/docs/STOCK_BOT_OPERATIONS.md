# Stock bot (Angel One): deploying, rolling back, static IP, monitoring, load testing

This covers the parts of running the NSE stock bot that live outside the code: how a release
reaches Render, how to undo one safely, what Angel One needs before live orders work, and what
to watch. The crypto engine's own procedures are in `DISASTER_RECOVERY_RUNBOOK.md`.

---

## 1. How a release reaches production (Render)

> **Moving to AWS Lightsail.** The new production server (Mumbai, fixed IP) and the branch flow
> `dev → main → release`, where a green push to `release` deploys automatically, are described
> in [`deploy/README.md`](../../deploy/README.md). This section covers Render until the
> switch-over.

There is no `render.yaml` in this repository: the Render service is configured in the Render
dashboard, and auto-deploy is set there. Check these settings in the dashboard
(service → Settings), because none of them can be checked from the code:

| Setting | Expected |
|---|---|
| Build & Deploy → Branch | `main` |
| Build & Deploy → Auto-Deploy | "On Commit" (deploys every merge to `main`). "After CI checks pass" is safer if offered: a red CI run then never deploys. |
| Build & Deploy → Dockerfile path / context | `tradevision-backend/Dockerfile`, context the repository root (the Dockerfile builds the frontend from `trading-analyst/`) |
| Health check path | `/actuator/health/liveness`. Not `readiness`: readiness is DOWN on purpose while reconciliation runs or a critical index is missing, which would block every deploy. |
| Region | Frankfurt (Binance refuses US servers) |
| Environment | the variables in `SETUP.md`, plus `APP_ANGELONE_CLIENT_PUBLIC_IP` (section 3) |

**What a deploy does to the stock bot.** Render starts the new instance, waits for its health
check, then stops the old one. For a short time both run. The bot handles that: each user's run
and each Sell now holds a MongoDB lease (`stockbot:<userId>`), and a trade can only be claimed
for selling once (`OPEN → CLOSING` is one conditional update). A buy or sell in flight when the
old instance stops is saved as `PENDING`/`CLOSING` before it is sent, and the new instance picks
it up from Angel One's order book on its next run.

## 2. Safe deployment

1. Merge only with every CI job green (11 jobs, including the Mongo integration tests and the
   monitoring end-to-end job).
2. Prefer merging outside NSE hours (before 09:15 or after 15:30 IST, or at the weekend).
   Deploying during market hours is safe by design (section 1) but there is no reason to.
3. If you must deploy during market hours, first check the dashboard: **Stock orders waiting on
   Angel One** should be 0. If it is not, wait a few minutes for those orders to settle.
4. After the deploy, check:
   - `GET /actuator/health` is UP.
   - The Render log shows `Confirmed unique index on StockBotAccount.userId`. If it shows
     `FAILED to confirm unique index on StockBotAccount.userId`, live stock buys stay paused
     (the screen says so) until duplicate accounts are removed: run
     `db.stock_bot_accounts.aggregate([{$group:{_id:"$userId",n:{$sum:1}}},{$match:{n:{$gt:1}}}])`,
     keep the newest document per user, and restart.
   - During market hours, the stock bot screen's "Last run" time moves every 5 minutes.

## 3. Angel One: static IP and order rules

Angel One's SmartAPI changes for NSE's implementation of SEBI's retail algo-trading framework,
effective 1 April 2026. Checked on 18 Dec 2026 against Angel One's notice ("What's Changing in
Angel One's SmartAPI Access from April 1, 2026") and the SmartAPI Orders documentation:

- **Orders and GTTs must come from a registered static IP.** Place, modify and cancel order,
  and create, modify and cancel GTT, are only accepted from the primary (or optional secondary)
  static IP registered on the SmartAPI app. Other calls (sign-in, order book, holdings, prices)
  are not restricted.
- **One static IP serves one Angel One client**, except members of one family under SEBI's
  definition, on written request. Each person trading live needs their own registered IP. The
  registered IP can be changed at most once a calendar week.
- **No market or IOC orders for algo/API trading** ("Market orders and IOC orders are now
  strictly prohibited for algorithmic trading"; the Orders documentation separately says market
  orders are converted to limit orders under Market Price Protection). The bot sends DAY limit orders priced off
  Angel One's own last price (buys 0.5% above, sells 1% below) and cancels anything unfilled
  after 3 minutes. Its stop-losses are GTT rules with a limit price 1% under the trigger.
- **Order rate:** 10 orders per second per exchange segment without registering the algo with
  the exchange. The bot sends a few orders a day per user, far below this.
- **Order tags:** every bot order carries SmartAPI's optional `ordertag` (documented: under 20
  characters; returned in the order book), `TV` + B/S + the end of the trade id. When a reply is
  lost, the bot finds its own order by this tag, and only falls back to matching symbol, side,
  product and quantity for untagged orders.

**What this means for this deployment**

- Render's default outbound addresses are shared ranges, not a static IP you can register.
  Render sells dedicated outbound IPs as a workspace add-on (Pro plan and up; a set of three
  addresses per region). Angel One accepts at most two registered IPs per app, so check with
  Render which address the service sends from before relying on it.
- A simpler route for live stock trading is the planned AWS server with an Elastic IP: one
  fixed address, registered on the SmartAPI app as primary.
- Whatever the address, set `APP_ANGELONE_CLIENT_PUBLIC_IP` to it. The bot sends it in the
  `X-ClientPublicIP` header on every Angel One call.
- Until a static IP is registered, keep the stock bot in **paper mode**. Paper mode needs no
  Angel One account. A live order from an unregistered IP is refused by Angel One, so the trade
  shows "Failed" with Angel One's message; nothing is bought.

## 4. Rolling back

**Fast path (Render).** Service → Events → pick the previous successful deploy → Rollback.
This redeploys the old image; the database is not touched.

**Through git.** Revert the merge commit on a branch, open a pull request, merge it once CI is
green. Never push to `main` directly.

**Before rolling back past the stock-bot order lifecycle change** (the release that added
`PENDING`/`CLOSING`, limit orders and the run lock), make sure the older code will not lose
track of an order:

1. Turn the stock bot off for every user (or use the kill switch), so no new buys start.
2. Wait until the dashboard shows **Stock orders waiting on Angel One = 0** and **Stock trades
   needing a check = 0**. A trade left in `PENDING` or `CLOSING` is invisible to the older
   code, which only reads `OPEN` trades.
3. Check each live trade in the Angel One app: holdings and one SELL GTT per trade.
4. Roll back. The older code sends market orders, which Angel One refuses for API trading
   since April 2026, so keep it in paper mode.

The new fields on `stock_bot_trades` and `stock_bot_accounts` and the new indexes are additive:
the older code ignores them, and nothing needs to be removed.

## 5. Monitoring and alerts

`monitoring/` runs Prometheus, Alertmanager and Grafana (see its README). Stock bot gauges carry
counts only, no user or symbol:

| Metric | Meaning |
|---|---|
| `tradevision_stockbot_market_open` | 1 during NSE's regular session |
| `tradevision_stockbot_run_age_seconds` | since the scheduled run last finished (since start before the first) |
| `tradevision_stockbot_live_trades_active` | live trades pending, open or selling |
| `tradevision_stockbot_live_orders_inflight` | live buys and sells sent and not yet settled |
| `tradevision_stockbot_live_trades_needs_review` | live trades the bot stopped acting on |
| `tradevision_stockbot_halted` | bots turned off by the kill switch |
| `tradevision_stockbot_run_errors_total` | user runs that ended in an error |

Alerts (`monitoring/alerts.yml`, group `stockbot`):

| Alert | When | Do this |
|---|---|---|
| StockBotTradeNeedsReview (critical) | a live trade is flagged | Open the stock bot screen: the trade's note says what was unclear. Check orders, holdings and GTTs in the Angel One app, fix anything there, then press **Mark checked**. |
| StockBotOrderStuck | an order waiting 20 min | Check the order in the Angel One app. The bot cancels unfilled orders after 3 minutes, so this usually means the order book is unreachable. |
| StockBotNotRunning (critical) | no completed run for 15 min while NSE is open | Check the backend is up and the log for `[StockBot]`. Open live trades are still guarded by their GTTs at Angel One. |
| StockBotRunErrors | more than 3 failed user runs in 15 min | Each account's last error is on its stock bot screen; usually a sign-in problem (wrong PIN, TOTP or IP). |

## 6. Load testing (k6)

`load/k6-smoke.js` is a read-only load test: it never places orders or changes settings.

```
k6 run -e BASE_URL=http://localhost:8080 load/k6-smoke.js
k6 run -e BASE_URL=https://staging.example -e TOKEN=<test user's access token> load/k6-smoke.js
```

It ramps to 10 virtual users (the app is used by a handful of people) and fails if more than 1%
of requests fail, or if the 95th percentile is over 500 ms for public pages or 1.5 s for signed-in
ones. Use a test account's token, never a real trader's, and run it against a local copy or
staging rather than production during NSE hours. The app's own rate limits apply and can turn
requests into 429s under a heavier run.

The quote fetching the bot does is not part of this test: it calls Yahoo and Angel One, not the
app's API. A scan fetches up to 8 quotes at once and gives up on any not back within 60 seconds.
