# Measured numbers

Every number here was produced by a command that was actually run. These feed the README and the LinkedIn post (M6). Never add an estimate.

| Date | Milestone | Metric | Value | Command / source |
|---|---|---|---|---|
| 2026-12-09 | M0 | Backend tests | 6 passed (HealthEndpointTests 2, ModularityTests 4) | `cd backend && ./mvnw -B -ntp verify` |
| 2026-12-09 | M0 | Frontend unit tests | 2 passed (Vitest + jsdom) | `cd frontend && npm test -- --watch=false` |
| 2026-12-09 | M0 | HealthEndpointTests duration incl. Postgres container start | ~11–13 s | Surefire output |
| 2026-12-09 | M0 | Live `/actuator/health` against compose DB | `{"status":"UP"}` | `curl localhost:8080/actuator/health` |
| 2026-12-09 | M0 | GitHub Actions CI | not run yet (no push) | — |
