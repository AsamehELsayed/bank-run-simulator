# M6 plan - Experiments + launch

Branch: `milestone/m6-experiments-launch` (from M5, `main` fast-forwarded to it).

## Decisions (not already in PLAN.md)

- **D1 - Reuse the engine.** An experiment is a batch of ordinary `sim_run`s executed by `RunEngine`.
  No second money path, no in-memory shortcut.
- **D2 - Heatmap axes.** `depositInsuranceCapMinor` (columns) x `behaviour.contagionPerHour` (rows).
  The uninsured share is not an input: it is measured from each run's t=0 `LiquidityReport` and shown per column.
- **D3 - Runner.** One experiment at a time (partial unique index on `status='RUNNING'`, else 503). Its own pool,
  `bankrun.experiment.parallelism` (default 4). `RunEngine.execute` returns an optional `RunSummary`
  (uninsured, deposits at t=0). Seeds are `baseSeed .. baseSeed+seeds-1`, the same in every cell
  (common random numbers).
- **D4 - Limits.** values per axis 1..6, seeds 1..20, total runs <= 200, customers 100..20000.
- **D5 - API.** `POST /api/experiments` (Idempotency-Key; 202 / 200 replay / 503 busy), `GET /api/experiments/{id}`
  -> status, progress, cells `{capMinor, contagionPerHour, completed, survived, survivalProbability,
  uninsuredShare}`. Ratios are scale-6 strings, FLOOR.
- **D6 - Restart.** A `RUNNING` experiment becomes `ABORTED` on startup.
- **D7 - Launch material.** `README.md`, screenshots/GIF in `docs/media/`, drafts in `docs/launch/`.
  Nothing is published or deployed without the user's yes. Deploy is skipped.

## Tasks

| Id | Tag | Task | Files | Acceptance check | Status |
|----|-----|------|-------|------------------|--------|
| T1 | S+ | Migration, experiment service, runner, controller | `V12__experiment.sql`, `simulation/**` | `ExperimentTests`, `ModularityTests` green | done (full `verify`: 373 run, 0 failures, 1 skipped) |
| T2 | S | Heatmap page | `frontend/src/app/experiment/**`, `api/**`, routes | `npm run build`, `npm test` | done (38 tests) |
| T3 | S | Real experiment run, numbers into metrics | `docs/metrics.md` | numbers come from `GET /api/experiments/{id}` | done |
| T4 | S | README + ADR-006 (experiment runner) | `README.md`, `docs/adr/` | quickstart commands run as written | done (`npm ci` not run) |
| T5 | H | Screenshots + GIF | `docs/media/` | files linked from README render | done |
| T6 | S | LinkedIn post + carousel drafts | `docs/launch/` | every number traces to `metrics.md` / `benchmarks.md` | done |

Closed 2026-12-11: final review (no critical or major; 3 minors fixed, the rest in `docs/learning/M6.md`), `verify` and frontend build/tests green.
