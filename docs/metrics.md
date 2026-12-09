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
