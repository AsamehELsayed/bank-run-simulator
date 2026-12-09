# M0 — Foundation : detailed plan

> Written by the planning agent (Opus, effort medium) on 2026-12-09. The orchestrator adjusted the environment section after it found that C: was full.

## Goal
Set up an empty but fully wired monorepo:
- `backend/`: a Spring Boot modular monolith on Java 21. It has four empty Spring Modulith modules (`ledger`, `treasury`, `simulation`, `metrics`) plus an open `common` module, and Flyway is wired to PostgreSQL.
- `frontend/`: an Angular standalone app.
- At the root: a Postgres `docker-compose.yml`, GitHub Actions CI, a project `CLAUDE.md` with the money and architecture rules, and the dotfiles plus a README stub.

There is no business logic in M0. It proves that the toolchain works, that tests run on real Postgres through Testcontainers, and that the module boundaries hold.

## Pinned versions (checked 2026-12-09)
- **Spring Boot 4.2.0** (start.spring.io default) with **Spring Modulith 2.2.0 GA**. Initializr writes `2.2.0-M1`, so override the `spring-modulith.version` property.
- **Fallback pair:** Spring Boot **4.0.10** + Modulith **2.0.8**.
- Java 21 (Temurin), Maven wrapper (3.9.x), Testcontainers 2.x managed by Boot. Artifacts are `testcontainers-postgresql` and `testcontainers-junit-jupiter`; the class is `org.testcontainers.postgresql.PostgreSQLContainer`.
- `postgres:17-alpine`.
- Angular CLI **22.3.0**: standalone, zoneless, **Vitest + jsdom** (headless by default).
- Node 24, npm 11.
- Actions: `actions/checkout@v7`, `actions/setup-java@v6`, `actions/setup-node@v7`.

## Environment on this machine (IMPORTANT)
- The repo lives on **D:** (`D:\bank-run-simulator`). C: has almost no free space, so nothing may write to C:.
- JDK 21 is at `D:\Tools\jdk-21`. The system `JAVA_HOME` points to JDK 17.
- Every command starts with this **ENV** snippet (Git Bash):
```bash
export JAVA_HOME=/d/Tools/jdk-21 PATH="/d/Tools/jdk-21/bin:$PATH" TEMP=/d/Tools/tmp TMP=/d/Tools/tmp \
  MAVEN_OPTS="-Dmaven.repo.local=D:/Tools/m2repo -Djava.io.tmpdir=D:/Tools/tmp" \
  npm_config_cache=D:/Tools/npm-cache NG_CLI_ANALYTICS=false
java -version 2>&1 | grep -q '"21' || { echo "JDK 21 not active"; exit 1; }
```
- Docker's disk image is on C: (`%LOCALAPPDATA%\Docker\wsl\disk`). Before any `docker pull` or Testcontainers run, Docker Desktop's disk image location must be moved to D:, or C: must be freed. That is the user's action.
- Scratch downloads (e.g. `start.spring.io` zip) go to `/d/Tools/tmp`, never into the repo.

## Definition of Done
- [ ] `docker compose up -d --wait` brings Postgres 17 up healthy (db/user `bankrun`), and `pg_isready` succeeds.
- [ ] `cd backend && ./mvnw -B -ntp verify` is green. It runs `ModularityTests` and `HealthEndpointTests` (Testcontainers + `@ServiceConnection`). No H2 anywhere.
- [ ] Flyway applies `V1__baseline.sql`. A test asserts a successful `flyway_schema_history` row for version 1.
- [ ] `GET /actuator/health` returns 200 `"status":"UP"`. This is asserted in a test and checked live with curl against the compose DB.
- [ ] `cd frontend && npm run build` is green, and `npm test -- --watch=false` is green and headless.
- [ ] `.github/workflows/ci.yml` has a `backend` job (Temurin 21 + `./mvnw verify`), a `frontend` job (Node 24, `npm ci`, build, test) and a `compose-smoke` job. **Green on GitHub stays pending** until the user approves a push.
- [ ] `CLAUDE.md`, `.editorconfig`, `.gitignore`, `.gitattributes` and `README.md` (with `WIP`) exist.
- [ ] `git status` shows no `target/`, `node_modules/`, `.angular/` or `dist/`.

## Tasks
| ID | Task | Diff | Files (may touch) | Acceptance check | Depends on |
|----|------|------|-------------------|------------------|------------|
| M0.1 | Repo hygiene: `.gitignore`, `.gitattributes`, `.editorconfig`, README stub | H | `/.gitignore` `/.gitattributes` `/.editorconfig` `/README.md` | `test -f .editorconfig && grep -q WIP README.md && grep -q node_modules .gitignore && grep -q target .gitignore && git check-attr eol -- backend/mvnw \| grep -q 'eol: lf' && git check-attr eol -- backend/mvnw.cmd \| grep -q 'eol: crlf'` | — |
| M0.2 | Backend from start.spring.io, pin versions, `application.yml`, Flyway V1, Testcontainers config, `HealthEndpointTests` | H | `backend/**` except the module packages and `ModularityTests.java` | `ENV; grep -q '<version>4.2.0</version>' backend/pom.xml && grep -q '<spring-modulith.version>2.2.0</spring-modulith.version>' backend/pom.xml && ! grep -qi h2 backend/pom.xml && cd backend && ./mvnw -B -ntp verify` | — (needs Docker on D:) |
| M0.3 | Angular standalone app, shell component, headless Vitest | H | `frontend/**` | `ENV; cd frontend && npm run build && npm test -- --watch=false && ! grep -qi karma package.json` | — |
| M0.4 | `docker-compose.yml` + `.github/workflows/ci.yml` | H | `/docker-compose.yml` `/.github/workflows/ci.yml` | `docker compose config -q && docker compose up -d --wait && docker compose exec -T postgres pg_isready -U bankrun -d bankrun && MSYS_NO_PATHCONV=1 docker run --rm -v "$(pwd -W):/repo" -w /repo rhysd/actionlint:latest` | — (needs Docker on D:) |
| M0.5 | Project `CLAUDE.md` | S | `/CLAUDE.md` | `for k in double float "minor units" BigDecimal RoundingMode append-only SplittableRandom Testcontainers H2 events JAVA_HOME mvnw "npm test"; do grep -q "$k" CLAUDE.md \|\| { echo MISSING $k; exit 1; }; done` | — |
| M0.6 | Modulith skeleton: `package-info.java` per module + `ModularityTests` | S | `backend/src/main/java/com/bankrun/{ledger,treasury,simulation,metrics,common}/**`, `backend/src/test/java/com/bankrun/ModularityTests.java` | `ENV; cd backend && ./mvnw -B -ntp -Dtest=ModularityTests test && ls target/spring-modulith-docs/*.puml` | M0.2 |
| M0.7 | Integration run, live health check, glue fixes, DoD evidence | S | Files from M0.1–M0.6 (glue only) | Script under "M0.7" below | M0.1–M0.6 |

### Task notes

**M0.1:**
- `.gitattributes`: `* text=auto eol=lf`, `*.cmd`/`*.bat` with `eol=crlf`, `mvnw text eol=lf`, `backend/mvnw text eol=lf`, `*.jar`/`*.png`/`*.ico` as binary.
- `.gitignore`: Java/Maven `target/`; Node/Angular `node_modules/`, `dist/`, `.angular/`, `coverage/`; IDE `.idea/`, `*.iml`, `.vscode/*` but keep `!.vscode/extensions.json`; OS files; `.env`; `.claude/settings.local.json`. Do **not** ignore `.claude/skills/`.
- `.editorconfig`: lf and utf-8. Use 4 spaces for java/xml and 2 for ts/html/scss/json/yml/md. `*.cmd`/`*.bat` use crlf. Markdown keeps trailing whitespace.
- `README.md`: title, one paragraph, `**Status: WIP**`, and a disclaimer: an educational tool, not a regulatory model or financial advice.

**M0.2:**
1. Run `curl -fsSL "https://start.spring.io/starter.zip?type=maven-project&language=java&bootVersion=4.2.0&javaVersion=21&groupId=com.bankrun&artifactId=bankrun&name=bankrun&packageName=com.bankrun&dependencies=web,actuator,flyway,postgresql,data-jdbc,modulith,testcontainers" -o /d/Tools/tmp/bankrun.zip`, then `python -m zipfile -e /d/Tools/tmp/bankrun.zip backend/`.
2. Edit `pom.xml`:
   - Set `spring-modulith.version` to 2.2.0.
   - **Remove** `spring-modulith-starter-jdbc`. It needs the `event_publication` table, which comes in M1.
   - **Remove** the `spring-modulith-observability-*` dependencies (M5).
   - Set the description to "Bank Run Simulator backend".
3. Delete `HELP.md`, `application.properties`, `templates/` and `static/`.
4. Create `application.yml`:
   - `spring.application.name: bankrun`
   - datasource `${DB_URL:jdbc:postgresql://localhost:${POSTGRES_PORT:5432}/bankrun}`, with user and password `${DB_USERNAME:bankrun}` and `${DB_PASSWORD:bankrun}`
   - `spring.flyway.locations: classpath:db/migration`
   - `spring.threads.virtual.enabled: true`
   - expose `health,info`
   - `management.endpoint.health.probes.enabled: true`
5. Create `db/migration/V1__baseline.sql` containing comments only.
6. Tests:
   - In `TestcontainersConfiguration`, use `postgres:17-alpine` with `@ServiceConnection`.
   - Keep `TestBankrunApplication`.
   - Replace `BankrunApplicationTests` with `HealthEndpointTests`: `@SpringBootTest(RANDOM_PORT)` + `@Import(TestcontainersConfiguration.class)`. Use `java.net.http.HttpClient` to assert 200 and `"status":"UP"`. Add a second test with `JdbcTemplate` that checks the `flyway_schema_history` v1 success count is 1.
7. Do not touch the module packages.

**M0.3:**
1. Run `npx -y @angular/cli@22.3.0 new bankrun-ui --directory frontend --defaults --skip-git --style=scss --routing --ssr=false --ai-config=none --package-manager=npm --test-runner=vitest`. If the CLI rejects a flag, drop only that flag.
2. Make the shell template `<header><h1>{{ title() }}</h1><p>WIP</p></header><router-outlet />`, set `title = signal('Bank Run Simulator')`, and add a spec that asserts the `h1`.
3. Keep `package-lock.json`. No Karma, Chrome or Puppeteer.
4. No services or charts (those come in M4).

**M0.4:**
- `docker-compose.yml`:
  - `name: bankrun`, service `postgres` with `postgres:17-alpine`
  - env: DB `bankrun`, user `bankrun`, password `${POSTGRES_PASSWORD:-bankrun}`
  - port `${POSTGRES_PORT:-5432}:5432`, named volume `pgdata`
  - healthcheck runs `pg_isready` every 5s, timeout 3s, 10 retries
- `ci.yml`:
  - Triggers: push to `main` and pull requests. Set `permissions: contents: read` and concurrency with cancel-in-progress.
  - `backend` job: Temurin 21 with `cache: maven`, `chmod +x mvnw`, then `./mvnw -B -ntp verify`.
  - `frontend` job: node 24 with npm cache on `frontend/package-lock.json`, then `npm ci`, build, and `npm test -- --watch=false`.
  - `compose-smoke` job: `up --wait`, `pg_isready`, then `down -v` with `if: always()`.

**M0.5 — CLAUDE.md** (English, about 80–130 lines). Sections:
1. Project, with a link to `docs/PLAN.md` and the economic-run vs technical-run note.
2. Repo layout.
3. How to run on this Windows machine: the ENV snippet plus a PowerShell equivalent, the D:-only note, and the compose, backend, frontend and `NG_CLI_ANALYTICS` commands.
4. Money rules:
   - Never use `double`/`float`.
   - Cash is `long` minor units plus an ISO-4217 currency, and currencies never mix in one sum.
   - `BigDecimal` is built from String, with an explicit scale and `RoundingMode`; the DB type is `NUMERIC(9,6)`.
   - Postings are append-only, and corrections are reversing entries.
   - The postings of each journal entry sum to 0.
   - Idempotency is enforced by DB unique constraints.
   - Locks are taken in a fixed order (by account id).
5. Determinism: only seeded `SplittableRandom`.
6. Architecture: the modules and the ownership table. Modules talk via events, only top-level packages are module APIs, and `ModularityTests` must stay green.
7. Testing: Testcontainers, never H2. Test names end in `Tests`. jqwik comes from M1 on.
8. Frontend: standalone + signals, and it never computes money.
9. API: errors use `ProblemDetail`, and requests need an `Idempotency-Key`.
10. Workflow: milestones live in `docs/milestones/`. No secrets. Commit only when asked.

**M0.6:**
- `package-info.java` for `ledger`, `treasury`, `simulation` and `metrics`, each with Javadoc covering the module's responsibility and owned state, plus `@ApplicationModule(displayName=...)`. The intended dependency direction goes in the Javadoc only.
- `common` uses `@ApplicationModule(type = Type.OPEN)`.
- `ModularityTests`:
  - `ApplicationModules.of(BankrunApplication.class)`
  - `verify()`
  - all five modules are present
  - `Documenter` writes PlantUML
  - no Spring context, no Docker
- If a package that holds only `package-info.java` is not detected, add a package-private placeholder type per module and report it.

**M0.7 — integration script** (run in order, record the output):
```bash
ENV
docker compose up -d --wait && docker compose exec -T postgres pg_isready -U bankrun -d bankrun
(cd backend && ./mvnw -B -ntp verify)
(cd backend && ./mvnw -B -ntp -q spring-boot:run > /d/Tools/tmp/app.log 2>&1 &) ; for i in $(seq 1 60); do curl -fsS localhost:8080/actuator/health && break; sleep 2; done | grep -q '"status":"UP"'
docker compose exec -T postgres psql -U bankrun -d bankrun -tc "select version, success from flyway_schema_history"
# stop app: netstat -ano | grep :8080 → taskkill //PID <pid> //F
(cd frontend && npm ci && npm run build && npm test -- --watch=false)
MSYS_NO_PATHCONV=1 docker run --rm -v "$(pwd -W):/repo" -w /repo rhysd/actionlint:latest
git status --porcelain | grep -E 'target/|node_modules/|\.angular/|dist/' && echo LEAK || echo "ignores OK"
```
Fix glue only. No commit or push. When committing, use `git add --chmod=+x backend/mvnw`.

## Parallel groups
- **Group A (parallel):** M0.1, M0.3, M0.5. These don't need Docker.
- **Group B (once Docker is on D:):** M0.2 and M0.4, in parallel.
- **Then** M0.6, **then** M0.7.

## Risks
- **Version churn (Boot 4.2 / Modulith 2.2):** use the fallback pair above and note it in the learning notes.
- **Boot 4 and Testcontainers 2.x changed packages:** models trained on 1.x write the wrong imports. Use `HttpClient` in the health test.
- **JDK mismatch** gives "release 21 not supported". The ENV snippet in every command prevents it.
- **C: is full:** the Maven repo, npm cache, TEMP and Docker data all have to sit on D:.
- **Docker 29 needs a recent docker-java:** if needed, override `testcontainers.version` to the latest 2.x.
- **mvnw CRLF and exec bit:** handled by `.gitattributes`, `chmod` in CI, and `--chmod=+x` at commit time.
- **Angular CLI prompts:** `NG_CLI_ANALYTICS=false`, `--defaults`, `--ai-config=none`, `npx -y`.
- **Do not add Karma.** Vitest is headless already.
- **Port 5432 busy:** use `POSTGRES_PORT`.
- Host port changed to 5433 because 5432 is used by another project's container.
- **Pin `postgres:17-alpine`:** 18 moved the data directory.
- **Modulith may not detect an empty package:** use the placeholder fallback.
- **Remove the Modulith JDBC event registry** until M1.
- **Git Bash path mangling:** set `MSYS_NO_PATHCONV=1`.
- **"Green in CI"** needs a push, and the user approves it.

## Concepts the learning notes must cover
Monorepo layout · Spring Boot starters/auto-config (Boot 4 modular starters) · Maven wrapper, lifecycle, Surefire · BOMs and version overrides · Spring Modulith (modules, OPEN, verify, Documenter, events) · Flyway · Testcontainers vs H2 (locks, FOR UPDATE, NUMERIC) · Actuator health/probes · Docker Compose (healthcheck, `--wait`, env defaults) · Angular standalone/signals/zoneless/Vitest · GitHub Actions (jobs, caching, `npm ci`, CRLF/exec bit, actionlint) · CLAUDE.md as project rules.
