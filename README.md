# Bank Run Simulator

A simulator of a digital-bank run: a virtual-clock economic simulation of thousands of customers withdrawing at once, combined with a real concurrency load test on a double-entry ledger, measuring liquidity-crisis resilience (LCR, survival horizon). Built with Spring Boot, Angular and PostgreSQL.

**Status: WIP**

Educational tool only: not a regulatory model and not financial advice.

See [docs/PLAN.md](docs/PLAN.md) for the project plan.

## Run locally

```bash
docker compose up -d --wait          # Postgres on localhost:5433
cd backend && ./mvnw verify          # tests use Testcontainers (Docker required)
./mvnw spring-boot:run               # then open http://localhost:8080/actuator/health
cd ../frontend && npm ci && npm start
```
