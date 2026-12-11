# M5 plan - load test, hot-row optimisation, observability

Branch: `milestone/m5-load-observability` (from `milestone/m4-dashboard`).

## Tasks

| ID | Tag | Task | Files | Acceptance check | Status |
|----|-----|------|-------|------------------|--------|
| T1 | S | Prometheus registry, histograms, custom meters (lock wait, retries, fallbacks) | pom.xml, application.yml, ledger | `/actuator/prometheus` shows the meters (test) | done |
| T2 | S+ | Reserve strategies: PESSIMISTIC / OPTIMISTIC / SHARDED | ledger, V11 migration | concurrency tests per strategy | done |
| T3 | H | Prometheus + Grafana in compose (profile `obs`), provisioned dashboard | docker-compose.yml, ops/ | targets up, dashboard loads | done |
| T4 | H | k6 script, 5k VUs | load/withdrawals.js | smoke run, 0 unexpected statuses | done |
| T5 | S | Benchmark harness + reconciliation SQL + report | load/benchmark.sh, load/reconcile.sql, docs/benchmarks.md | real table, 0 violations per run | done |
| T6 | - | Grafana screenshot, ADR-005, learning notes, review | docs/ | DoD table | done |

## Decisions

- Strategy: `bankrun.ledger.reserve-strategy` (default PESSIMISTIC = M1-M4 behaviour), `bankrun.ledger.reserve-shards` (default 16).
- OPTIMISTIC and SHARDED are a **fast path** for the plain approve case only. Anything else (shortfall, missing shard,
  insufficient funds) ends the fast transaction without writing and runs the existing pessimistic path.
- The fast path does not lock the 7 treasury accounts. Safety rule: a bank is failed only by a transaction holding
  every reserve row, so the fast path reads status **after** it holds its reserve row lock.
- OPTIMISTIC: no lock on the reserve read; the versioned UPDATE is the last write. Version conflict or deadlock ->
  retry (max `reserve-max-retries`), then 503.
- SHARDED: shards are `CASH_RESERVE` accounts with `account.shard_no` 1..n-1 (0 = primary). Shard = accountId % n.
  The slow path (and the batch API) sweeps all shards into the primary first, then spreads the cash again.
  Sweep/spread are journal entries (kind `RESERVE_TRANSFER`), so the ledger stays append-only and reconcilable.
  Shards are created lazily by the first slow path.
- SHARDED with 1 shard is a benchmark variant: it separates "fewer locks" from "sharding".
- Benchmark: separate database `bankrun_bench`, fresh per run; same Hikari pool for all runs; warm-up discarded;
  k6 and Prometheus/Grafana run in Docker, backend on the host.
- Reconciliation: unbalanced entries, trial balance, projection drift, negative balance, one entry of the right amount per settled request,
  no entry without a request, settled-after-failure.
