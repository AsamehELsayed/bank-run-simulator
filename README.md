# Bank Run Simulator

A digital bank under a run: thousands of customers try to withdraw at once, and the simulator shows whether the
bank survives, when it fails and why. Java 21, Spring Boot 4.2, Angular 22, PostgreSQL 17.

![Survival heatmap](docs/media/heatmap.png)

## What it does

- **Double-entry ledger** with append-only postings, idempotent withdrawals and ordered row locks.
- **Treasury**: a liquidity waterfall (cash, bond sales at a haircut, central bank facility), LCR, survival
  horizon, fire-sale losses and bank failure.
- **Scenario engine**: seeded customers, contagion and a virtual clock. The same seed and scenario give the same
  result hash.
- **Live dashboard** over Server-Sent Events, with policy levers.
- **Experiments**: survival probability over deposit insurance cap and contagion, several seeds per cell.
- **Load tests** with k6 and a reconciliation script that checks the ledger afterwards.

Customers and banks are synthetic. Educational tool only: not a regulatory model and not financial advice.

## Quickstart

Needs Docker, JDK 21 and Node 24.

```bash
docker compose up -d --wait
cd backend && ./mvnw spring-boot:run
```

In a second terminal:

```bash
cd frontend && npm ci && npm start
```

Open http://localhost:4200. Start a run under **New run**, or a grid under **Experiments**.

Postgres listens on host port 5433; set `POSTGRES_PORT` to change it (the backend reads the same variable).

## Live run

![Live run](docs/media/live-run.png)

## Design

```mermaid
flowchart LR
  UI[Angular] -->|REST and SSE| API[Spring Boot]
  K6[k6] -->|REST| API
  API --> SIM[simulation]
  API --> LED[ledger]
  SIM --> LED
  SIM --> TRE[treasury]
  TRE --> LED
  MET[metrics] -.listens to.-> SIM
  LED --> DB[(PostgreSQL)]
```

A modular monolith checked by Spring Modulith. Each piece of state has one writer.

Money rules: `long` minor units with an ISO-4217 currency, `BigDecimal` rates with explicit rounding, no floats,
no UPDATE or DELETE of postings, idempotency enforced by a unique constraint.

## Measured

On one laptop, with the database and the load generator on the same machine:

| 200 concurrent users | settled req/s | p99 |
|---|---|---|
| pessimistic locking (baseline) | 43 | 14.3 s |
| optimistic locking with retry | 8 | 2.6 s |
| sharded cash reserve, 16 shards | 250 | 2.2 s |

Sharding is opt-in; the default is still pessimistic locking. One run per row, and the machine is noisy. Setup, caveats and the 5000-user runs: [docs/benchmarks.md](docs/benchmarks.md).

Known limit: the target of a 100,000-customer, 48-hour run in under 30 seconds is not met (64 to 83 seconds).

## Docs

- [Plan](docs/PLAN.md) (Egyptian Arabic) and [milestones](docs/milestones/STATUS.md)
- Decisions: [docs/adr](docs/adr)
- Measured numbers: [docs/metrics.md](docs/metrics.md)
- Learning notes (Egyptian Arabic): [docs/learning](docs/learning)

## Tests

```bash
cd backend && ./mvnw verify          # needs Docker (Testcontainers)
cd frontend && npm test -- --watch=false
```
