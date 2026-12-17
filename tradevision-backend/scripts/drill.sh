#!/usr/bin/env bash
# Recovery drills against a throwaway MongoDB and a local backend. Never touches a real database.
# Needs Docker, Java 21 and a built jar (mvn -DskipTests package). Run from anywhere.
set -euo pipefail
cd "$(dirname "$0")/.."

MONGO=tradevision-drill-mongo
IMAGE=mongo:7@sha256:2e7d41a1f44c2298ee549ab9be485f1e09fc80864b39d55b2a738d7bd8651208
PORT=27019
DB_IN_CONTAINER="mongodb://localhost:27017/trade_vision?directConnection=true"
LOG=$(mktemp)
APP_PID=""

cleanup() {
  [ -n "$APP_PID" ] && kill "$APP_PID" 2>/dev/null || true
  docker rm -f "$MONGO" >/dev/null 2>&1 || true
}
fail() { echo "DRILL FAILED: $*" >&2; tail -40 "$LOG" >&2; exit 1; }
health() { curl -s -o /dev/null -w '%{http_code}' --max-time 60 localhost:8080/actuator/health || true; }
wait_health() { for _ in $(seq 1 60); do [ "$(health)" = "$1" ] && return 0; sleep 3; done; fail "health never returned $1"; }
db() { docker exec "$MONGO" mongosh "$DB_IN_CONTAINER" --quiet --eval "$1"; }
start_app() {
  SPRING_PROFILES_ACTIVE=local SPRING_MONGODB_URI="mongodb://localhost:$PORT/trade_vision?directConnection=true" \
    java -jar target/tradevision-backend-*.jar >>"$LOG" 2>&1 &
  APP_PID=$!
  wait_health 200
}
trap cleanup EXIT

docker run -d --name "$MONGO" -p 127.0.0.1:$PORT:27017 "$IMAGE" --replSet rs0 >/dev/null
for _ in $(seq 1 30); do docker exec "$MONGO" mongosh --quiet --eval 'rs.initiate()' >/dev/null 2>&1 && break; sleep 2; done
start_app

echo "== Drill 1: backup, lose the database, restore"
db 'db.positions.insertOne({_id:"drill-position", userId:"drill", entryOrderId:"drill-entry", status:"CLOSED"});
    db.orders.insertOne({_id:"drill-order", userId:"drill", clientOrderId:"drill-client", status:"FILLED"})' >/dev/null
docker cp scripts/backup.sh "$MONGO":/tmp/backup.sh
docker cp scripts/restore.sh "$MONGO":/tmp/restore.sh
docker exec -w /tmp -e MONGODB_URI="$DB_IN_CONTAINER" "$MONGO" bash backup.sh
db 'db.dropDatabase()' >/dev/null
ARCHIVE=$(docker exec "$MONGO" bash -c 'ls /tmp/backups/*.archive.gz')
echo restore | docker exec -i -w /tmp -e MONGODB_URI="$DB_IN_CONTAINER" "$MONGO" bash restore.sh "$ARCHIVE"
[ "$(db 'db.positions.countDocuments({_id:"drill-position"}) + db.orders.countDocuments({_id:"drill-order"})')" = 2 ] \
  || fail "restored records are missing"
[ "$(db 'try { db.positions.insertOne({userId:"drill", entryOrderId:"drill-entry", status:"CLOSED"}); print("accepted") } catch (e) { print("rejected") }')" = rejected ] \
  || fail "unique index on positions.entryOrderId was not restored"

echo "== Drill 2: kill the backend without warning, start it again"
kill -9 "$APP_PID"; wait "$APP_PID" 2>/dev/null || true
start_app

echo "== Drill 3: database outage and recovery"
docker stop "$MONGO" >/dev/null
wait_health 503
docker start "$MONGO" >/dev/null
wait_health 200

echo "All drills passed."
