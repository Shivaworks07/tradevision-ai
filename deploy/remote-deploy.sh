#!/usr/bin/env bash
# Runs ON the server, called by .github/workflows/deploy.yml after it has copied the new image
# (tradevision:<sha>) and the files in deploy/ to /opt/tradevision.
#
#   bash remote-deploy.sh <sha>
#
# Switches the app to the new image, waits until it is ready (app up and MongoDB answering),
# and if it never gets there, puts the previous image back and fails the deploy.
# Also usable by hand to roll back:   bash remote-deploy.sh <older-sha>
set -euo pipefail

SHA="${1:?usage: remote-deploy.sh <sha>}"
cd /opt/tradevision

if [[ ! -f .env ]]; then echo "No /opt/tradevision/.env -- see deploy/README.md step 5." >&2; exit 1; fi
docker image inspect "tradevision:$SHA" >/dev/null

PREVIOUS="$(docker image inspect tradevision:current --format '{{.Id}}' 2>/dev/null || true)"

wait_ready() {
  # Up to 4 minutes: a cold Spring Boot start plus the first MongoDB connection.
  for _ in $(seq 1 48); do
    status="$(docker inspect --format '{{.State.Health.Status}}' "$(docker compose ps -q app)" 2>/dev/null || echo starting)"
    [[ "$status" == "healthy" ]] && return 0
    sleep 5
  done
  return 1
}

echo "==> Starting tradevision:$SHA"
docker tag "tradevision:$SHA" tradevision:current
docker compose up -d --remove-orphans

if wait_ready; then
  echo "==> tradevision:$SHA is ready"
  echo "$SHA" > DEPLOYED_SHA
  # Keep the 3 newest images for rollback; remove older ones.
  docker images tradevision --format '{{.Tag}} {{.CreatedAt}}' \
    | grep -vE '^(current|<none>) ' | sort -k2 -r | awk 'NR>3 {print $1}' \
    | xargs -r -I{} docker rmi "tradevision:{}" >/dev/null 2>&1 || true
  docker image prune -f >/dev/null
  exit 0
fi

echo "==> tradevision:$SHA did not become ready. Last log lines:" >&2
docker compose logs --tail 80 app >&2 || true
if [[ -n "$PREVIOUS" ]]; then
  echo "==> Rolling back to the previous image" >&2
  docker tag "$PREVIOUS" tradevision:current
  docker compose up -d
  wait_ready && echo "==> Previous version is running again" >&2 || echo "==> Previous version is not ready either; check the server" >&2
fi
exit 1
