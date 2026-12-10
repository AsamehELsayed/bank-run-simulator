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
