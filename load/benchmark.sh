#!/usr/bin/env bash
# Runs one load test per reserve strategy against the compose PostgreSQL (database bankrun_bench, recreated per run).
# Usage: load/benchmark.sh            (needs: docker compose up -d --wait, and a packaged backend jar)
# Env: JAVA (default "java"), VUS, DURATION, CONFIGS ("label strategy shards virtualThreads;...").
set -euo pipefail
export MSYS_NO_PATHCONV=1
cd "$(dirname "$0")/.."
root="$(pwd -W 2>/dev/null || pwd)"
JAVA="${JAVA:-java}"
VUS="${VUS:-5000}"
DURATION="${DURATION:-60s}"
OUT="${OUT:-backend/target/benchmark}"
PORT=8181 # not 8080, so a dev backend can stay up; ops/prometheus.yml and withdrawals.js use the same port
CONFIGS="${CONFIGS:-pessimistic PESSIMISTIC 16 true;optimistic OPTIMISTIC 16 true;fastpath-1-shard SHARDED 1 true;sharded-16 SHARDED 16 true;pessimistic-no-vt PESSIMISTIC 16 false;sharded-16-no-vt SHARDED 16 false}"
jar="$(ls backend/target/bankrun-*.jar | head -1)"
mkdir -p "$OUT"
: > "$OUT/results.txt"

psql_() { docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U bankrun -At "$@"; }
k6_() { docker run --rm -i -e VUS="$1" -e DURATION="$2" -v "$root/load:/load:ro" grafana/k6:1.3.0 run -q /load/withdrawals.js; }

app_pid=""
trap '[ -n "$app_pid" ] && kill "$app_pid" 2>/dev/null || true' EXIT

IFS=';' read -ra configs <<< "$CONFIGS"
first=1
for config in "${configs[@]}"; do
  # let the sockets of the previous run leave TIME_WAIT, or the next run cannot connect
  [ -n "$first" ] || sleep "${COOLDOWN:-120}"
  first=""
  read -r label strategy shards vt <<< "$config"
  if curl -s -o /dev/null "http://localhost:$PORT"; then echo "port $PORT is already in use" >&2; exit 1; fi
  psql_ -d postgres -c "DROP DATABASE IF EXISTS bankrun_bench WITH (FORCE)" -c "CREATE DATABASE bankrun_bench" >/dev/null
  "$JAVA" -Xmx1g -jar "$jar" \
    --server.port="$PORT" \
    --server.tomcat.accept-count=5000 --server.tomcat.max-connections=10000 \
    --spring.datasource.url="jdbc:postgresql://localhost:${POSTGRES_PORT:-5433}/bankrun_bench" \
    --spring.datasource.hikari.maximum-pool-size=40 \
    --spring.threads.virtual.enabled="$vt" \
    --bankrun.ledger.reserve-strategy="$strategy" \
    --bankrun.ledger.reserve-shards="$shards" > "$OUT/$label-app.log" 2>&1 &
  app_pid=$!
  for _ in $(seq 60); do
    curl -sf http://localhost:$PORT/actuator/health >/dev/null && break
    kill -0 "$app_pid"
    sleep 1
  done

  k6_ 500 20s > "$OUT/$label-warmup.log" 2>&1          # warm-up, discarded
  k6_ "$VUS" "$DURATION" > "$OUT/$label-k6.log" 2>&1
  result="$(grep '^RESULT ' "$OUT/$label-k6.log" | cut -d' ' -f2-)"
  violations="$(psql_ -d bankrun_bench < load/reconcile.sql | awk -F'|' '{s+=$2} END {print s+0}')"
  conflicts="$(curl -s http://localhost:$PORT/actuator/prometheus | awk '/^bankrun_ledger_optimistic_conflicts_total/ {print $2}')"
  echo "$label $result violations=$violations conflicts=$conflicts" | tee -a "$OUT/results.txt"

  kill "$app_pid"
  wait "$app_pid" 2>/dev/null || true
  app_pid=""
done
