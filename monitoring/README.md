# Monitoring

Prometheus (metrics and alert rules), Alertmanager (chat alerts) and Grafana (dashboard).

1. Set `METRICS_TOKEN` on the backend (`openssl rand -hex 32`) and restart it. Without it the metrics endpoint refuses everyone.
2. `cp .env.example .env` and fill in the same token, a Slack webhook URL and a Grafana password.
3. `docker compose up -d`
4. Dashboard: http://localhost:3000 (user `admin`), dashboard "TradeVision". Rules: http://localhost:9090/alerts.

Ports listen on localhost only. From another machine, use an SSH tunnel: `ssh -L 3000:localhost:3000 your-server`.

If this runs on the same machine as the backend, it cannot alert when that whole machine is down.
To cover that, run it on a second machine and point `prometheus.yml` at the backend's address.

Stock bot gauges, alerts and what to do about each alert: `tradevision-backend/docs/STOCK_BOT_OPERATIONS.md`.
