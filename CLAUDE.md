# Bank Run Simulator - project rules

These rules apply to every Claude session and every subagent working in this repo. Read them before touching code. They are non-negotiable unless the user says otherwise in chat.

## 1. Project

A simulator of a digital bank under a run: thousands of customers try to withdraw at once, and we measure whether the bank survives (liquidity waterfall, LCR, survival horizon, fire-sale losses). Full design: [docs/PLAN.md](docs/PLAN.md). The plan is written in Egyptian Arabic; code, commits and this file are English.

There are two different run types and they must never be mixed:
- **Economic run**: driven by a virtual clock. 48 simulated hours finish in seconds. Synthetic customers with seeded behaviour. Answers "does the bank survive?".
- **Technical run**: real HTTP load (k6 / Gatling) against the API in real time. Answers "p99 latency, throughput, zero ledger errors".

One ledger engine serves both modes. Never simulate customers as sleeping real threads.

## 2. Repo layout

- `backend/` - Spring Boot 4.2, Java 21, Maven wrapper (`./mvnw`), Spring Modulith. Base package `com.bankrun`.
- `frontend/` - Angular 22, standalone components, zoneless, Vitest + jsdom.
- `docs/` - `PLAN.md`, `milestones/` (plans + `STATUS.md`), `learning/` (notes), `adr/`, `metrics.md`.
- `docker-compose.yml` - PostgreSQL 17 for local runs (db/user `bankrun`).
- `.github/workflows/ci.yml` - backend, frontend and compose-smoke jobs.
- `.claude/skills/run-milestone/` - the skill that executes milestones.

## 3. Local dev on this Windows machine

On other machines and in CI none of the D: settings are needed: plain `./mvnw verify` / `npm ci`.

The compose Postgres listens on host port 5433 by default (5432 is often taken by another local Postgres); override with POSTGRES_PORT, and the backend reads the same variable.

C: is almost full. Everything must write to D: (JDK, Maven repo, npm cache, temp). The system JAVA_HOME is JDK 17, so always set JAVA_HOME to JDK 21 first.

Git Bash:
```bash
export JAVA_HOME=/d/Tools/jdk-21 PATH="/d/Tools/jdk-21/bin:$PATH" TEMP=/d/Tools/tmp TMP=/d/Tools/tmp \
  MAVEN_OPTS="-Dmaven.repo.local=D:/Tools/m2repo -Djava.io.tmpdir=D:/Tools/tmp" \
  npm_config_cache=D:/Tools/npm-cache NG_CLI_ANALYTICS=false
```

PowerShell:
```powershell
$env:JAVA_HOME='D:\Tools\jdk-21'; $env:PATH='D:\Tools\jdk-21\bin;'+$env:PATH
$env:TEMP='D:\Tools\tmp'; $env:TMP='D:\Tools\tmp'
$env:MAVEN_OPTS='-Dmaven.repo.local=D:/Tools/m2repo -Djava.io.tmpdir=D:/Tools/tmp'
$env:npm_config_cache='D:\Tools\npm-cache'; $env:NG_CLI_ANALYTICS='false'
```

Commands:
- Database: `docker compose up -d --wait`
- Backend tests + build: `cd backend && ./mvnw -B -ntp verify` (Docker must be running: tests use Testcontainers)
- Run the backend: `./mvnw spring-boot:run` (needs the compose DB), or run `TestBankrunApplication` (starts its own Testcontainers DB)
- Frontend: `cd frontend && npm ci && npm run build && npm test -- --watch=false`

Never write scratch files into the repo; use `/d/Tools/tmp`.

## 4. Money rules (non-negotiable)

- Never use `double` or `float` for money or rates. Not in Java, not in TypeScript calculations, not in SQL.
- Cash is `long` minor units (cents/piastres) plus an ISO-4217 `currency` (`CHAR(3)`) on every amount. Never mix currencies in one sum.
- Rates and ratios are `BigDecimal` built from a `String` (never `new BigDecimal(double)`), with an explicit scale and `RoundingMode` on every `divide` and `setScale`. Database type: `NUMERIC(9,6)`.
- Postings are append-only: no UPDATE, no DELETE. Corrections are reversing entries. Balances are derived, or a projection updated in the same transaction as the postings.
- The postings of each journal entry sum to 0.
- Idempotency is enforced by DB unique constraints (`idempotency_key UNIQUE`), not only by application code.
- Lock rows in a fixed order (by account id) to avoid deadlocks.
- Money or concurrency code gets a `ledger-guard` review before a milestone is closed.

## 5. Determinism

All randomness comes from a seeded `SplittableRandom` (split per customer/component). `Math.random()` and an unseeded `new Random()` are forbidden. The same seed plus the same scenario must give an identical result. Do not use wall-clock time inside the economic run; use the virtual clock.

## 6. Architecture

Modular monolith with Spring Modulith: modules `ledger`, `treasury`, `simulation`, `metrics`, plus `common` (an OPEN shared kernel). No microservices, no Kafka.

| State | Single owner (only writer) |
|---|---|
| Customer balances, journal entries | `ledger` |
| Assets (cash, bonds, loans) and selling them | `treasury` (through ledger entries) |
| Scenario, virtual clock, customer behaviour | `simulation` |
| Results and indicators | `metrics` (read-only on the rest) |

Rules:
- Commands that move money into the ledger (e.g. treasury posting a fire-sale, simulation posting withdrawals) are synchronous calls to the ledger module's top-level API inside the caller's transaction, so the posting and the decision commit atomically. Notifications and metrics use application events (@ApplicationModuleListener is async/after-commit and needs the event_publication table - added with spring-modulith-starter-jdbc in M1). Never call another module's internal packages.
- Only a module's top-level package is its API.
- `ModularityTests` (`ApplicationModules.of(...).verify()`) must stay green. Never weaken it to make a change pass.
- DB schema changes only through Flyway migrations (`V<n>__name.sql`); never edit an applied migration.

## 7. Testing

- Integration and concurrency tests use Testcontainers PostgreSQL (`postgres:17-alpine`, `@ServiceConnection`). Never H2: it differs from Postgres on row locks, `FOR UPDATE`, unique-constraint races and `NUMERIC`.
- Test class names end in `Tests` (e.g. `ModularityTests`, `HealthEndpointTests`).
- jqwik property tests are added from M1 (ledger invariants: entries sum to 0, balance never negative, replay by idempotency key).
- Bug fix = a failing test first. Concurrency claims need a real concurrent test, not reasoning.

## 8. Frontend

Standalone components and signals (zoneless). The frontend never computes money and has no business rules: it only formats values the API returns (minor units + currency). Money arithmetic in TS is forbidden.

## 9. API

- Errors are RFC 9457 `ProblemDetail`.
- Every endpoint that moves money requires an `Idempotency-Key` header (missing -> 400 ProblemDetail). Replay returns the stored result; never double-applies.
- Status codes follow docs/PLAN.md section 4 (201 / 200 replay / 409 / 423 / 503).

## 10. Workflow

- Milestones live in `docs/milestones/` (status in `STATUS.md`). Run them with the `run-milestone` skill.
- Learning notes go in `docs/learning/` and are written in Egyptian Arabic.
- Measured numbers go in `docs/metrics.md`. Never invent numbers: if it was not measured, it is not written.
- No secrets in the repo (`.env`, tokens, keys). Local DB credentials in compose are dev-only.
- Commit and push only when the user asks. Do not touch files outside your task's allowed list.
- Keep changes minimal and verified: run the task's acceptance check and show its output before claiming done.

## 11. Token budget (set by the user on 2026-12-10; overrides any skill)

The user's plan limit was exhausted mid-milestone by subagents. Never again:
- Implement inline. No planning or implementation subagents, never an Opus one. The final milestone review is the only subagent allowed, and it needs the user's yes in chat.
- Plans are max 150 lines. Read files by section; never load a whole large report or log.
- Maven always runs with `-q`, its log goes to `/d/Tools/tmp`, and only failure lines are read.
- Change files with the Edit tool, not with scripts embedded in shell commands.
- Run only the tests of the current task; full `verify` once, at the end of the milestone, in the background without checking on it (or ask the user to run it).
- One session per milestone, or per 2-3 tasks. Around 150k tokens of context, update the task table and tell the user to start a fresh session. A fresh session resumes from the plan file alone.
- At the end of a milestone run `python .claude/scripts/token_usage.py` and record its line in `docs/metrics.md`.
