# M1 — Core ledger + withdrawals : detailed plan

> Written by the planning agent (Opus, effort medium) on 2026-12-09, on branch `milestone/m1-ledger`. Binding rules: CLAUDE.md §4 (money), §6 (architecture), §7 (testing), §9 (API).

## Goal
Build the double-entry core of the bank and the first money-moving endpoint:
- the `bank`, `account`, `account_balance`, `journal_entry`, `posting` and `withdrawal_request` tables (Flyway);
- a `Money` value object (`long` minor units + ISO-4217 currency) in `common`;
- `LedgerService.post(...)`, which posts balanced, append-only journal entries, locks accounts in id order and updates the balance projection in the same transaction;
- `WithdrawalService` and `POST /api/accounts/{id}/withdrawals`, idempotent through a required `Idempotency-Key` header backed by DB unique constraints, with RFC 9457 `ProblemDetail` errors.

The ledger must stay correct under real concurrency: 1000 concurrent withdrawals on one account end exact to the minor unit, never negative, with no double debit.

## Key design decisions (binding for all tasks)

**D1. Persistence: `JdbcClient`, no Spring Data repositories in the ledger.**
Spring Data JDBC stays on the classpath (DataSource, `JdbcClient`, tx manager auto-config), but the ledger declares no `CrudRepository`/`@Table` aggregates. Reasons: locking must be visible (`SELECT … FOR UPDATE`); postings are append-only and `save()` can issue an `UPDATE`; the projection update must be one atomic SQL statement (`balance_minor = balance_minor + :delta`). Row types are Java `record`s in `ledger.internal.persistence`, mapped by `JdbcClient`.

**D2. Isolation and locking.**
- PostgreSQL default `READ COMMITTED` plus pessimistic row locks on `account_balance` (the only mutable ledger rows).
- Lock statement, one per transaction:
  ```sql
  SELECT account_id, currency, normal_sign, allow_negative, balance_minor
  FROM account_balance WHERE account_id IN (:ids) ORDER BY account_id FOR UPDATE
  ```
  In PostgreSQL the LockRows node sits above the Sort, so rows are locked in ascending id order.
- Any id missing → `AccountNotFoundException`. Re-locking a row already held is a no-op, so `post()` can lock again defensively.
- `spring.datasource.hikari.connection-init-sql: "SET lock_timeout = '5s'"`.
- PLAN.md's `account.version` lives on `account_balance.version` (the row that changes); incremented on every update, unused until the M5 optimistic-locking benchmark. Deliberate deviation from PLAN.md §3.

**D3. Sign convention.**
- `posting.amount_minor` is signed: **debit = positive, credit = negative**. Invariant 1 = `SUM(amount_minor) = 0` per entry.
- `normal_sign` per account (stored on `account_balance`, copied from `AccountType`):

  | Normal sign | Account types |
  |---|---|
  | +1 (asset / debit-normal) | `CASH_RESERVE`, `HQLA_L1`, `HQLA_L2A`, `LOANS`, `FIRE_SALE_LOSS` |
  | -1 (liability or equity / credit-normal) | `CUSTOMER_DEPOSIT`, `CB_BORROWING`, `EQUITY` |

- `account_balance.balance_minor` is in the **natural** sign: `balance_minor = normal_sign * SUM(postings)`. A customer with 500.00 EGP has `balance_minor = 50000`; the sum of their postings is `-50000`.
- `allow_negative` is `false` for every type except `EQUITY` (M2 needs equity ≤ 0 for failure). DB `CHECK (allow_negative OR balance_minor >= 0)` backs invariant 3.
- Entries:
  - **CAPITAL**: Dr `CASH_RESERVE` +C, Cr `EQUITY` −C.
  - **DEPOSIT**: Dr `CASH_RESERVE` +x, Cr `CUSTOMER_DEPOSIT` −x.
  - **WITHDRAWAL**: Dr `CUSTOMER_DEPOSIT` +x, Cr `CASH_RESERVE` −x. Both locked in id order.

**D4. Invariant 2 in M1.** Only `CASH_RESERVE`, `CUSTOMER_DEPOSIT`, `EQUITY` exist, so assets = liabilities + equity ⇔ trial balance = 0. Tests check: (a) per entry `SUM = 0`; (b) per bank `SUM(all postings) = 0`; (c) every projection = `normal_sign * SUM(postings)`; (d) Σ natural debit-normal = Σ natural credit-normal. Full invariant 2 is M2. `LedgerService.reconcile(bankId)` is the reusable check; the endpoint is deferred.

**D5. Customer table deferred.** `account.customer_id` is nullable `BIGINT` without FK (M3 adds `customer` + FK). `withdrawal_request` references `account_id` (endpoint is account-scoped) instead of PLAN's `customer_id` — deliberate deviation. `bank` is created now, owned by the ledger; M2 adds balance-sheet seeding.

**D6. Rejected withdrawals are persisted.** Insufficient customer funds → **commit** a `withdrawal_request` row `status=REJECTED, reject_reason=INSUFFICIENT_FUNDS` (returned as a result, not thrown, so no rollback); API answers 409. Replay of that key → same 409 body. Retrying after top-up needs a new key. Not persisted (tx rolls back, same key retryable): 404, 422 currency mismatch / not-withdrawable, 503 lock timeout, 503 liquidity shortfall.

**D7. Idempotency.**
- `withdrawal_request.idempotency_key UNIQUE` and `journal_entry.idempotency_key UNIQUE`. Journal key for a withdrawal = `"withdrawal:" + key`.
- `DefaultWithdrawalService.withdraw` is not `@Transactional`; it uses an injected `TransactionTemplate`:
  1. Validate key: 1..255 chars, printable ASCII `0x21–0x7E`, else `InvalidIdempotencyKeyException` (400).
  2. Fast path: `findByKey(key)` outside the tx; if found → `replayOrReject(row, cmd)`.
  3. `tx.execute(attempt)`: load account (404); require `CUSTOMER_DEPOSIT` (422) and matching currency (422); resolve the bank's `CASH_RESERVE`; `ledger.lockBalances({customer, reserve})`; **re-check `findByKey(key)` after the lock**; then `WithdrawalDecision.decide(customerBal, reserveBal, amount)`:
     - REJECT → insert REJECTED row;
     - SHORTFALL → throw `InsufficientLiquidityException`;
     - APPROVE → `ledger.post(...)`, insert SETTLED row with `journal_entry_id` and `balance_after_minor`, publish `WithdrawalSettled`.
  4. `catch (DuplicateKeyException | DuplicateIdempotencyKeyException)` (same key on a different account, or a commit between checks) → `tx.execute(findByKey)` → `replayOrReject`.
- `replayOrReject`: stored `(account_id, amount_minor, currency)` equals command → stored result with `replayed=true`; otherwise `IdempotencyKeyReusedException` (**422**).
- Keys are global. Caveat: inside a caller's tx (M3) step 4 cannot run (tx aborted); M3 generates unique keys.

**D8. No automatic deadlock/lock-timeout retry in M1.** Ordered locking prevents ledger-vs-ledger deadlocks. 55P03 / 40P01 surface as `PessimisticLockingFailureException` → **503** `ledger-busy` + `Retry-After: 1`; nothing persisted, same key safe to retry. Bounded retry (PLAN §5) deferred to M5.

**D9. Events.** Add `spring-modulith-starter-jdbc`; create `event_publication` **through Flyway** (`V2__event_publication.sql`, verbatim from `schema-postgresql.sql` in the resolved `spring-modulith-events-jdbc` jar); `spring.modulith.events.jdbc.schema-initialization.enabled: false`. `WithdrawalSettled` published inside the tx via `ApplicationEventPublisher`. No listeners in M1; tests assert with `@RecordApplicationEvents`. Event fields are primitives/String/Instant only.

**D10. Liquidity shortfall.** `CASH_RESERVE` cannot cover → `InsufficientLiquidityException` → 503 `insufficient-liquidity`, rollback, nothing persisted. M2 replaces with the waterfall. 423 / 503 "bank failed" are M2+.

**D11. Timestamps.** `requested_at`, `settled_at`, `occurred_at` come from the DB (`now()` via `RETURNING`), never `Instant.now()` — keeps replay bodies byte-identical (micros vs nanos).

**D12. DB backstops.** Deferred constraint triggers: each entry ≥ 2 postings, `SUM = 0`, single currency. `BEFORE UPDATE OR DELETE` triggers on `posting` and `journal_entry` raise. Composite FK `(account_id, currency) → account(id, currency)` on `posting`, `account_balance`, `withdrawal_request`. `CHECK` non-negative natural balances.

**D13. Property tests.** jqwik covers pure logic (`Money` laws, `NewEntry` validation, `WithdrawalDecision` sequences). DB-backed randomized invariant tests use JUnit + seeded `SplittableRandom` (no `jqwik-spring`).

## Package layout
```
com.bankrun.common                          (OPEN)
  Money, CurrencyMismatchException

com.bankrun.ledger                          (module API: top-level only)
  LedgerService, AccountService, WithdrawalService            (interfaces)
  AccountType, EntryKind, WithdrawalStatus, RejectReason      (enums)
  NewEntry, NewPosting, PostedEntry, AccountBalance, AccountView,
  BankAccounts, ReconciliationReport,
  WithdrawalCommand, WithdrawalResult, WithdrawalSettled      (records)
  LedgerException (abstract), AccountNotFoundException, InsufficientFundsException,
  InvalidEntryException, DuplicateIdempotencyKeyException,
  InvalidIdempotencyKeyException, IdempotencyKeyReusedException,
  AccountNotWithdrawableException, InsufficientLiquidityException

com.bankrun.ledger.internal
  JdbcLedgerService, JdbcAccountService, DefaultWithdrawalService, WithdrawalDecision (pure, static)

com.bankrun.ledger.internal.persistence     (JdbcClient row access)
  BankRepository, AccountRepository, BalanceRepository, JournalRepository,
  WithdrawalRequestRepository, AccountRow, BalanceRow, WithdrawalRequestRow

com.bankrun.ledger.web                      (HTTP adapter, internal to the module)
  WithdrawalController, WithdrawalRequestBody, WithdrawalResponseBody,
  LedgerProblemHandler (@RestControllerAdvice(basePackageClasses = WithdrawalController.class), highest precedence)
```
Ledger depends only on `common`. Nobody imports `ledger.internal` or `ledger.web`. `ModularityTests` unchanged and green.

## Public API signatures
```java
// com.bankrun.common
public record Money(long amountMinor, java.util.Currency currency) {
  public Money { Objects.requireNonNull(currency, "currency"); }
  public static Money of(long amountMinor, String currencyCode);   // IllegalArgumentException if not ISO-4217
  public static Money zero(Currency currency);
  public static Money sum(Currency currency, Iterable<Money> items); // all same currency
  public Money plus(Money other);      // CurrencyMismatchException; Math.addExact
  public Money minus(Money other);     // Math.subtractExact
  public Money negate();               // Math.negateExact
  public boolean isZero(); public boolean isPositive(); public boolean isNegative();
  public int compareAmount(Money other);              // same currency only
  public boolean isGreaterThanOrEqualTo(Money other); // same currency only
  public String currencyCode();
  // toString(): "EGP 12345 minor" — no decimal formatting, no double anywhere
}
public class CurrencyMismatchException extends RuntimeException { CurrencyMismatchException(Currency expected, Currency actual) }

// com.bankrun.ledger
public enum AccountType { CUSTOMER_DEPOSIT(-1,false), CASH_RESERVE(1,false), HQLA_L1(1,false), HQLA_L2A(1,false),
  LOANS(1,false), CB_BORROWING(-1,false), EQUITY(-1,true), FIRE_SALE_LOSS(1,false);
  public int normalSign(); public boolean allowNegative(); }
public enum EntryKind { CAPITAL, DEPOSIT, WITHDRAWAL }

public record NewPosting(long accountId, Money amount) {}   // signed: debit > 0, credit < 0, never 0
public record NewEntry(long bankId, EntryKind kind, String idempotencyKey, String createdBy,
                       List<NewPosting> postings, Long simRunId, Long simTime) {
  // compact ctor -> InvalidEntryException unless: key 1..255 printable ASCII, createdBy non-blank,
  // >= 2 postings, no zero amount, distinct accountIds, single currency, sum == 0 (Math.addExact).
  // postings defensively copied (List.copyOf).
  public static NewEntry of(long bankId, EntryKind kind, String key, String createdBy, NewPosting... postings);
}
public record PostedEntry(long entryId, long bankId, EntryKind kind, String idempotencyKey,
                          Instant occurredAt, List<NewPosting> postings, Map<Long, Money> balancesAfter) {}
public record AccountBalance(long accountId, Money balance /* natural sign */, boolean allowNegative) {}
public record AccountView(long id, long bankId, AccountType type, Currency currency, Long customerId) {}
public record BankAccounts(long bankId, Currency currency, long cashReserveAccountId, long equityAccountId) {}
public record ReconciliationReport(long bankId, long trialBalanceMinor, List<Long> unbalancedEntryIds,
                                   List<Long> driftedAccountIds) { public boolean clean(); }

public interface LedgerService {
  /** REQUIRED tx. Locks all posting accounts ORDER BY id FOR UPDATE, verifies they exist (404), currencies match
   *  (CurrencyMismatchException), no non-negative account goes below 0 (InsufficientFundsException, defensive).
   *  Inserts journal_entry + postings, updates account_balance by normal_sign*amount in SQL.
   *  Duplicate journal idempotency key -> DuplicateIdempotencyKeyException. */
  PostedEntry post(NewEntry entry);
  /** MANDATORY tx. SELECT ... FROM account_balance WHERE account_id IN (:ids) ORDER BY account_id FOR UPDATE. */
  Map<Long, AccountBalance> lockBalances(Collection<Long> accountIds);
  AccountBalance balanceOf(long accountId);
  ReconciliationReport reconcile(long bankId);
}
public interface AccountService {
  BankAccounts openBank(String name, Money openingCapital, String idempotencyKey); // bank + CASH_RESERVE + EQUITY + CAPITAL entry
  long openCustomerDepositAccount(long bankId, Long customerId);                  // account + zero balance row
  PostedEntry deposit(long customerAccountId, Money amount, String idempotencyKey); // key "deposit:"+key
  Optional<AccountView> findAccount(long accountId);
  long cashReserveOf(long bankId);
}

public enum WithdrawalStatus { PENDING, SETTLED, REJECTED, QUEUED }   // M1 writes only SETTLED / REJECTED
public enum RejectReason { INSUFFICIENT_FUNDS }
public record WithdrawalCommand(long accountId, Money amount, String idempotencyKey, String requestedBy) {}
public record WithdrawalResult(long withdrawalId, long accountId, Money amount, WithdrawalStatus status,
    RejectReason rejectReason, Long journalEntryId, Money balanceAfter, Instant requestedAt, Instant settledAt,
    boolean replayed) {}
public record WithdrawalSettled(long withdrawalId, long bankId, long accountId, long journalEntryId,
    long amountMinor, String currency, Instant settledAt) {}
public interface WithdrawalService {
  /** Idempotent. SETTLED or REJECTED (committed) result; throws for 400/404/422/503 cases (nothing persisted). */
  WithdrawalResult withdraw(WithdrawalCommand command);
}
```
`WithdrawalDecision` (internal, pure): `static Outcome decide(Money customerAvailable, Money reserveAvailable, Money amount)` → `APPROVE`, `REJECT_INSUFFICIENT_FUNDS` (customer < amount; checked first) or `LIQUIDITY_SHORTFALL` (reserve < amount).

## HTTP contract
`POST /api/accounts/{id}/withdrawals`
- Headers: `Idempotency-Key` (required), `Content-Type: application/json`.
- Body: `{"amountMinor": 2500, "currency": "EGP"}` — `amountMinor` JSON integer > 0; `currency` `^[A-Z]{3}$` and valid ISO-4217.
- Success body (201 / 200 replay, identical bytes):
  ```json
  {"withdrawalId":1,"accountId":7,"amountMinor":2500,"currency":"EGP","status":"SETTLED",
   "journalEntryId":42,"balanceAfterMinor":47500,"requestedAt":"…","settledAt":"…"}
  ```
- Replay adds header `Idempotent-Replayed: true`; body identical. No `GET` in M1, no `Location`.

### Error → status mapping
| Condition | Raised as | HTTP | ProblemDetail `type` | Persisted? |
|---|---|---|---|---|
| New withdrawal settled | result SETTLED | **201** | — | yes |
| Replay of settled key, same payload | result replayed | **200**, same body | — | no |
| Insufficient customer funds | result REJECTED | **409** | `urn:bankrun:problem:insufficient-funds` (ext: `withdrawalId`, `accountId`, `status`, `rejectReason`, `requestedAt`) | yes (REJECTED) |
| Replay of rejected key, same payload | result replayed | **409**, same body | same | no |
| `Idempotency-Key` missing | `MissingRequestHeaderException` | **400** | default `about:blank` | no |
| Key blank, >255 chars or non-printable | `InvalidIdempotencyKeyException` | **400** | `urn:bankrun:problem:invalid-idempotency-key` | no |
| Malformed JSON, fractional/oversized `amountMinor`, `amountMinor` ≤ 0, bad/unknown currency | `HttpMessageNotReadableException` / `MethodArgumentNotValidException` / `IllegalArgumentException` | **400** | default / `urn:bankrun:problem:invalid-request` | no |
| Unknown account id | `AccountNotFoundException` | **404** | `urn:bankrun:problem:account-not-found` | no |
| Account not `CUSTOMER_DEPOSIT` | `AccountNotWithdrawableException` | **422** | `urn:bankrun:problem:account-not-withdrawable` | no |
| Request currency ≠ account currency | `CurrencyMismatchException` | **422** | `urn:bankrun:problem:currency-mismatch` | no |
| Same key, different account/amount/currency | `IdempotencyKeyReusedException` | **422** | `urn:bankrun:problem:idempotency-key-reused` | no |
| Lock timeout / deadlock | `PessimisticLockingFailureException` | **503** + `Retry-After: 1` | `urn:bankrun:problem:ledger-busy` | no |
| Cash reserve cannot cover | `InsufficientLiquidityException` | **503** | `urn:bankrun:problem:insufficient-liquidity` | no |
| Withdrawal gate / bank failed | — | 423 / 503 | — | **M2+** |
| Anything else | — | 500 | `about:blank`, no stack trace/SQL | — |

`spring.mvc.problemdetails.enabled: true`. `LedgerProblemHandler` handles only ledger domain exceptions and does **not** extend `ResponseEntityExceptionHandler`.

## Migrations (exact columns)
**`V2__event_publication.sql`** (M1.1): verbatim `schema-postgresql.sql` from `spring-modulith-events-jdbc-<resolved version>.jar`, with a header comment naming the version.

**`V3__ledger_core.sql`** (M1.3):
- `bank`: `id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY`, `name TEXT NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200)`, `currency CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$')`, `created_at TIMESTAMPTZ NOT NULL DEFAULT now()`.
- `account`: `id` identity PK, `bank_id BIGINT NOT NULL REFERENCES bank(id)`, `type TEXT NOT NULL CHECK (type IN ('CUSTOMER_DEPOSIT','CASH_RESERVE','HQLA_L1','HQLA_L2A','LOANS','CB_BORROWING','EQUITY','FIRE_SALE_LOSS'))`, `customer_id BIGINT NULL`, `currency CHAR(3) NOT NULL CHECK (~ '^[A-Z]{3}$')`, `created_at TIMESTAMPTZ NOT NULL DEFAULT now()`, `CONSTRAINT ux_account_id_currency UNIQUE (id, currency)`, `CHECK (type = 'CUSTOMER_DEPOSIT' OR customer_id IS NULL)`; indexes `ix_account_bank (bank_id)` and partial unique `ux_account_bank_singleton ON account(bank_id, type) WHERE type IN ('CASH_RESERVE','EQUITY')` (comment: M5 sharded reserves replace this).
- `account_balance`: `account_id BIGINT PRIMARY KEY`, `currency CHAR(3) NOT NULL`, `normal_sign SMALLINT NOT NULL CHECK (normal_sign IN (-1,1))`, `allow_negative BOOLEAN NOT NULL DEFAULT false`, `balance_minor BIGINT NOT NULL DEFAULT 0`, `version BIGINT NOT NULL DEFAULT 0`, `updated_at TIMESTAMPTZ NOT NULL DEFAULT now()`, `FOREIGN KEY (account_id, currency) REFERENCES account(id, currency)`, `CONSTRAINT ck_account_balance_non_negative CHECK (allow_negative OR balance_minor >= 0)`.
- `journal_entry`: `id` identity PK, `bank_id BIGINT NOT NULL REFERENCES bank(id)`, `sim_run_id BIGINT NULL`, `kind TEXT NOT NULL CHECK (kind IN ('CAPITAL','DEPOSIT','WITHDRAWAL'))`, `idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 300)`, `occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()`, `sim_time BIGINT NULL`, `created_by TEXT NOT NULL`, `CONSTRAINT ux_journal_entry_idempotency_key UNIQUE (idempotency_key)`, index `ix_journal_entry_bank (bank_id)`. (300 leaves room for `withdrawal:` / `deposit:` prefixes.)
- `posting`: `id` identity PK, `entry_id BIGINT NOT NULL REFERENCES journal_entry(id)`, `account_id BIGINT NOT NULL`, `amount_minor BIGINT NOT NULL CHECK (amount_minor <> 0)`, `currency CHAR(3) NOT NULL`, `FOREIGN KEY (account_id, currency) REFERENCES account(id, currency)`, indexes `ix_posting_entry (entry_id)`, `ix_posting_account (account_id)`.
- Triggers: `ledger_forbid_mutation()` raises `ERRCODE = '55000'`, `BEFORE UPDATE OR DELETE` on `posting` and `journal_entry`. `ledger_check_entry_balanced` as `CONSTRAINT TRIGGER … AFTER INSERT … DEFERRABLE INITIALLY DEFERRED FOR EACH ROW` on `posting` (`NEW.entry_id`) and `journal_entry` (`NEW.id`); raises `ERRCODE '23514'` unless `COUNT(*) >= 2`, `SUM(amount_minor) = 0`, `COUNT(DISTINCT currency) = 1`.

**`V4__withdrawal_request.sql`** (M1.3): `withdrawal_request`: `id` identity PK, `account_id BIGINT NOT NULL`, `amount_minor BIGINT NOT NULL CHECK (amount_minor > 0)`, `currency CHAR(3) NOT NULL`, `status TEXT NOT NULL CHECK (status IN ('PENDING','SETTLED','REJECTED','QUEUED'))`, `reject_reason TEXT NULL`, `idempotency_key TEXT NOT NULL CHECK (char_length BETWEEN 1 AND 255)`, `journal_entry_id BIGINT NULL REFERENCES journal_entry(id)`, `balance_after_minor BIGINT NULL`, `requested_at TIMESTAMPTZ NOT NULL DEFAULT now()`, `settled_at TIMESTAMPTZ NULL`, `FOREIGN KEY (account_id, currency) REFERENCES account(id, currency)`, `CONSTRAINT ux_withdrawal_request_idempotency_key UNIQUE (idempotency_key)`, `CONSTRAINT ux_withdrawal_request_entry UNIQUE (journal_entry_id)`, `CHECK (status <> 'SETTLED' OR (journal_entry_id IS NOT NULL AND settled_at IS NOT NULL AND balance_after_minor IS NOT NULL))`, `CHECK (status <> 'REJECTED' OR (reject_reason IS NOT NULL AND journal_entry_id IS NULL))`, index `ix_withdrawal_request_account (account_id)`. No mutation trigger (M2/M3 move QUEUED → SETTLED).

## Definition of Done
- [ ] Flyway V2–V4 apply on fresh `postgres:17-alpine`. `LedgerSchemaTests` proves the backstops (unbalanced entry fails at commit, UPDATE/DELETE on postings/entries fail, negative non-equity balance fails, currency FK mismatch fails, duplicate keys fail).
- [ ] **Invariant 1**: `NewEntryPropertiesTests` (jqwik) + `LedgerInvariantsTests` (seeded random sequences on Postgres, every entry checked by SQL).
- [ ] **Invariant 2 (M1 scope)**: trial balance = 0, no projection drift, Σ debit-normal = Σ credit-normal (`ReconciliationReport.clean()`).
- [ ] **Invariant 3**: `WithdrawalDecisionPropertiesTests` (jqwik), DB CHECK test, concurrency test.
- [ ] **Invariant 4**: replay tests (SETTLED and REJECTED), key-reuse 422, same-key storm (service: 1000 calls over 100 keys), HTTP same-key race (50 identical → one 201, rest 200, identical bodies).
- [ ] `WithdrawalConcurrencyTests`: 1000 concurrent withdrawals, distinct keys, seeded amounts on one account: final = initial − Σ settled exactly; never negative; settled count = WITHDRAWAL entries = posting pairs; reconcile clean; no deadlock/503.
- [ ] `WithdrawalApiTests` cover every M1 row of the error → status table.
- [ ] `ModularityTests` green and unchanged; `./mvnw -B -ntp verify` green.
- [ ] No `double`/`float` for money in `src/main/java`; no `new BigDecimal(double)`.
- [ ] Clean ledger-guard review (no open critical/major).

## Tasks
ENV = the Git Bash snippet from CLAUDE.md §3. Commands run from `backend/`. Docker required for every check except M1.2 and M1.4.

| ID | Task | Diff | Files (may touch) | Acceptance check | Depends on |
|----|------|------|-------------------|------------------|------------|
| M1.1 | Build & infra: pom deps, application.yml, event_publication migration, public Testcontainers config, jqwik smoke | S | `backend/pom.xml`, `backend/src/main/resources/application.yml`, `backend/src/main/resources/db/migration/V2__event_publication.sql`, `backend/src/test/java/com/bankrun/TestcontainersConfiguration.java`, `backend/src/test/java/com/bankrun/JqwikSmokeTests.java`, `backend/src/test/java/com/bankrun/EventPublicationSchemaTests.java` | `./mvnw -B -ntp -Dtest=HealthEndpointTests,ModularityTests,JqwikSmokeTests,EventPublicationSchemaTests test` | — |
| M1.2 | `Money` + `CurrencyMismatchException` in `common` | S+ | `backend/src/main/java/com/bankrun/common/{Money,CurrencyMismatchException}.java`, `backend/src/test/java/com/bankrun/common/{MoneyTests,MoneyPropertiesTests}.java` | `./mvnw -B -ntp -Dtest=MoneyTests,MoneyPropertiesTests,ModularityTests test` | M1.1 |
| M1.3 | Ledger + withdrawal_request migrations with DB backstops, schema tests | S | `backend/src/main/resources/db/migration/{V3__ledger_core,V4__withdrawal_request}.sql`, `backend/src/test/java/com/bankrun/ledger/LedgerSchemaTests.java` | `./mvnw -B -ntp -Dtest=LedgerSchemaTests,HealthEndpointTests test` | M1.1 |
| M1.4 | Ledger API types, `NewEntry` validation, exceptions, `LedgerService`/`AccountService` interfaces, pure jqwik tests | S+ | `backend/src/main/java/com/bankrun/ledger/{LedgerService,AccountService,AccountType,EntryKind,NewEntry,NewPosting,PostedEntry,AccountBalance,AccountView,BankAccounts,ReconciliationReport,LedgerException,AccountNotFoundException,InsufficientFundsException,InvalidEntryException,DuplicateIdempotencyKeyException}.java`, `backend/src/test/java/com/bankrun/ledger/{NewEntryTests,NewEntryPropertiesTests}.java` | `./mvnw -B -ntp -Dtest=NewEntryTests,NewEntryPropertiesTests,ModularityTests test` | M1.2 |
| M1.5 | `JdbcLedgerService`, `JdbcAccountService`, repositories, fixtures | S+ | `backend/src/main/java/com/bankrun/ledger/internal/{JdbcLedgerService,JdbcAccountService}.java`, `backend/src/main/java/com/bankrun/ledger/internal/persistence/{BankRepository,AccountRepository,BalanceRepository,JournalRepository,AccountRow,BalanceRow}.java`, `backend/src/test/java/com/bankrun/ledger/{LedgerFixtures,LedgerServiceTests,LedgerLockOrderingTests}.java` | `./mvnw -B -ntp -Dtest=LedgerServiceTests,LedgerLockOrderingTests,ModularityTests test` | M1.3, M1.4 |
| M1.6 | `WithdrawalService` with idempotency, persisted REJECTED, `WithdrawalSettled` event | S+ | `backend/src/main/java/com/bankrun/ledger/{WithdrawalService,WithdrawalCommand,WithdrawalResult,WithdrawalStatus,RejectReason,WithdrawalSettled,InvalidIdempotencyKeyException,IdempotencyKeyReusedException,AccountNotWithdrawableException,InsufficientLiquidityException}.java`, `backend/src/main/java/com/bankrun/ledger/internal/{DefaultWithdrawalService,WithdrawalDecision}.java`, `backend/src/main/java/com/bankrun/ledger/internal/persistence/{WithdrawalRequestRepository,WithdrawalRequestRow}.java`, `backend/src/test/java/com/bankrun/ledger/WithdrawalServiceTests.java` | `./mvnw -B -ntp -Dtest=WithdrawalServiceTests,LedgerServiceTests,ModularityTests test` | M1.5 |
| M1.7 | Controller + DTOs + ProblemDetail handler, HTTP tests | H | `backend/src/main/java/com/bankrun/ledger/web/{WithdrawalController,WithdrawalRequestBody,WithdrawalResponseBody,LedgerProblemHandler}.java`, `backend/src/test/java/com/bankrun/ledger/WithdrawalApiTests.java` | `./mvnw -B -ntp -Dtest=WithdrawalApiTests,ModularityTests test` | M1.6 |
| M1.8 | Concurrency & invariant tests | S+ | `backend/src/test/java/com/bankrun/ledger/{WithdrawalConcurrencyTests,IdempotencyRaceTests,LedgerInvariantsTests,WithdrawalDecisionPropertiesTests}.java` | `./mvnw -B -ntp -Dtest='WithdrawalConcurrencyTests,IdempotencyRaceTests,LedgerInvariantsTests,WithdrawalDecisionPropertiesTests' test` | M1.7 |
| M1.9 | Integration: full verify, money grep, DoD evidence, ADR-002 | S | glue fixes in M1.1–M1.8 files; `docs/adr/ADR-002-ledger-jdbc-pessimistic-locking.md` | script below | M1.1–M1.8 |

### Task notes
**M1.1** (pom/config are owned only by this task)
- pom: `spring-modulith-starter-jdbc` (BOM version), `spring-boot-starter-validation`, `net.jqwik:jqwik` test scope with `<jqwik.version>` = latest 1.9.x that resolves.
- application.yml: `spring.datasource.hikari.connection-init-sql: "SET lock_timeout = '5s'"`, `spring.mvc.problemdetails.enabled: true`, `spring.modulith.events.jdbc.schema-initialization.enabled: false`, reject floats for integer fields (`spring.jackson.deserialization.accept-float-as-int: false` or the Boot 4 / Jackson 3 equivalent — verify; if none, M1.7 adds a `JsonMapperBuilderCustomizer` in `ledger.web`; record which).
- `TestcontainersConfiguration`: make class + bean method `public`; nothing else.
- `JqwikSmokeTests`: one trivial `@Property`; surefire must show it ran with tries > 0.
- `EventPublicationSchemaTests`: `@SpringBootTest` + `@Import(TestcontainersConfiguration.class)`; Flyway v2 succeeded and `event_publication` exists.

**M1.2** — Exact `Money` signature. `MoneyTests`: invalid code, mismatch on plus/minus/compare, `Long.MAX_VALUE + 1` → `ArithmeticException`, `negate(Long.MIN_VALUE)` throws, `toString` has no decimal point, equality. `MoneyPropertiesTests` (jqwik, amounts ±10^15): commutativity, associativity, `a+b-b == a`, `a + (-a)` zero, `sum` = fold of `plus`. No double/float/BigDecimal.

**M1.3** — Constraint names exactly as above (tests assert them). `LedgerSchemaTests` uses only `JdbcTemplate` + `TransactionTemplate`; each test creates its own bank (no truncation). Asserts: balanced entry commits; unbalanced fails at commit (23514); 1-posting fails; mixed currencies fail; `UPDATE posting` / `DELETE FROM journal_entry` fail (55000); negative balance fails `ck_account_balance_non_negative`; posting currency ≠ account currency fails FK; duplicate keys fail (23505); SETTLED/REJECTED CHECKs fire.

**M1.4** — API types only; no beans, no SQL. `NewEntry` → `InvalidEntryException`, `Math.addExact`. `DuplicateIdempotencyKeyException` holds the key. `NewEntryTests` per rule. `NewEntryPropertiesTests`: balanced generated lists succeed with sum 0; perturbing one amount fails; mixing currencies fails. API types reference only `common` and JDK.

**M1.5** — `post` (`@Transactional` REQUIRED): (1) `lockBalances(sorted distinct ids)` (`MANDATORY`, SQL from D2); (2) currency check vs locked row; (3) new natural balance via `Math.addExact(balance, normalSign * amount)`, < 0 and `!allowNegative` → `InsufficientFundsException`; (4) `INSERT journal_entry … RETURNING id, occurred_at`, unique violation → `DuplicateIdempotencyKeyException`; (5) batch-insert postings; (6) `UPDATE account_balance SET balance_minor = balance_minor + :delta, version = version + 1, updated_at = now() WHERE account_id = :id RETURNING balance_minor`; (7) return `PostedEntry`. `reconcile`: 3 SQL queries. `openBank`: bank + CASH_RESERVE + EQUITY + balance rows + CAPITAL (`"capital:"+key`). `deposit` key `"deposit:"+key`. `LedgerFixtures` helper (`newBank(capital)`, `newFundedCustomer(bank, amount)`, UUID keys). `LedgerServiceTests`: post/read; natural signs; duplicate key throws with no partial rows; overdraft rejected + rollback; unknown account; reconcile clean. `LedgerLockOrderingTests`: 200 concurrent `post()` between two customer accounts with postings in random list order (seeded `SplittableRandom`); no `PessimisticLockingFailureException`, totals conserved.

**M1.6** — D6, D7, D10, D11 exactly. `withdraw` not `@Transactional`; uses `TransactionTemplate`. Inserts use `RETURNING id, requested_at, settled_at`. `requestedBy` → `journal_entry.created_by`. `WithdrawalServiceTests` (`@RecordApplicationEvents`): settled path + one event; insufficient funds → REJECTED committed, no entry; replay SETTLED and REJECTED (`replayed=true`, no new rows); key reuse → `IdempotencyKeyReusedException`; unknown account (nothing persisted); non-deposit account; currency mismatch; reserve shortfall → `InsufficientLiquidityException`, nothing persisted, same key succeeds after funding; invalid key.

**M1.7** — `@RequestHeader("Idempotency-Key")`; body `@Valid WithdrawalRequestBody(@NotNull @Positive Long amountMinor, @NotNull @Pattern(regexp="[A-Z]{3}") String currency)`. SETTLED → 201 (200 + `Idempotent-Replayed: true` on replay); REJECTED → 409 ProblemDetail with extensions (header on replay too). Handler implements the table; `Retry-After: 1` on `ledger-busy`. `WithdrawalApiTests` (RANDOM_PORT + `java.net.http.HttpClient`): 201; 200 replay byte-identical; 409 + replay identical; 400 for missing header, blank header, `12.5`, `0`, `"eur"`, malformed JSON; 404; 422 currency mismatch / non-deposit / key reuse. Assert `application/problem+json` and `type`.

**M1.8**
- `WithdrawalConcurrencyTests` (`@Timeout(120)`): capital 100,000,000; customer funded 500,000; 1000 tasks on `newVirtualThreadPerTaskExecutor()` behind a `CountDownLatch`; distinct keys; amounts from `new SplittableRandom(42)` in [1, 2000] generated before start. Assert: no exceptions; final == 500,000 − Σ settled; ≥ 0; settled + rejected == 1000; WITHDRAWAL entries == settled; postings == 2 × settled; reconcile clean; at least one rejection. Print `M1_METRIC withdrawals_1000_ms=<n>`.
- `IdempotencyRaceTests`: service (1000 calls / 100 keys → 100 rows, equal results per key ignoring `replayed`, exactly one non-replayed per key); HTTP (50 identical → one 201, 49 × 200, identical bodies, one entry); cross-account same key → one success, other 422.
- `LedgerInvariantsTests`: seeds 1..20, 200 random ops each on a fresh bank with 5 customers (deposit, withdraw incl. over-balance, replay, key reuse); after each seed: invariant 1 per entry, trial balance 0, no drift, equation, no negative balance, replays match, balances == in-test `long` model.
- `WithdrawalDecisionPropertiesTests` (jqwik): fold keeps balance ≥ 0, `final == initial − Σ approved`, reject iff amount > balance.

**M1.9 — integration script**
```bash
ENV
cd backend && ./mvnw -B -ntp verify | tee /d/Tools/tmp/m1-verify.log
grep -E 'Tests run:.*Failures: 0, Errors: 0' /d/Tools/tmp/m1-verify.log | tail -1
grep -h 'M1_METRIC' target/surefire-reports/*-output.txt || grep -h M1_METRIC /d/Tools/tmp/m1-verify.log
grep -rnE '\b(double|float|Double|Float)\b' src/main/java && echo "CHECK MONEY TYPES" || echo "no floating point in main"
grep -rn 'new BigDecimal(' src/main/java || echo "no BigDecimal ctor"
grep -rn 'Math.random\|new Random(' src/ && echo "BAD RNG" || echo "rng OK"
grep -rnE 'UPDATE +posting|DELETE +FROM +(posting|journal_entry)' src/main && echo "MUTATION" || echo "append-only OK"
git diff --quiet HEAD -- src/main/resources/db/migration/V1__baseline.sql && echo "V1 untouched"
```
ADR-002 (~1 page): JdbcClient + pessimistic ordered locking vs JPA/optimistic; natural-sign projection; no auto-retry in M1; persisted REJECTED; deviations from PLAN.md §3. No STATUS/PLAN edits, no commit.

## Parallel groups
- Group A: M1.1 alone.
- Group B (parallel): M1.2 ∥ M1.3.
- M1.4 after M1.2 (can overlap M1.3).
- Then sequential: M1.5 → M1.6 → M1.7 → M1.8 → M1.9.

## Risks for this milestone
- **jqwik vs JUnit Platform 6 (Boot 4)**: smoke test in M1.1. Fallback: JUnit `@ParameterizedTest` over seeded `SplittableRandom`, keep `*PropertiesTests` names.
- **Modulith event_publication schema drift**: copy SQL from the resolved jar, never hand-write.
- **Jackson 3 property names**: `12.5 → 400` test is the arbiter; customizer bean fallback.
- **Same-key race inside an outer tx**: fallback needs a fresh tx; M3 uses unique keys.
- **Replay body drift**: DB timestamps only.
- **Hot row**: every withdrawal locks the single `CASH_RESERVE`; measured and fixed in M5.
- **Hikari pool (10) vs 1000 virtual threads**: queueing expected; keep default timeouts; `@Timeout(120)`; don't change pool per test class.
- **Rollback-only on exceptions**: REJECTED path decides before `post()` and returns a value.
- **Deferred trigger cost**: measured in M5.
- **Append-only triggers block cleanup**: isolate tests by fresh bank + unique keys.
- **`IN (...) ORDER BY … FOR UPDATE` lock order**: proven by `LedgerLockOrderingTests`; fallback per-id loop.
- **Docker/C: disk**.

## Concepts the learning notes must cover
- Double-entry: debit/credit, normal balance, signed postings, entries sum to 0, trial balance, A = L + E.
- Money as `long` minor units + currency; `Math.addExact` overflow.
- Append-only ledger, projections in the same tx, reconciliation, reversing entries.
- Isolation levels; what READ COMMITTED re-reads after a lock wait.
- Pessimistic vs optimistic locking, lost updates.
- Deadlocks and lock ordering; `lock_timeout`; retry only safe with idempotency.
- Idempotency keys: DB unique as source of truth, replay contract, 422 on reuse, same-key races.
- DB constraints as defense in depth (CHECK, composite FK, deferred constraint triggers, append-only triggers).
- Spring transactions: `TransactionTemplate` vs `@Transactional`, REQUIRED/MANDATORY, rollback-only, catching `DuplicateKeyException` outside the tx.
- `JdbcClient` vs Spring Data JDBC vs JPA.
- RFC 9457 ProblemDetail; 400/404/409/422/503; `Retry-After`.
- Spring Modulith API vs internal, events, `event_publication`.
- Concurrency testing: virtual threads, latch start gates, real Postgres, seeds.
- jqwik property-based testing.
- Hot rows as the deliberate M5 bottleneck.
