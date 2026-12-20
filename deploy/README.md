# Production server: AWS Lightsail (Mumbai) with a fixed IP

One small server runs the app behind HTTPS, with one fixed public IP. Binance and Yahoo see
that address instead of Render's shared ones, and it can be registered with Angel One (orders
are only accepted from a registered static IP since April 2026).

| Piece | Choice | Cost |
|---|---|---|
| Server | Lightsail, Mumbai (ap-south-1), Linux 2 GB plan (2 vCPU, 2 GB RAM, 60 GB SSD) | $12/month |
| Fixed IP | Lightsail static IP, attached to the server | included while attached |
| Domain | a `.in` from Porkbun, Dynadot or similar | about ₹600/year |
| DNS | Cloudflare, free plan | free |
| HTTPS | Caddy, certificate from Let's Encrypt, renewed by itself | free |
| Database | MongoDB Atlas (unchanged) | unchanged |

Files here: `docker-compose.yml` (app + Caddy), `Caddyfile`, `server-setup.sh` (one-time
server setup), `remote-deploy.sh` (switch version, roll back on failure), `env.example`.

## Branches and releases

```
feature branch ──PR──▶ dev ──PR──▶ main ──PR──▶ release ──▶ deployed to the server
```

- **dev**: every change lands here first, through a pull request. CI runs on it.
- **main**: stable code. A PR from `dev` into `main` once `dev` is green.
- **release**: what is live. A PR from `main` into `release` ships a new version.
- When a push to `release` passes the whole CI run, `.github/workflows/deploy.yml` builds the
  image, copies it to the server and switches to it. If the new version doesn't become ready
  within 4 minutes, the server puts the previous version back and the deploy fails.
- To roll back on purpose: Actions → **Deploy** → Run workflow → give an older commit SHA from
  `release`. The server keeps the last 3 images.

Render still auto-deploys from `main` until you switch it off (step 9).

## Setup, step by step

### 1. AWS account
Create an AWS account, turn on MFA for the root user, and set a billing alert (Billing → Budgets,
for example $15/month).

### 2. Server
Lightsail → Create instance:
- Region **Mumbai (ap-south-1)**
- Platform **Linux/Unix**, blueprint **OS Only → Ubuntu 24.04 LTS**
- Plan **$12 (2 GB RAM, 2 vCPUs)**
- Name it `tradevision`.

### 3. Static IP and firewall
- Lightsail → Networking → **Create static IP**, attach it to `tradevision`. Write the address
  down: it is your server IP from here on.
- Instance → Networking → IPv4 firewall: keep SSH (22), **add HTTP (80) and HTTPS (443)**.

### 4. Run the setup script
On your own computer, make the key GitHub Actions will deploy with:
```bash
ssh-keygen -t ed25519 -f tradevision-deploy -C github-deploy -N ""
```
This makes `tradevision-deploy` (private) and `tradevision-deploy.pub` (public).

Open the Lightsail browser SSH (instance → Connect), then:
```bash
curl -fsSLO https://raw.githubusercontent.com/Shivaworks07/tradevision-ai/release/deploy/server-setup.sh
sudo bash server-setup.sh "$(cat <<'KEY'
<paste the one line from tradevision-deploy.pub here>
KEY
)"
```
(The repository is private, so if the download is refused, open `deploy/server-setup.sh` on
GitHub, copy it, and paste it into `nano server-setup.sh` instead.)

The last line it prints is the server's SSH host key. Keep it for step 7.

### 5. Settings file on the server
Still in the browser SSH, fetch the template and two helpers (pasting long blocks into the
browser terminal garbles them, so each is one line):
```bash
sudo -u deploy curl -fsSL https://raw.githubusercontent.com/Shivaworks07/tradevision-ai/release/deploy/env.example -o /opt/tradevision/.env && sudo chmod 600 /opt/tradevision/.env
sudo curl -fsSL https://raw.githubusercontent.com/Shivaworks07/tradevision-ai/release/deploy/tvset -o /usr/local/bin/tvset && sudo curl -fsSL https://raw.githubusercontent.com/Shivaworks07/tradevision-ai/release/deploy/tvcheck -o /usr/local/bin/tvcheck && sudo chmod 755 /usr/local/bin/tvset /usr/local/bin/tvcheck
```
Then set each value with `sudo tvset NAME`: it asks for the value without showing it, and saves
it quoted so `$`, `#` and `&` are kept as they are. `sudo tvcheck` lists what is set (secrets
only as a length). Fill in:
- `DOMAIN`, `ACME_EMAIL`, `CORS_ORIGINS=https://<your domain>`
- `APP_ANGELONE_CLIENT_PUBLIC_IP` = the static IP
- everything under "Copy from Render": copy each value exactly from Render → your service →
  Environment. **`APP_ENCRYPTION_KEY` must be identical**, or saved broker keys can't be
  decrypted.
- the optional ones only if Render has them; leave the rest commented out (an empty `NAME=`
  overrides the app's default).

### 6. Domain and DNS
- Buy the domain. Add it to Cloudflare (free plan) and set the registrar's nameservers to the two
  Cloudflare gives you.
- Cloudflare → DNS: add `A` record `@` → static IP and `A` record `www` → static IP, both
  **DNS only (grey cloud)**, so Caddy can get its certificate directly.

### 7. GitHub secrets
Repository → Settings → Secrets and variables → Actions → New repository secret:
- `DEPLOY_HOST` = the static IP
- `DEPLOY_SSH_KEY` = the whole content of the private key file `tradevision-deploy`
- `DEPLOY_KNOWN_HOSTS` = the host key line printed at the end of step 4
- `DEPLOY_DOMAIN` = your domain (for the final HTTPS check)

Then delete `tradevision-deploy` from your computer, or keep it somewhere safe.

### 8. Allow the new IP everywhere
- **MongoDB Atlas** → Network Access → add the static IP.
- **Angel One SmartAPI** → your app → set the static IP as **primary IP** (it can change at
  most once a week).
- **Binance** → API management → restrict the key to the static IP. Never enable withdrawals.

### 9. First deploy and switch-over
- Actions → **Deploy** → Run workflow (blank SHA = latest `release`). Wait for it to go green.
- Open `https://<your domain>`, sign in, and check the stocks screen, crypto screen, Bot
  Connection and the stock bot screen.
- Then, in Render: Settings → turn **Auto-Deploy off**, and suspend the service once you are
  happy. Keep it a few days as a fallback before deleting it.

## Day to day

```bash
# on the server (Lightsail browser SSH), as the deploy user
sudo -iu deploy
cd /opt/tradevision
docker compose ps                  # app should be "healthy"
docker compose logs -f --tail 100 app
cat DEPLOYED_SHA                   # which commit is live
bash remote-deploy.sh <older-sha>  # roll back by hand to an image still on the server
```

- Changing `.env`: edit it, then `docker compose up -d` (restarts the app with the new values).
- Security updates install themselves (unattended-upgrades). Reboot once a month or when
  `/var/run/reboot-required` exists: `sudo reboot`. The app starts again by itself.
- Lightsail snapshots (instance → Snapshots) are a cheap way to keep a copy before big changes.

## Notes

- **One Angel One account per static IP.** Angel One maps a registered IP to one client
  (family members can share after a written request). If several people want to trade stocks
  live with their own Angel One accounts, each needs a separate IP, which needs code changes.
  Paper mode and crypto are not affected.
- `/actuator/prometheus` and `/actuator/metrics` are blocked at Caddy. To scrape metrics from
  outside, remove that block in `Caddyfile` and keep `METRICS_TOKEN` set.

## Removing accounts

`deploy/ops/keep-only-users.js` keeps the accounts you list (plus any admin account) and deletes
every other account with everything it owns: connections, positions, orders, alerts, saved calls,
settings and feedback. It leaves the broker audit log alone, because that log is hash-chained and
removing entries would make it look tampered with. It is a dry run unless `APPLY=yes`, and stops
without changing anything if an email you listed is not found. On the server:

```
URI=$(sudo -u deploy bash -c 'cd /opt/tradevision && docker compose exec -T app printenv MONGODB_URI' | tr -d '\r')
KEEP="a@example.com,b@example.com"
sudo docker run --rm -e KEEP="$KEEP" -v ~/keep-only-users.js:/c.js:ro mongo:7 mongosh "$URI" --quiet /c.js            # dry run
mkdir -p ~/backup && sudo docker run --rm -v ~/backup:/b mongo:7 mongodump --uri "$URI" --archive=/b/before-cleanup.gz --gzip
sudo docker run --rm -e KEEP="$KEEP" -e APPLY=yes -v ~/keep-only-users.js:/c.js:ro mongo:7 mongosh "$URI" --quiet /c.js
```
