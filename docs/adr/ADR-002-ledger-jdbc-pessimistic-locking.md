# ADR-002: Ledger on JdbcClient with ordered pessimistic locking

- Status: accepted · Date: 2026-12-09 · Milestone: M1

## Context
The ledger has to stay correct when thousands of withdrawals hit the same accounts at once: no lost update, no negative customer balance, no double debit, and every journal entry summing to zero. Spring Data JDBC is on the classpath from M0. JPA is not.

## Decision
1. **Persistence: `JdbcClient` with hand-written SQL.** The ledger defines no repositories or aggregates.
   - The lock (`SELECT … FOR UPDATE`) has to be visible in the code.
   - Postings must never be updated, and `save()` can issue an `UPDATE`.
   - The balance projection is one atomic statement: `balance_minor = balance_minor + :delta … RETURNING`.
2. **Locking: pessimistic, at READ COMMITTED.**
   - Every transaction locks all of its `account_balance` rows in a single statement: `WHERE account_id IN (:ids) ORDER BY account_id FOR UPDATE`.
   - Locks are therefore taken in ascending id order, so ledger transactions cannot deadlock each other. `LedgerLockOrderingTests` checks this with 200 concurrent cross-direction transfers.
   - `lock_timeout = 5s` is set per connection.
3. **Sign convention.**
   - `posting.amount_minor` is signed: debit is positive, credit is negative.
   - `account_balance.balance_minor` is stored in the account's natural sign, `normal_sign × Σ postings`. A customer holding 500.00 therefore shows `50000`.
4. **No automatic retry in M1.**
   - A lock timeout (55P03) or deadlock (40P01) returns 503 `ledger-busy` with `Retry-After: 1`. Nothing is persisted, so retrying with the same idempotency key is safe.
   - A bounded retry with backoff is deferred to M5, where contention is measured.
   - Spring's default translator returned `UncategorizedSQLException` for 55P03 in this setup, so `LockFailureSqlExceptionTranslator` maps 55P03, 40P01 and 40001 explicitly. It is installed on every `JdbcTemplate` bean.
5. **Rejected withdrawals are persisted.**
   - Insufficient funds commits a `REJECTED` request, and a replay of that key returns the same 409.
   - Errors that persist nothing (404, 422, 503) keep the key free for a retry.
6. **Idempotency lives in the database.**
   - Both `withdrawal_request.idempotency_key` and `journal_entry.idempotency_key` are `UNIQUE`.
   - A same-key race is settled by the unique index. The loser re-reads the winner's row in a fresh transaction and replays it, or gets 422 if the payload differs.

## Deviations from PLAN.md §3
- The optimistic `version` column is on `account_balance` (the row that changes), not `account`. It is unused until the M5 benchmark.
- `withdrawal_request` references `account_id` instead of `customer_id`, because the endpoint is account-scoped. The `customer` table and its FK arrive in M3.
- The `kind` CHECK on `journal_entry` allows only `CAPITAL`, `DEPOSIT` and `WITHDRAWAL`. Later milestones extend it by migration.

## Options considered
| Option | Pros | Cons |
|---|---|---|
| **JdbcClient + ordered `FOR UPDATE`** ✅ | Simple, provably correct, the lock order is explicit, no retries needed for correctness | The single `CASH_RESERVE` row is a hot row, so withdrawals are serial per bank |
| Optimistic locking (`version`) | No blocking on reads | Retry storms on the hot row, and retries must be idempotent |
| JPA with `@Lock(PESSIMISTIC_WRITE)` | Familiar | Lock order hidden behind the entity manager, risk of dirty-checking `UPDATE`s on postings |
| SERIALIZABLE isolation | No explicit locks | Serialization failures under load, so it needs a retry loop anyway |

## Consequences
- 1000 concurrent withdrawals on one account finished correctly in about 5.3–5.5 s (see `docs/metrics.md`). The hot reserve row is the deliberate bottleneck for M5, to be fixed with sharded reserve sub-accounts.
- DB triggers back up the invariants: entries are append-only, and each entry is balanced, single-currency and has at least 2 postings, checked as a deferred constraint at commit.
- The translator is global to all `JdbcTemplate` beans. That is harmless, because it only remaps three lock-failure states and delegates everything else, but it does reach beyond the ledger module.
