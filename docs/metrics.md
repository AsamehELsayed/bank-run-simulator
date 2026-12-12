# Measured numbers

Every number here was produced by a command that was actually run. These feed the README and the LinkedIn post (M6). Never add an estimate.

| Date | Milestone | Metric | Value | Command / source |
|---|---|---|---|---|
| 2026-12-09 | M0 | Backend tests | 6 passed (HealthEndpointTests 2, ModularityTests 4) | `cd backend && ./mvnw -B -ntp verify` |
| 2026-12-09 | M0 | Frontend unit tests | 2 passed (Vitest + jsdom) | `cd frontend && npm test -- --watch=false` |
| 2026-12-09 | M0 | HealthEndpointTests duration incl. Postgres container start | ~11–13 s | Surefire output |
| 2026-12-09 | M0 | Live `/actuator/health` against compose DB | `{"status":"UP"}` | `curl localhost:8080/actuator/health` |
| 2026-12-09 | M0 | GitHub Actions CI | not run yet (no push) | — |
| 2026-12-09 | M1 | Backend tests | 126 passed, 0 failures | `cd backend && ./mvnw -B -ntp verify` |
| 2026-12-09 | M1 | 1000 concurrent withdrawals on one account (virtual threads, Hikari pool 10, single hot CASH_RESERVE row) | 5428 / 5317 / 5385 ms (3 runs) | `WithdrawalConcurrencyTests` → `M1_METRIC withdrawals_1000_ms` |
| 2026-12-09 | M1 | Same-key HTTP race: 50 identical POSTs | 1 × 201, 49 × 200, identical bodies, 1 journal entry | `IdempotencyRaceTests` |
| 2026-12-09 | M1 | Invariant violations across 20 seeds × 200 random ops | 0 | `LedgerInvariantsTests` |
| 2026-12-10 | M2 | Backend tests | 244 passed, 0 failures | `cd backend && ./mvnw -B -ntp verify` (after review fixes) |
| 2026-12-10 | M2 | 300 concurrent withdrawals on a treasury-managed bank, waterfall triggers, bank survives (9 locked rows per withdrawal) | 6030 / 5440 / 5414 / 7477 ms (4 runs) | `WaterfallConcurrencyTests` → `M2_METRIC waterfall_withdrawals_300_ms` |
| 2026-12-10 | M2 | Same, bank fails INSOLVENT mid-run | 7402 / 7011 / 6778 / 9293 ms (4 runs); exactly 1 BankFailed event | `M2_METRIC waterfall_insolvent_300_ms` |
| 2026-12-10 | M2 | Same, bank fails ILLIQUID mid-run | 7917 / 7989 / 7403 / 14775 ms (4 runs); exactly 1 BankFailed event | `M2_METRIC waterfall_illiquid_300_ms` |
| 2026-12-10 | M2 | M1 1000-withdrawal test in the full M2 suite | 9075 / 9163 / 7382 / 9559 ms (4 runs; slower and noisier than M1's 5317–5428 ms) | `M1_METRIC withdrawals_1000_ms` |
| 2026-12-10 | M2 | Deadlocks / lock timeouts in all concurrency runs | 0 | `WaterfallConcurrencyTests` |
| 2026-12-10 | M2 | Invariant 2 (A = L + E) across 10 seeds × 150 random DB ops | 0 violations; 202 waterfall settlements, 2 ILLIQUID + 4 INSOLVENT failures | `BalanceSheetInvariantsTests` → `M2_METRIC invariants_coverage` |
| 2026-12-10 | M2 | LCR / survival hand vectors Ex1–Ex4 | exact match (e.g. Ex1 LCR 1.538461; Ex2 14 h vs Ex3 720 h with CB on) | `LiquidityCalculatorTests` |
| 2026-12-10 | M3 | 100k-customer 48 h run, Rumor / SVB-like (target < 30 s: **not met**) | 64324 ms / 83168 ms (1 run each) | `RunPerformanceTests` with `-Dbankrun.perf=true` → `M3_METRIC run_*_100k_ms` |
| 2026-12-11 | M3 | Same 100k runs after pre-allocating ids with one sequence lookup per batch (target < 30 s: **still not met**). Before, same day, with `auto_explain` on: 65576 / 82546 ms | 61025 ms / 79390 ms (1 run each) | `RunPerformanceTests` with `-Dbankrun.perf=true` |
| 2026-12-11 | M3 | Rumor setup transaction, per-row database checks: FK triggers on the bulk inserts / deferred balance trigger at COMMIT (before the change) | ≈ 23 s / 12 s | PostgreSQL `auto_explain` with `log_triggers` (temporary, not committed) |
| 2026-12-11 | M3 | Same 100k runs with set-based ledger checks (V14), 2 runs each (target < 30 s: Rumor met with no margin, SVB-like **not met**) | 29962, 29701 ms / 34015, 34112 ms | `RunPerformanceTests` with `-Dbankrun.perf=true` |
| 2026-12-11 | M3 | Statement cost in the same 100k runs, before this change (`pg_stat_statements`, temporary): commit-time balance check with stale planner statistics (Rumor) / two full scans per hourly snapshot / reserve-id lookup whose generic plan skipped the partial index (SVB-like) | 1569 calls 5531 ms / 49 × 2 calls 7109 ms (Rumor) / 490 calls 4396 ms | `pg_stat_statements` with `track=all` (temporary, not committed) |
| 2026-12-11 | M3 | Same 100k runs after ANALYZE once after setup, one-scan snapshot (`LedgerService.position`), literal type in the reserve lookup; fresh database, 2 runs each (target < 30 s: **met**) | 19230, 19218 ms / 26230, 25006 ms | `RunPerformanceTests` with `-Dbankrun.perf=true` |
| 2026-12-12 | M3 | Claude token usage of the run-speed session (perf + ledger-guard fixes): first context / median / max; cache read / write / output | 85k / 162k / 216k; 11.6M / 0.46M / 0.06M (76 calls, 0 in subagents) | `python .claude/scripts/token_usage.py` |
| 2026-12-11 | M3 | One batch of 20k withdrawals / 1000 HTTP-path withdrawals with V14 (1 `verify` run) | 871 ms / 8995 ms | `M3_METRIC batch_settle_20k_ms`, `M1_METRIC withdrawals_1000_ms` |
| 2026-12-10 | M3 | Open 100k funded accounts / create a 100k bulk bank | 47058–49093 ms / 38880 ms | `BatchLedgerServiceTests`, `BulkBankTests` |
| 2026-12-10 | M3 | One batch of 20k withdrawals | 7614–7933 ms | `BatchLedgerServiceTests` → `batch_settle_20k_ms` |
| 2026-12-10 | M3 | SVB-like, 20k customers, seeds 1–3: outflow at 24 h / failure | 0.2866, 0.2745, 0.2878 / sim hours 32.3, 44.7, 46.2 (INSOLVENT) | `ScenarioCalibrationTests` → `calib_SVB_LIKE_*` |
| 2026-12-11 | M3 | Claude token usage of the M3 session, before the cuts: first context / median / max; cache read / write / output | 107k / 204k / 367k; 28.0M / 2.38M / 0.49M (157 calls, 68 in subagents) | `python .claude/scripts/token_usage.py` |
| 2026-12-11 | M4 | Frontend unit tests | 36 passed in 9 files (after review fixes) | `cd frontend && npx ng test --watch=false` |
| 2026-12-11 | M4 | Production build, initial bundle | 253.24 kB raw / 68.77 kB transfer | `cd frontend && npm run build` |
| 2026-12-11 | M4 | Live run started from the UI: SVB-like, 10k customers, seed 42 | FAILED INSOLVENT at h39; outflow at 24 h 30.83 %; fire-sale losses 221,014,710.92 USD | browser at `/runs/1`, `/runs/1/report` |
| 2026-12-11 | M4 | Horizontal overflow at 375 px width (`/`, `/runs/1`, `/banks/1`) | none (`scrollWidth` = 375) | browser, mobile viewport |
| 2026-12-11 | M4 | Claude token usage of the M4 session: first context / median / max; cache read / write / output | 86k / 151k / 210k; 8.92M / 0.30M / 0.09M (68 calls, 9 in subagents) | `python .claude/scripts/token_usage.py` |
| 2026-12-11 | M5 | Settled withdrawals/s, 200 users: pessimistic / optimistic / 1 shard / 16 shards (one run each) | 43 / 8 / 69 / 250; p99 14.3 / 2.6 / 11.5 / 2.2 s | `load/benchmark.sh`, see `docs/benchmarks.md` |
| 2026-12-11 | M5 | Settled withdrawals/s, 5000 users: pessimistic / 16 shards (saturated machine) | 51 / 173; p99 54.6 / 39.2 s | `load/benchmark.sh` |
| 2026-12-11 | M5 | Reconciliation violations over the 12 final load runs | 0 | `load/reconcile.sql` |
| 2026-12-11 | M5 | Backend tests after review fixes | 371 run, 0 failures, 0 errors, 1 skipped | `./mvnw -q verify` |
| 2026-12-11 | M5 | Claude token usage up to the review step: first context / median / max; cache read / write / output | 87k / 206k / 240k; 8.43M / 0.24M / 0.07M (46 calls, 0 in subagents) | `python .claude/scripts/token_usage.py` |
| 2026-12-11 | M5 | Claude token usage at milestone close: first context / median / max; cache read / write / output | 87k / 208k / 266k; 12.52M / 0.49M / 0.10M (71 calls, 7 in subagents) | `python .claude/scripts/token_usage.py` |
| 2026-12-11 | M6 | Experiment #1: SVB-like, 4 caps x 5 contagion levels x 5 seeds, 2000 customers per run | 100 of 100 runs completed in 144 s (parallelism 4) | `GET /api/experiments/1`; duration from `experiment.finished_at - created_at` |
| 2026-12-11 | M6 | Experiment #1 survival (of 5 seeds) at contagion 1% / 2% / 3.3% / 5% / 8% per hour: caps 0, 250k and 1M USD (uninsured share 100% / 84.4% / 65.8%) | 5 / 5 / 2 / 0 / 0, same for all three caps | `GET /api/experiments/1` |
| 2026-12-11 | M6 | Same, every deposit insured (uninsured share 0%) | 5 / 5 / 5 / 5 / 1 | `GET /api/experiments/1` |
| 2026-12-11 | M6 | Backend tests | 373 run, 0 failures, 0 errors, 1 skipped | `./mvnw -q verify` |
| 2026-12-11 | M6 | Frontend unit tests | 38 passed in 10 files | `cd frontend && npm test -- --watch=false` |
| 2026-12-11 | M6 | Backend tests after review fixes (two stale `Tmp*` surefire reports from earlier sessions excluded) | 372 run, 0 failures, 0 errors, 1 skipped | `./mvnw -q verify` |
| 2026-12-11 | M6 | Frontend unit tests after review fixes | 40 passed in 10 files | `cd frontend && npm test -- --watch=false` |
| 2026-12-11 | M6 | Claude token usage of the closing session: first context / median / max; cache read / write / output | 88k / 106k / 121k; 1.98M / 0.18M / 0.02M (21 calls, 6 in subagents) | `python .claude/scripts/token_usage.py` |
