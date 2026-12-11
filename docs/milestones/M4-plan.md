# M4 plan — Angular dashboard

Goal (PLAN.md §M4): start a run from the UI and watch it live (SSE), then read its report and the bank's
balance sheet. The frontend only formats values the API returns.

Branch: `milestone/m4-dashboard`, cut from `milestone/m3-scenario-engine` (main still stops at M1; M4 needs the M3 API).

## API surface used (already exists, no backend change planned)

| Call | Use |
|---|---|
| `GET /api/scenarios`, `GET /api/scenarios/{id}` | scenario picker, defaults for the levers |
| `POST /api/scenarios` | custom scenario when a behaviour lever (contagion, shock) changes |
| `POST /api/scenarios/{id}/runs` + `Idempotency-Key` | start (seed, customers, durationHours, policy override) |
| `GET /api/runs/{id}` | run status, `bankId` |
| `GET /api/runs/{id}/stream` (SSE: `snapshot`, `end`) | live charts |
| `GET /api/runs/{id}/report` (409 until finished) | report page |
| `GET /api/banks/{id}/liquidity` | balance-sheet view |

## Decisions not in PLAN.md

1. **Typed client is hand-written, not OpenAPI-generated.** The backend has no springdoc yet, and springdoc
   support for Spring Boot 4.2 is unverified. `api/models.ts` mirrors the Java records 1:1 (field names and
   types), and a spec pins them against JSON fixtures shaped like real responses. Codegen is a known issue for
   M5/M6, not hidden.
2. **Charts are hand-rolled SVG** (no chart library): five small line charts, zero new dependencies. Pixel
   geometry converts values with `Number()` only to place points; every number a user *reads* is the API's own
   string or minor-unit value, formatted by `format.ts`.
3. **Money formatting is string-based.** `formatMinor(minor, currency)` inserts the decimal point by slicing the
   digit string (minor-unit exponent from `Intl` currency data), and groups thousands. No division, no float.
4. **Rate sliders work on integer millionths** (`ppm`) and are rendered to the API's 6-decimal string by
   zero-padding (`ppmToRate(33000) === "0.033000"`). No float ever reaches the request body.
5. **Insurance cap is a preset select** of minor-unit values (0, 250k, 1M, unlimited-ish 10^13), so the UI
   never multiplies major units into minor units.
6. **SSE via `EventSource`** wrapped in `RunStreamService`, state held in signals; the browser reconnects with
   `Last-Event-ID` on its own, and the backend replays from there. Snapshots are de-duplicated by `simTime`.
7. **Idempotency-Key** = `crypto.randomUUID()` generated once per form submit (a double-click replays).
8. **Dev proxy** `proxy.conf.json`: `/api` → `http://localhost:8080` (no CORS change on the backend).
9. Errors: RFC 9457 `ProblemDetail` → `detail` shown in the form; 503 `simulation-busy` shown as "try later".

## Pages (routes)

| Route | Component | Content |
|---|---|---|
| `/` | `ScenarioBuilder` | scenario select + levers + Start |
| `/runs/:id` | `LiveRun` | status chip, KPI tiles, 5 charts, link to report/balance sheet when done |
| `/runs/:id/report` | `RunReportPage` | final figures table |
| `/banks/:id` | `BalanceSheet` | assets vs liabilities, LCR, survival horizon |

## Tasks

| ID | Tag | Files | Acceptance check | Done |
|---|---|---|---|---|
| T1 | H | `app.ts/html/scss`, `app.routes.ts`, `app.config.ts`, `proxy.conf.json`, `angular.json` | `npm run build` ok | ✅ |
| T2 | H | `api/models.ts`, `api/bankrun-api.ts`, `api/format.ts` + specs | specs green (format + client with `HttpTestingController`) | ✅ |
| T3 | S | `live/run-stream.service.ts` + spec | spec with a fake `EventSource`: dedup, `end` closes, error state | ✅ |
| T4 | S | `live/line-chart.ts`, `live/live-run.ts` + spec | chart spec renders a path; live page spec shows KPIs from stream | ✅ |
| T5 | S | `builder/scenario-builder.ts` + spec | spec: overrides body, rate strings, validation disables Start | ✅ |
| T6 | H | `report/run-report.ts`, `bank/balance-sheet.ts` + specs | specs render API values; 409 shows "not finished" | ✅ |
| T7 | H | manual live run | backend + `ng serve`, run SVB_LIKE end to end, mobile width check | ✅ |

## DoD (verified 2026-12-11)

| DoD item | Result | Evidence |
|---|---|---|
| full run from the UI, live | ✅ | SVB-like, 10 000 customers, seed 42 started from `/`; live page streamed to h39, `end` → FAILED (INSOLVENT); report + balance sheet pages loaded from the real backend |
| responsive | ✅ | 375×812: `scrollWidth === innerWidth === 375` on `/`, `/runs/1`, `/banks/1` |
| `ng test` green | ✅ | `ng test --watch=false`: 9 files, 30 tests passed; `npm run build` ok (253 kB initial) |
| no money computation in frontend | ✅ | grep for `* 100`, `/ 100`, `parseFloat`, `toFixed(2)`, `Math.random` in non-spec `src/app`: none; `Number(` only for ids, ppm parsing, and chart geometry (decision 2) |

Found during T7 and fixed: `[value]` on `<select>` was applied before its `@for` options existed, so the insurance
cap showed "0.00 USD". Now `[selected]` per option, with a spec.
Custom-scenario path: the UI's `customParams` shape was POSTed by hand to `/api/scenarios` → 201.
No backend file changed in M4, so the backend `verify` from M3 still stands.
