# Load test: the cash reserve hot row (M5)

Measured on 2026-12-11. Reproduce with `docker compose up -d --wait`, `cd backend && ./mvnw -DskipTests package`,
then `VUS=200 DURATION=60s load/benchmark.sh` and `VUS=5000 DURATION=90s load/benchmark.sh`.

## Setup

- Laptop: AMD Ryzen 7 5800H (16 threads), 13.9 GB RAM, Windows 11. Backend on the host (JDK 21, `-Xmx1g`,
  Hikari pool 40); PostgreSQL 17 and k6 1.3.0 in Docker Desktop (6.7 GB VM) **on the same machine**.
- One fresh database and one bank per run: 1000 customers, all assets in cash, so no waterfall.
- Each request withdraws 1.00 EGP from a random customer. No think time. A 20 s / 500-user warm-up is discarded.
- One run per cell, and the machine is noisy: the same configuration moved by up to about 60% between two sessions
  on the same day (sharded 16 without virtual threads: 211 and 345 req/s at 200 users). Trust the multiples, not
  small differences.
- A single uncontended withdrawal takes about 24 ms here (about 20 round trips into the Docker VM).

`req/s` counts settled withdrawals only; p50/p99 are of settled withdrawals only. `503` = the API refused
(`ledger-busy`), `none` = no HTTP answer (mostly connection refused, also client timeout). `none` counts attempts:
a refused virtual user retries at once, so the number swings widely and is not a count of customers.
Raw output of these runs is in [load/results](../load/results).

## 200 concurrent users

| Configuration | req/s | p50 | p99 | 503 | none | violations |
|---|---|---|---|---|---|---|
| pessimistic (baseline) | 43 | 2.6 s | 14.3 s | 0 | 0 | 0 |
| optimistic + retry | 8 | 1.1 s | 2.6 s | 2776 | 180 | 0 |
| fast path, 1 shard | 69 | 1.6 s | 11.5 s | 0 | 0 | 0 |
| sharded, 16 shards | 250 | 0.5 s | 2.2 s | 0 | 0 | 0 |
| pessimistic, virtual threads off | 60 | 1.9 s | 11.1 s | 0 | 0 | 0 |
| sharded 16, virtual threads off | 345 | 0.4 s | 1.7 s | 0 | 0 | 0 |

## 5000 concurrent users

| Configuration | req/s | p50 | p99 | 503 | none | violations |
|---|---|---|---|---|---|---|
| pessimistic (baseline) | 51 | 25.5 s | 54.6 s | 9170 | 3615 | 0 |
| optimistic + retry | 10 | 6.0 s | 26.6 s | 15335 | 17142 | 0 |
| fast path, 1 shard | 45 | 28.0 s | 55.3 s | 9043 | 19629 | 0 |
| sharded, 16 shards | 173 | 13.4 s | 39.2 s | 2153 | 61729 | 0 |
| pessimistic, virtual threads off | 20 | 30.8 s | 58.1 s | 0 | 56714 | 0 |
| sharded 16, virtual threads off | 311 | 13.5 s | 16.5 s | 0 | 1218 | 0 |

5000 users is far beyond what this machine serves: every configuration is saturated and system CPU is near 100%.

## What the numbers say

- **Sharding the reserve is the gain**: 3 to 6 times the baseline here (43 -> 250 at 200 users, 51 -> 173 at 5000;
  an earlier session gave 58 -> 225 and 53 -> 232). Dropping the treasury-account locks alone (1 shard) gains much
  less (43 -> 69), so the single reserve row was the main limit.
- **Optimistic locking is the worst choice for a hot row**: about 45,000 to 64,000 version conflicts per run, each
  one a whole transaction thrown away. Its low p99 is only of the few requests that succeeded.
- **Virtual threads did not raise throughput here.** With them off it was higher in three of the four pairs, and
  clearly lower only for the baseline at 5000 users (51 -> 20). With them off, overload also shows up as
  unanswered connections (Tomcat's 200 threads are all busy) instead of 503. One run per cell cannot say more.
- **Every run passed [reconcile.sql](../load/reconcile.sql)** (8 checks): no unbalanced entry, no projection drift,
  no negative balance, every settled request has exactly one entry of the right amount, none settled after the bank
  failed.

## Bug found by the load test

When all 40 connections were busy for 30 s, starting a transaction threw `CannotCreateTransactionException`,
which the API answered with 500. It now answers 503 with `Retry-After`
(`LedgerProblemHandlerTests`). The tables above were measured after the fix.

## Grafana

![Grafana dashboard during the runs](grafana-m5.png)

The window is the last hour of runs behind the tables above (no `500` responses).
