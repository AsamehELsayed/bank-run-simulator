# M3 — Scenario engine : detailed plan

> Written by the planning agent (Opus) on 2026-12-10, on branch `milestone/m3-scenario-engine` (contains M0–M2, commit `0548763`). Binding rules: CLAUDE.md §4 (money), §5 (determinism), §6 (architecture), §7 (testing), §9 (API). Builds on M1 D-decisions, M2 D1–D13, ADR-002 and ADR-003.

## Goal
Add the economic run (ADR-001). A seeded generator creates synthetic customers. A behaviour model (base rate + shock + contagion + uninsured penalty − deposit-rate relief) decides on a virtual clock who withdraws and how much. Those withdrawals are posted to the **same ledger** in one set-based batch per tick, and the existing treasury waterfall and failure state machine fund them. The milestone ships:
- 4 built-in scenarios (Calm, Rumor, SVB-like, Digital-speed run) as JSON;
- the policy levers (daily withdrawal limit, withdrawal gate → HTTP 423, deposit-insurance cap, CB facility on/off, deposit-rate raise);
- hourly metric snapshots owned by the metrics module, an SSE stream and a final report;
- `POST /api/banks/{id}/customers:generate`.

Same seed + same scenario gives a bit-for-bit identical result. 100k customers × 48 simulated hours finish in under 30 s.

## Definition of Done
- [ ] **Determinism** (`RunDeterminismTests`): two runs of the same scenario with the same seed, customer count and duration (SVB-like, 5,000 customers, 48 h) give:
  - an equal `sim_run.result_sha256` (D9);
  - field-by-field equal `metric_snapshot` rows, ignoring `sim_run_id`;
  - equal final balances by customer ordinal.

  A run with `seed+1` gives a different `result_sha256`. Both banks have `reconcile(bankId).clean()` and `balanceSheet(bankId).balanced()`.
- [ ] **Performance** (`RunPerformanceTests`, run with `-Dbankrun.perf=true`): Rumor with 100,000 customers × 48 h finishes in under 30,000 ms, measured from `RunEngine.execute` start (bank and customer setup included) to COMPLETED. SVB-like with 100,000 customers (it runs until failure or 48 h) is also under 30,000 ms. The numbers are printed as `M3_METRIC …` lines and recorded in `docs/metrics.md`.
- [ ] **Calibration** (`ScenarioCalibrationTests`, 20,000 customers):
  - SVB-like: `outflow_share` at sim hour 24 is in [0.200000, 0.300000] for seeds 1, 2 and 3, and the bank FAILS after hour 24 and before hour 48.
  - Calm: SURVIVED, 48 h outflow < 0.020000.
  - Rumor: SURVIVED, 48 h outflow in [0.020000, 0.150000].
  - Digital-speed: outflow ≥ 0.250000 by hour 6, and it fails before SVB-like with the same seed.
- [ ] **Levers** (`PolicyLeverTests`), each tested against the same seed:
  - CB on delays or avoids the SVB-like failure;
  - a gate closed at an LCR threshold stops settlements while it is closed;
  - a daily limit lowers day-1 outflow;
  - a deposit-rate raise lowers outflow;
  - a cap of 0 raises outflow relative to the default cap.
- [ ] **Ledger batch** keeps the ledger guarantees:
  - every posted entry sums to 0 (the DB deferred trigger is unchanged);
  - the projection is updated in the same tx;
  - a duplicate journal key rolls back the whole batch;
  - no negative balance;
  - locks are taken in ascending id order, in one statement.

  `BatchWaterfallTests` show invariant 2 and a clean reconcile after ILLIQUID and INSOLVENT failures mid-batch.
- [ ] **HTTP**:
  - `POST /api/scenarios/{id}/runs` returns 202 + `runId` (replay 200, key reuse 422, missing key 400);
  - `GET /api/runs/{id}/stream` streams ordered `snapshot` events then `end`;
  - `GET /api/runs/{id}/report` returns 200 when finished and 409 before;
  - `POST /api/banks/{id}/customers:generate` is idempotent;
  - a withdrawal on a bank whose gate is closed returns 423, with nothing persisted.
- [ ] Restart: QUEUED/RUNNING runs become ABORTED at startup (`RunRecoveryTests`). An engine exception gives ERROR, and the ledger stays reconciled.
- [ ] `ModularityTests` is unchanged and green. The dependency direction is `treasury→ledger`, `simulation→{ledger,treasury}` and `metrics→simulation`, with no cycles.
- [ ] Grep checks (M3.13): no `double`/`float` in `src/main`; no `Math.random`, `new Random(`, `Instant.now()`, `currentTimeMillis` or `LocalDateTime.now` in `simulation/internal` (except `RunExecutor` logging); no `HashMap`/`HashSet` in `simulation/internal/engine`.
- [ ] All M1/M2 tests pass **without modification**. ADR-004 is written. `./mvnw -B -ntp verify` is green. The ledger-guard review of M3.1, M3.3 and M3.8 has no open critical/major findings.

## Design decisions (binding)

**D1. Run isolation: every run creates its own fresh bank.**
- `POST /api/scenarios/{id}/runs` never touches an existing bank. The run's setup transaction creates a treasury-managed bank, its customers and their deposits (D4). Two runs therefore share no `account_balance` row, so they cannot contaminate each other and can run concurrently.
- `journal_entry.sim_run_id` = run id and `sim_time` = virtual seconds are stamped on every entry the run posts: deposits, purchase, withdrawals and waterfall. The `CAPITAL` entry from `openBank` has none.
- The determinism guarantee holds only while nothing else writes to the run's bank. HTTP withdrawals against a run bank's accounts are allowed and safe because of the locks, but they void reproducibility (documented in ADR-004).
- `customers:generate` is a separate tool. It adds customers to an **existing** managed bank, for M5 load tests. Runs never use it.

**D2. Ledger batch API** (new, ledger top-level package). Simulation calls it synchronously, inside its per-tick transaction (CLAUDE.md §6).
```java
package com.bankrun.ledger;
public interface BatchLedgerService {
  /** MANDATORY tx. Opens n CUSTOMER_DEPOSIT accounts (customer_id NULL) in the bank's currency and posts one DEPOSIT
   *  entry per account (Dr CASH_RESERVE +b_i, Cr customer -b_i), key = journalKeyPrefix + i (i = 0..n-1).
   *  Account ids ascend with i. 1 <= n <= 1_000_000, every b_i > 0, prefix 1..280 printable ASCII.
   *  Unknown bank -> InvalidEntryException; duplicate key -> DuplicateIdempotencyKeyException (tx aborted). */
  OpenedDepositAccounts openFundedDepositAccounts(OpenDepositAccountsCommand cmd);
  /** MANDATORY tx. Settles withdrawals in array order (= priority if liquidity runs out). Algorithm D3. */
  BatchWithdrawalResult settleWithdrawals(WithdrawalBatch batch);
  /** readOnly. Natural balances in input order; any missing id -> AccountNotFoundException. */
  long[] balancesOf(long[] accountIds);
}
public record OpenDepositAccountsCommand(long bankId, long[] openingMinor, String journalKeyPrefix, String createdBy,
                                         Long simRunId, Long simTime) {}          // compact ctor validates, clones array
public record OpenedDepositAccounts(long bankId, Currency currency, long[] accountIds, long totalMinor) {}
public record WithdrawalBatch(long bankId, Currency currency, long[] accountIds, long[] amountsMinor,
                              String journalKeyPrefix, String createdBy, long simRunId, long simTime) {}
      // same length 1..1_000_000, amounts > 0, distinct ids (else InvalidEntryException); arrays cloned
public enum BatchOutcome { SETTLED, REJECTED_INSUFFICIENT_FUNDS, REJECTED_BANK_FAILED, REJECTED_GATE_CLOSED }
public record BatchWithdrawalResult(BatchOutcome[] outcomes, long[] balancesAfter /* natural, aligned */,
                                    int settledCount, long settledMinor, int waterfallCalls,
                                    boolean bankFailed, long reserveAfterMinor) {}
```
- Journal keys are `journalKeyPrefix + "w" + accountId` for withdrawals and `journalKeyPrefix + "wf" + iteration` for the waterfall prefix passed to `raiseCash`.
- The simulation prefix is `"sim:" + runId + ":t" + tick + ":"`. No client key can produce a `sim:` key, because every client key reaches the journal behind `withdrawal:`, `deposit:`, `capital:`, `seed:`, `waterfall:` or `gen:` (M2 lesson: keys are a namespace problem).
- **Set-based SQL instead of row-at-a-time.** Each flush is 4 round-trips, whatever the batch size:
  1. `SELECT nextval(pg_get_serial_sequence('journal_entry','id')) FROM generate_series(1, :n)`, then sort ascending. This pre-allocates ids. Accounts do the same with the `account` sequence.
  2. `INSERT INTO journal_entry (id, bank_id, sim_run_id, kind, idempotency_key, sim_time, created_by) OVERRIDING SYSTEM VALUE SELECT * FROM unnest(CAST(:ids AS bigint[]), …, CAST(:keys AS text[]), …)`. `occurred_at` keeps its DB default; it is audit only and never read by logic.
  3. `INSERT INTO posting (entry_id, account_id, amount_minor, currency) SELECT * FROM unnest(…)` with 2 rows per entry.
  4. `UPDATE account_balance ab SET balance_minor = ab.balance_minor + d.delta, version = ab.version + 1, updated_at = now() FROM unnest(CAST(:ids AS bigint[]), CAST(:deltas AS bigint[])) AS d(id, delta) WHERE ab.account_id = d.id RETURNING ab.account_id, ab.balance_minor`.
     - Deltas are **aggregated per account in Java** from sorted arrays: one customer delta each, and one reserve delta of −Σ. A duplicate id in `UPDATE … FROM` would silently apply once.
     - The returned count must equal the number of ids, and every returned balance must equal the value pre-computed from the locked rows. Otherwise throw `IllegalStateException`, which rolls back the whole tick.
- Arrays are bound as `Long[]`/`String[]` params with explicit `CAST(… AS bigint[])`. PgJDBC `setObject` sends a single array parameter, so the 32,767 bind-parameter limit of `IN (:ids)` and of rewritten JDBC batches cannot be hit.
- Rejected alternatives:
  - `JdbcTemplate.batchUpdate` + `reWriteBatchedInserts=true`: N statements, generated ids hard to map, and the parameter limit per rewritten statement.
  - `COPY`: no `RETURNING`, and an awkward fit inside a Spring tx.
  - The learning notes explain all three.
- **Guarantees kept:**
  - **Sum-to-zero.** Each withdrawal and deposit is its **own** 2-leg entry, built as `+a/−a`. The existing deferred `ledger_check_entry_balanced` trigger still checks every entry at COMMIT, so 3 cheap firings per entry (one per row inserted). A single entry with N postings is forbidden: that trigger is O(N²).
  - **Projection.** It is updated in the same tx. `ck_account_balance_non_negative` stays the DB backstop.
  - **Idempotency.** `ux_journal_entry_idempotency_key` is the backstop. A duplicate key throws `DuplicateKeyException` → `DuplicateIdempotencyKeyException`, and the whole tick rolls back.
  - **Account validation.** One query: `SELECT count(*) FROM account WHERE id = ANY(:ids) AND bank_id = :b AND type = 'CUSTOMER_DEPOSIT' AND currency = :c` must equal n.
- No `withdrawal_request` rows and no `WithdrawalSettled` events are written for batch withdrawals. Those belong to the HTTP idempotency path, and 50k events would swamp `event_publication`.

**D3. Batch settlement algorithm** (`ledger.internal.DefaultBatchLedgerService.settleWithdrawals`).
1. **Lock.** Take `lockIds = sorted(accountIds ∪ {reserve} ∪ port.withdrawalLockSet(bankId))` in **one** statement: `SELECT … FROM account_balance WHERE account_id = ANY(:ids) ORDER BY account_id FOR UPDATE` (new `BalanceRepository.lockForUpdateAny(long[])`). This keeps the global order of ADR-002 / M2 D2: balances ascending, then `bank_treasury`.
2. If `port.isFailed` → every outcome is `REJECTED_BANK_FAILED`. Else if `port.isWithdrawalGateClosed` → every outcome is `REJECTED_GATE_CLOSED`. Nothing is posted.
3. Every request with amount > locked customer balance → `REJECTED_INSUFFICIENT_FUNDS`. The others form the FIFO list `pending`, in array order.
4. Loop, with `iter = 0`:
   1. **Pay.** `reserve` is the reserve balance re-read under the held lock (`ledger.lockBalances(Set.of(reserveId))`, a no-op re-lock). Take the longest prefix of `pending` whose sum ≤ `reserve`. If it is non-empty, **flush** it (D2 SQL), remove it from `pending`, and continue the loop.
   2. If `pending` is empty, stop.
   3. **Size the raise.** `cap = port.raisableCash(bankId)`. Find the largest `k ≥ 1` with `Σ pending[0..k) − reserve ≤ cap`. If no such `k` exists, use `k = 1`, and raiseCash decides exactly like a single withdrawal. Set `shortfall = Σ pending[0..k) − reserve`.
   4. **Raise.** Call `port.raiseCash(bankId, shortfall, prefix + "wf" + iter, createdBy, simRunId, simTime)`, then `iter++`. Act on the result:
      - `UNSUPPORTED` → throw `InsufficientLiquidityException`, and the tick rolls back. Run banks are always managed.
      - `BANK_FAILED` (ILLIQUID, nothing posted) → all of `pending` gets `REJECTED_BANK_FAILED`. Stop.
      - `RAISED` → if `port.isFailed` (INSOLVENT): flush `pending[0..k)`, which the M2 rule pays, and set the rest to `REJECTED_BANK_FAILED`. Stop. Otherwise continue the loop; the next pay step flushes ≥ 1 request.
5. The loop terminates: each iteration flushes ≥ 1 request, raises and then flushes, or fails.
- **Batch vs sequential.** Outcomes equal M2's one-by-one processing in the same order, except for waterfall rounding granularity (≤ 1 minor unit per step per raise call). This is documented and tested on twin banks in M3.3.

**D4. Ledger SPI and treasury additions.**
- `LiquidityPort` gets **default** methods, so the M2 test fakes still compile:
  ```java
  default boolean isWithdrawalGateClosed(long bankId) { return false; }   // locks held
  /** Locks held. Conservative cash the waterfall could raise now: if need <= raisableCash then raiseCash(need) covers.
   *  0 if failed/unmanaged. */
  default long raisableCash(long bankId) { return 0L; }
  default LiquidityResult raiseCash(long bankId, Money shortfall, String prefix, String createdBy,
                                    Long simRunId, Long simTime) { return raiseCash(bankId, shortfall, prefix, createdBy); }
  ```
  - `TreasuryLiquidityPort` overrides all three. Its 4-arg `raiseCash` delegates to the 6-arg one with nulls, and the planned entries carry `simRunId`/`simTime`.
  - `raisableCash` checks the row status, re-reads the held balances, and returns `WaterfallPlanner.plan(input with need = addExact(L1, L2A, 2×loans, 1)).raisedMinor()`.
  - Why it is conservative: the step analysis shows that with a smaller need, each sale step takes the same or less and the CB step draws ≤, so loan encumbrance can only shrink. Property-tested.
- `TreasuryService` additions:
  ```java
  /** REQUIRED tx (joins caller). Internal only, no HTTP. Key must start with "sim:". 1..1_000_000 deposits.
   *  Same steps as createBank, but deposits via BatchLedgerService.openFundedDepositAccounts(prefix = depositKeyPrefix)
   *  and seed_deposit_account_ids stored as '{}' (an 800 KB array would be de-TOASTed on every findByBankId).
   *  No replay: duplicate key -> DuplicateIdempotencyKeyException. Equity <= 0 -> InvalidBalanceSheetException. */
  CreatedBulkBank createBulkBank(BulkBankCommand c);
  /** Locks only the bank_treasury row (like setCentralBankFacility). BankNotFoundException if unmanaged. */
  void setWithdrawalGate(long bankId, boolean closed);
  public record BulkBankCommand(String name, Currency currency, long cashMinor, long hqlaL1Minor, long hqlaL2aMinor,
      long loansMinor, long[] depositsMinor, long depositInsuranceCapMinor, boolean centralBankFacilityEnabled,
      BigDecimal cbPenaltyRate, String idempotencyKey, String depositKeyPrefix, Long simRunId) {}
  public record CreatedBulkBank(long bankId, String currency, long initialEquityMinor, BankAccountIds accounts,
      long[] depositAccountIds) {}
  ```
- `createBank` (HTTP) now rejects client keys starting with `sim:` (`InvalidIdempotencyKeyException` → 400), which reserves that prefix in `bank_treasury.idempotency_key`.

**D5. Withdrawal gate on the HTTP path (423).**
- `DefaultWithdrawalService.attempt` check order after locks: raced key → `isFailed` (503) → **`isWithdrawalGateClosed` → throw `WithdrawalGateClosedException(bankId, accountId)`** → funds → liquidity.
- The exception rolls back the tx, so nothing is persisted. The gate is transient, so a later retry with the same key is a fresh attempt.
- `LedgerProblemHandler` maps it to 423, type `urn:bankrun:problem:withdrawal-gate-closed`, with no `Retry-After`.
- The gate is a column on the treasury-owned row, `bank_treasury.withdrawal_gate_closed` (V8). The batch path enforces it too (D3 step 2).
- The **daily withdrawal limit** is a simulation-only lever applied per customer per virtual day. The HTTP path has no daily limit; a real-time day would need wall-clock accounting, which is out of M3 scope (ADR-004).

**D6. Determinism.**
- **Streams:**
  - `root = new SplittableRandom(seed)`. Split order is fixed in code: (1) `gen = root.split()`, (2) `behaviourRoot = root.split()`, (3) `arrival = root.split()`.
  - Per-customer streams: `cust[i] = behaviourRoot.split()` for i = 0..n−1, in ascending order.
  - The generator consumes `gen` sequentially, with exactly 4 draws per customer (segment, bucket, balance, degree).
- **Common random numbers.** Every customer consumes exactly **2 draws per tick**, `nextLong(1_000_000_000L)` (decision) and `nextLong(maxMicro−minMicro+1)` (fraction), whatever its state. Changing one lever therefore does not shift any other customer's random sequence; M6 paired comparisons rely on this.
- **Arrival order.** Within a tick, the decider indices are collected in ascending order, then Fisher–Yates shuffled with `arrival.nextInt(i+1)`.
- **Stable iteration:**
  - customer state is structure-of-arrays indexed by ordinal;
  - scheduled events use a `PriorityQueue` with comparator `(simTime, seq)`, and the engine only calls `poll()`;
  - no `HashMap`/`HashSet`, parallel streams or `Set` iteration in `simulation/internal/engine`;
  - DB reads always `ORDER BY`;
  - canonical text uses `Long.toString`/`toPlainString`, never `String.format`.
- **No wall clock in the economic run.** `VirtualClock` maps tick → sim seconds. Journal `sim_time` is the end of the tick, `(t+1)×tickSeconds`. `occurred_at`, `started_at`/`finished_at` and `created_at` are audit only and never read.
- **Within a tick, decisions read only state as of the end of tick t−1.** So they do not depend on intra-tick order.
- **Probabilities are fixed-point `long`** in nano units (1e-9), not `BigDecimal`, because of the 57.6M evaluations per run (100k × 576). This is a documented deviation in ADR-004: Approved by the user in chat on 2026-12-10.
  - JSON rates are Strings → `BigDecimal` (scale ≤ 6) → converted **once** at compile time with one FLOOR, e.g. `nanoPerTick = rate × 1e9 × tickMinutes / 60`, `divide(…, 0, FLOOR).longValueExact()`;
  - multipliers and fractions are micro (1e-6) `long`s via `movePointRight(6)`, `setScale(0, UNNECESSARY)`;
  - hot-loop arithmetic is `Math.multiplyExact` + `Math.floorDiv`, which is exact and platform-independent;
  - persisted ratios (`lcr`, `outflow_share`, `panic_share`) stay `BigDecimal` scale 6 FLOOR.

**D7. Behaviour model** (pure `BehaviourModel`, compiled from scenario params).
- Constants are per tick in nano units:
  - `base`, `shockPeak_k`, `contagion`, `uninsured`, `relief = rate × bps`, each computed in BigDecimal with a single FLOOR;
  - `decayTicks_k = decayHours_k × 60 / tickMinutes`;
  - `m_seg` in micro;
  - `REF_DEGREE = 10`.
- Shock: `S_t = Σ_k (t ≥ t0_k && t − t0_k < decayTicks_k ? floorDiv(shockPeak_k × (decayTicks_k − (t − t0_k)), decayTicks_k) : 0)`.
- Contagion share: `share_ppm(t)` = settled outflow in the trailing `contagionWindowHours` (ticks `t−W..t−1`) × 1_000_000 / D0, FLOOR, computed once per tick with BigDecimal.
- The model, per customer:
```
C_t   = floorDiv(contagion × share_ppm(t), 1_000_000)
Cdeg  = floorDiv(C_t × degree_i, REF_DEGREE)
U_i   = balance_i > insuranceCap ? uninsured : 0
p     = base + floorDiv(m_seg × (S_t + Cdeg + U_i), 1_000_000) − (t ≥ tRaise ? relief : 0)
p     = clamp(p, 0, 1_000_000_000)
withdraws  <=> draw1 < p                   (draw1 = cust[i].nextLong(1_000_000_000))
fracMicro  = minMicro + draw2              (draw2 = cust[i].nextLong(maxMicro - minMicro + 1))
amount     = min(balance, max(1, floorDiv(balance × fracMicro, 1_000_000)))
```
- Customer state is `CALM → DONE` after its withdrawal (one-shot panic), or `CALM → QUEUED` when blocked.
- A QUEUED customer does not re-decide; it re-attempts its remaining target each tick, capped at its balance. It still consumes its 2 draws.
- **Gate closed:** deciders become QUEUED with their target, and no ledger call is made.
- **Daily limit `L`:** `amount = min(amount, L − withdrawnToday_i)`, with `day = simTime / 86400`. If the limit is hit, the residual target stays QUEUED until the next day.
- **Ledger results drive state:** `balancesAfter` refreshes the mirror. `REJECTED_INSUFFICIENT_FUNDS` → DONE. `bankFailed` → the run ends.
- `queue_len` = number of QUEUED customers. `panic_share` = (#customers ≠ CALM) / n.
- Hand vectors (binding, `tickMinutes 5`, SVB-like start values from D11):
  - constants: base 1_666, shockPeak 833_333, contagion 4_166_666, uninsured 166_666, decayTicks 288, CORP m 3_000_000;
  - **V1**: retail, degree 5, insured, t = t0, share 0 → `p = 1_666 + 833_333 = 834_999`;
  - **V2**: corporate, degree 20, uninsured, t − t0 = 72, share_ppm 50_000 → S = 624_999, C = 208_333, Cdeg = 416_666, inner 1_208_331, seg 3_624_993 → **p = 3_626_659**;
  - **V3**: V2 with a 50 bps raise at relief 0.000002 → relief = floor(0.0001 × 1e9 × 5/60) = 8_333 → **p = 3_618_326**;
  - **V4**: t < t0 or t − t0 ≥ 288 → S = 0;
  - **V5**: an inner value driving p above 1e9 → p = 1_000_000_000;
  - **amount**: balance 500_000_000, frac 750_000 → 375_000_000. Frac 1 on balance 1 → 1.

**D8. Customer generator** (pure, mix `DEFAULT`, all minor units).
- Segment: `r = gen.nextLong(1_000_000)`. RETAIL if < 900_000, SME if < 980_000, else CORPORATE.
- Then `bucket = gen.nextLong(100)`, `balance = lo + gen.nextLong(hi − lo + 1)`, `degree = dlo + gen.nextLong(dhi − dlo + 1)`, with these ranges:

| Segment | Balance buckets [lo, hi] | Degree |
|---|---|---|
| RETAIL | bucket < 60: [10_000, 500_000]; < 90: [500_001, 5_000_000]; else: [5_000_001, 30_000_000] | [1, 10] |
| SME | [5_000_000, 200_000_000] (bucket ignored) | [3, 20] |
| CORPORATE | [100_000_000, 2_000_000_000] | [10, 50] |

- Output is `GeneratedCustomers` (SoA: `byte[] segment`, `long[] opening`, `int[] degree`, `long total` via `addExact`).
- Max total for 1M customers is ≤ 2e15, far from overflow. This bounds the M2 known issue "no upper bound on amounts" for simulated banks.
- Insured/uninsured is per account, and each customer has exactly 1 account, which resolves the M2 note about aggregating per customer.

**D9. "Identical result" = `result_sha256`** (`RunFingerprint`): SHA-256 hex of the UTF-8 canonical text below, with lines joined by `\n`. Run ids, bank and account ids and timestamps are excluded.
```
V1|<effective params_sha256>|<seed>|<customers>|<durationSimSeconds>|<tickSimSeconds>
T|<tick>|<deciders>|<settledCount>|<settledMinor>|<rejectedCount>|<queueLen>          (every tick, ascending)
S|<simTime>|<bankStatus>|<deposits>|<insured>|<uninsured>|<cash>|<l1>|<l2a>|<loans>|<cb>|<losses>|<equity>|<hqlaAfterHaircut>|<lcr plain or ->|<survivalH>|<outflowShare>|<panicShare>|<gate>|<cb>   (each snapshot)
C|<ordinal>|<final natural balance read from ledger via balancesOf>        (every customer, ascending ordinal)
O|<SURVIVED|FAILED>|<failureReason or ->|<failedAtSimTime or ->
```

**D10. Engine, time and the transaction per tick** (`RunEngine`, simulation.internal.engine).
- Times:
  - a tick lasts `tickSeconds = tickMinutes × 60` (default 300);
  - there are `T = durationSeconds / tickSeconds` ticks, 576 for 48 h;
  - tick `t` covers `(t·Δ, (t+1)·Δ]`.
- **Time advance:** fixed increments for customer decisions, plus a next-event queue of `ScheduledEvent(simTime, seq, type, payload)` for `CB_TOGGLE`, `GATE_CLOSE`, `GATE_OPEN`, `RATE_RAISE` and `SNAPSHOT`.
- **Setup** runs in one `TransactionTemplate` (READ_COMMITTED):
  1. conditional `UPDATE sim_run SET status = 'RUNNING' … WHERE id = :id AND status = 'QUEUED'`, which must hit 1 row;
  2. generate customers;
  3. compute the assets: `D = Σ`, then `cash/l1/l2a/loans = floor(D × ratio)` (BigDecimal FLOOR);
  4. `treasury.createBulkBank(key "sim:run:" + runId, depositKeyPrefix "sim:" + runId + ":open:", simRunId)`;
  5. insert `sim_customer` with unnest;
  6. set `sim_run.bank_id`;
  7. take snapshot 0.
- **Tick t:**
  1. Pop events with `simTime ≤ t·Δ` and apply them in order. Treasury calls (`setCentralBankFacility`, `setWithdrawalGate`) run inside this tick's tx.
  2. Compute decisions in memory (pure `TickPlanner`).
  3. Only if there is a decision, an event or a due snapshot: open the tick tx, call `batch.settleWithdrawals(…, simTime=(t+1)·Δ)` when the gate is open and there are requests, take the snapshot when `(t+1)·Δ` is a multiple of 3600 or the bank failed, then commit.
  4. Apply the batch result to `RunState` **only after commit**.
  5. A tick tx exception → the run is ERROR, with no retry in M3.
- **Snapshot:**
  - `treasury.liquidity(bankId)` is called inside the tick tx; it is authoritative and sees this tx's own writes. Only about 49 calls per run, so the two 100k-row aggregates stay affordable;
  - plus the engine counters;
  - then publish `RunSnapshotTaken` (D12) and `UPDATE sim_run SET sim_time, snapshot_count`;
  - the LCR gate rule is evaluated right after: if the gate is open, `lcr != null` and `lcr.compareTo(threshold) < 0`, close it now (`setWithdrawalGate(true)` in the same tx) and schedule `GATE_OPEN` after `reopenAfterHours`.
- **End:**
  - the bank failed in tick t → `outcome FAILED`, `failed_at_sim_time = (t+1)·Δ`, `failure_reason` from the report, and the run stops;
  - otherwise SURVIVED at `T·Δ`.
  - The final tx computes `RunFingerprint` (reading `balancesOf`) and sets `COMPLETED`, `outcome`, `result_sha256` and `finished_at`.
- `outflow_share` = cumulative settled / D0, and `panic_share` = non-CALM / n, both `divide(…, 6, FLOOR)`.

**D11. Scenario JSON (schemaVersion 1).**
- All rates are JSON **strings**:
  - per-hour rates: `^(0(\.\d{1,6})?|1(\.0{1,6})?)$`;
  - multipliers: `^\d{1,2}(\.\d{1,6})?$` ≤ 10;
  - LCR threshold: `^\d{1,3}(\.\d{1,6})?$`.
- Money values are JSON integers. Floats for integers are rejected, as in Jackson config M1.
- Validation: `customers` 1..1,000,000; `durationHours` 1..168; `tickMinutes` ∈ {1, 5, 15}; asset ratio sum ≥ `1.010000`; ≤ 10 shocks, `atHour < durationHours`, `decayHours` 1..168; `contagionWindowHours` 1..48; `min ≤ max` fractions in (0, 1]; `bps` 0..1000; cap 0..10^13; daily limit null or > 0.
- The normalized params (Jackson `JsonMapper` with `SORT_PROPERTIES_ALPHABETICALLY` + `ORDER_MAP_ENTRIES_BY_KEYS`; Boot 4 uses Jackson 3, `tools.jackson.*`) are hashed to `params_sha256`. JSONB key order is never trusted.
- Full example (SVB-like starting values; M3.12 may only retune the values marked †):
```json
{"schemaVersion":1,"code":"SVB_LIKE","name":"SVB-like run","description":"Uninsured-heavy bank, rumor at h0, no CB facility",
 "defaultSeed":42,"customers":100000,"durationHours":48,"tickMinutes":5,"currency":"USD",
 "balanceSheet":{"cashRatio":"0.050000","hqlaL1Ratio":"0.050000","hqlaL2aRatio":"0.100000","loansRatio":"0.880000"},
 "behaviour":{"baseRatePerHour":"0.000020",
   "shocks":[{"atHour":0,"peakPerHour":"0.010000","decayHours":24}],
   "contagionPerHour":"0.050000","contagionWindowHours":6,"uninsuredPenaltyPerHour":"0.002000",
   "segmentMultiplier":{"RETAIL":"1.000000","SME":"1.500000","CORPORATE":"3.000000"},
   "withdrawFraction":{"min":"0.500000","max":"1.000000"}},
 "policy":{"depositInsuranceCapMinor":25000000,
   "centralBankFacility":{"enabled":false,"penaltyRate":"0.010000","toggleAtHour":null},
   "withdrawalLimitPerDayMinor":null,
   "withdrawalGate":{"closeAtHour":null,"closeWhenLcrBelow":null,"reopenAfterHours":null},
   "depositRateRaise":{"atHour":null,"bps":0,"reliefPerHourPerBp":"0.000002"}}}
```
- Built-in differences from SVB-like (files `res/scenarios/{calm,rumor,svb-like,digital-run}.json`). † marks a starting value M3.12 may retune.

| | Calm | Rumor | SVB-like | Digital-speed |
|---|---|---|---|---|
| balanceSheet cash/L1/L2A/loans | .10/.20/.20/.60 | .10/.20/.20/.60 | .05/.05/.10/.88 | .05/.05/.10/.88 |
| shocks | none | atHour 6, peak .002000†, decay 12 | atHour 0, peak .010000†, decay 24 | atHour 0, peak .060000†, decay 6 |
| contagion / window h | .010000 / 6 | .020000 / 6 | .050000† / 6 | .200000† / 1 |
| uninsured penalty | .000000 | .000500 | .002000 | .004000 |
| multipliers R/SME/CORP | 1/1.5/3 | 1/1.5/3 | 1/1.5/3 | 1/2/4 |
| CB facility | on | on | off | off |
- `BuiltInScenarios` (an `ApplicationReadyEvent` listener) inserts each file with `INSERT … ON CONFLICT (code, params_sha256) DO NOTHING`. `GET /api/scenarios` lists custom rows plus, for each built-in `code`, the row with the highest id.
- Run overrides in the `POST …/runs` body: `seed`, `customers`, `durationHours` and `policy` (the whole object, for M4 sliders). The effective params are stored on `sim_run.params` with their sha.

**D12. Events, metrics ownership and SSE.**
- `RunSnapshotTaken` (simulation API record, fields of D9's `S` line + `runId`, `currency`, `outflowMinorSinceLast`, `withdrawalsSettledTotal`, `queueLen`; ratios as plain-String scale 6) is published inside the tick tx.
- Metrics owns `metric_snapshot` (V10). `metrics.internal.SnapshotListener` is an `@ApplicationModuleListener`: async, after commit, its own tx, tracked in `event_publication`. It runs `INSERT … ON CONFLICT (sim_run_id, sim_time) DO NOTHING`, so redelivery is idempotent and out-of-order delivery is harmless.
- `@EnableAsync` is added on `BankrunApplication`. The simulation's run executor is a **private** `ExecutorService` inside `RunExecutor`, **not** a bean. Registering an `Executor` bean would make Boot's `applicationTaskExecutor` back off.
- Metrics reads run state only through the simulation API `SimulationRuns.find(runId) → Optional<RunView>`. Dependency `metrics → simulation`; simulation never imports metrics. Update the `metrics`/`simulation` `package-info` Javadoc accordingly; it is wording only, and `ModularityTests` is untouched.
- **SSE** `GET /api/runs/{runId}/stream` (metrics.web):
  - unknown run → 404 problem before streaming;
  - otherwise an `SseEmitter` (timeout 15 min) fed by a virtual thread that polls `metric_snapshot WHERE sim_run_id = ? AND sim_time > :last ORDER BY sim_time` every 250 ms of wall time (wall time is allowed here because this is delivery, not the economic run);
  - each row is sent as `id: <simTime>`, `event: snapshot`, `data: <json>`, and `Last-Event-ID` resumes after that sim time;
  - the stream ends with `event: end`, `data: {"runId":…,"status":…,"outcome":…}` once the run is terminal and either the persisted count ≥ `snapshotCount` (COMPLETED) or the status is ABORTED/ERROR.
  - This gives ordered delivery and late-join replay with no in-memory pub/sub.
- **Report** `GET /api/runs/{runId}/report`:
  - 409 `run-not-finished` while QUEUED/RUNNING, or COMPLETED but `count < snapshotCount`;
  - 200 otherwise. Body: `runId, scenarioId, seed, customers, status, outcome, failureReason, failedAtSimTime, currency, initialDepositsMinor, finalDepositsMinor, totalWithdrawnMinor, outflowShareAt24h (null if ended earlier), outflowShareFinal, minLcr, minSurvivalHorizonHours, peakQueueLen, peakPanicShare, realizedLossesMinor, finalEquityMinor, withdrawalsSettled, snapshotCount, resultSha256`. Ratios are strings and money is integers.

**D13. Run lifecycle, async execution and restart.**
- `sim_run.status`: `QUEUED → RUNNING → COMPLETED | ERROR`, and `QUEUED|RUNNING → ABORTED`. Terminal states are immutable, enforced by a DB guard trigger.
- **`RunService.startRun`** (not `@Transactional`; the M1 D7 shape):
  1. validate the key and body;
  2. fast path `findByKey`: same `request_sha256` → replay (200), different → `IdempotencyKeyReusedException` (422);
  3. busy check: `count(QUEUED|RUNNING) ≥ bankrun.simulation.max-pending` (default 20) → `SimulationBusyException` (503 + `Retry-After: 5`);
  4. insert QUEUED in a tx;
  5. **after commit** submit to `RunExecutor`, a fixed pool of `bankrun.simulation.max-concurrent` threads (default 2).
  - A same-key race ends in `DuplicateKeyException` → fresh-tx replay. Only the winner submits.
- `request_sha256` is over `scenarioId|seed|customers|durationHours|canonical(policy or "-")`.
- `RunExecutor` catches everything → marks the run ERROR (`error_code = 'ENGINE_ERROR'`, details only in logs).
- **`RunRecovery`** (`ApplicationReadyEvent`): `UPDATE sim_run SET status = 'ABORTED', error_code = 'RESTART', finished_at = now() WHERE status IN ('QUEUED','RUNNING')`.
  - The ledger stays correct because every tick is one tx; the aborted run's bank is simply abandoned.
  - Single node only, documented.

**D14. Idempotency-Key on new endpoints.**

| Endpoint | Key | Notes |
|---|---|---|
| `POST /api/scenarios/{id}/runs` | **required** | It creates a bank and moves money. 202 / 200 replay with identical bytes (body has only immutable fields) / 422 reuse / 400 missing. |
| `POST /api/banks/{id}/customers:generate` | **required** | Journal keys `"gen:" + key + ":" + i`, unique per (key, i) because i is digits. Row in `customer_generation` (UNIQUE key, `request_sha256` of `bankId\|count\|seed\|mix`). Unknown or unmanaged bank → 404 `bank-not-found`. FAILED bank → 409 `bank-failed`; this resolves the M2 known issue for this path. `count` 1..100,000. |
| `POST /api/scenarios` | not required | No money moves. 201. |
| GET endpoints | — | — |

## Migrations
**`V8__treasury_withdrawal_gate.sql`** (treasury): `ALTER TABLE bank_treasury ADD COLUMN withdrawal_gate_closed BOOLEAN NOT NULL DEFAULT false;` This uses a PG11+ fast default with no table rewrite. The guard trigger does not cover this column, which is intended.

**`V9__simulation.sql`** (simulation):
```sql
CREATE TABLE scenario (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  code TEXT NULL CHECK (code ~ '^[A-Z][A-Z0-9_]{1,39}$'),
  name TEXT NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
  description TEXT NULL CHECK (char_length(description) <= 2000),
  built_in BOOLEAN NOT NULL,
  params JSONB NOT NULL,
  params_sha256 CHAR(64) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT ck_scenario_builtin_code CHECK (built_in = (code IS NOT NULL)),
  CONSTRAINT ux_scenario_code_sha UNIQUE (code, params_sha256));
CREATE TABLE sim_run (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  scenario_id BIGINT NOT NULL REFERENCES scenario(id),
  idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
  request_sha256 CHAR(64) NOT NULL,
  seed BIGINT NOT NULL,
  customer_count INT NOT NULL CHECK (customer_count BETWEEN 1 AND 1000000),
  duration_sim_seconds BIGINT NOT NULL CHECK (duration_sim_seconds BETWEEN 3600 AND 604800),
  tick_sim_seconds INT NOT NULL CHECK (tick_sim_seconds IN (60, 300, 900)),
  params JSONB NOT NULL, params_sha256 CHAR(64) NOT NULL,
  status TEXT NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','COMPLETED','ABORTED','ERROR')),
  bank_id BIGINT NULL REFERENCES bank(id),
  sim_time BIGINT NOT NULL DEFAULT 0 CHECK (sim_time >= 0),
  snapshot_count INT NOT NULL DEFAULT 0 CHECK (snapshot_count >= 0),
  outcome TEXT NULL CHECK (outcome IN ('SURVIVED','FAILED')),
  failure_reason TEXT NULL CHECK (failure_reason IN ('ILLIQUID','INSOLVENT')),
  failed_at_sim_time BIGINT NULL,
  result_sha256 CHAR(64) NULL,
  error_code TEXT NULL CHECK (error_code IN ('ENGINE_ERROR','RESTART')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(), started_at TIMESTAMPTZ NULL, finished_at TIMESTAMPTZ NULL,
  CONSTRAINT ux_sim_run_idempotency_key UNIQUE (idempotency_key),
  CONSTRAINT ck_sim_run_completed CHECK (status <> 'COMPLETED' OR (outcome IS NOT NULL AND result_sha256 IS NOT NULL AND finished_at IS NOT NULL)),
  CONSTRAINT ck_sim_run_failed CHECK (outcome IS DISTINCT FROM 'FAILED' OR (failed_at_sim_time IS NOT NULL AND failure_reason IS NOT NULL)),
  CONSTRAINT ck_sim_run_not_failed CHECK (outcome = 'FAILED' OR (failed_at_sim_time IS NULL AND failure_reason IS NULL)),
  CONSTRAINT ck_sim_run_terminal CHECK (status NOT IN ('ABORTED','ERROR') OR (finished_at IS NOT NULL AND error_code IS NOT NULL)));
CREATE INDEX ix_sim_run_pending ON sim_run (status) WHERE status IN ('QUEUED','RUNNING');
CREATE TABLE customer_generation (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  bank_id BIGINT NOT NULL REFERENCES bank(id),
  idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
  request_sha256 CHAR(64) NOT NULL, seed BIGINT NOT NULL,
  customer_count INT NOT NULL CHECK (customer_count BETWEEN 1 AND 100000),
  total_deposits_minor BIGINT NOT NULL CHECK (total_deposits_minor > 0), currency CHAR(3) NOT NULL,
  retail_count INT NOT NULL, sme_count INT NOT NULL, corporate_count INT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT ux_customer_generation_idempotency_key UNIQUE (idempotency_key),
  CHECK (retail_count + sme_count + corporate_count = customer_count));
CREATE TABLE sim_customer (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  bank_id BIGINT NOT NULL REFERENCES bank(id),
  account_id BIGINT NOT NULL REFERENCES account(id),
  sim_run_id BIGINT NULL REFERENCES sim_run(id),
  generation_id BIGINT NULL REFERENCES customer_generation(id),
  ordinal INT NOT NULL CHECK (ordinal >= 0),
  segment TEXT NOT NULL CHECK (segment IN ('RETAIL','SME','CORPORATE')),
  opening_balance_minor BIGINT NOT NULL CHECK (opening_balance_minor > 0),
  network_degree INT NOT NULL CHECK (network_degree BETWEEN 1 AND 100),
  CONSTRAINT ux_sim_customer_account UNIQUE (account_id),
  CONSTRAINT ck_sim_customer_origin CHECK (num_nonnulls(sim_run_id, generation_id) = 1));
CREATE UNIQUE INDEX ux_sim_customer_run_ordinal ON sim_customer (sim_run_id, ordinal) WHERE sim_run_id IS NOT NULL;
CREATE UNIQUE INDEX ux_sim_customer_gen_ordinal ON sim_customer (generation_id, ordinal) WHERE generation_id IS NOT NULL;
```
Triggers (all raise `55000`):
- `scenario`, `customer_generation`, `sim_customer`: no UPDATE and no DELETE (`simulation_forbid_mutation()`).
- `sim_run_guard()` (BEFORE UPDATE OR DELETE):
  - DELETE is rejected;
  - when `OLD.status` is terminal, any change is rejected;
  - changes to `scenario_id, idempotency_key, request_sha256, seed, customer_count, duration_sim_seconds, tick_sim_seconds, params, params_sha256` are rejected;
  - `bank_id` may change only from NULL;
  - status transitions are restricted to the D13 graph.

The PLAN.md `customer.panic_threshold` is replaced by segment multiplier + degree. This deviation is recorded in ADR-004.

**`V10__metrics.sql`** (metrics):
```sql
CREATE TABLE metric_snapshot (
  sim_run_id BIGINT NOT NULL REFERENCES sim_run(id),
  sim_time BIGINT NOT NULL CHECK (sim_time >= 0),
  currency CHAR(3) NOT NULL,
  bank_status TEXT NOT NULL CHECK (bank_status IN ('OPERATING','FAILED')),
  deposits_minor BIGINT NOT NULL, insured_deposits_minor BIGINT NOT NULL, uninsured_deposits_minor BIGINT NOT NULL,
  cash_minor BIGINT NOT NULL, hqla_l1_minor BIGINT NOT NULL, hqla_l2a_minor BIGINT NOT NULL, loans_minor BIGINT NOT NULL,
  cb_borrowing_minor BIGINT NOT NULL, realized_losses_minor BIGINT NOT NULL, equity_minor BIGINT NOT NULL,
  hqla_after_haircut_minor BIGINT NOT NULL,
  lcr NUMERIC(24,6) NULL,                 -- unbounded ratio (HQLA / tiny outflows); bounded rates stay NUMERIC(9,6)
  lcr_compliant BOOLEAN NOT NULL, survival_horizon_hours INT NOT NULL CHECK (survival_horizon_hours BETWEEN 0 AND 720),
  outflow_share NUMERIC(9,6) NOT NULL CHECK (outflow_share BETWEEN 0 AND 1),
  outflow_minor_since_last BIGINT NOT NULL CHECK (outflow_minor_since_last >= 0),
  withdrawals_settled_total BIGINT NOT NULL, queue_len INT NOT NULL CHECK (queue_len >= 0),
  panic_share NUMERIC(9,6) NOT NULL CHECK (panic_share BETWEEN 0 AND 1),
  gate_closed BOOLEAN NOT NULL, cb_facility_enabled BOOLEAN NOT NULL,
  PRIMARY KEY (sim_run_id, sim_time));
-- append-only: BEFORE UPDATE OR DELETE -> 55000 (ON CONFLICT DO NOTHING never fires it)
```

## Package layout
```
ledger        + BatchLedgerService, OpenDepositAccountsCommand, OpenedDepositAccounts, WithdrawalBatch,
                BatchOutcome, BatchWithdrawalResult, WithdrawalGateClosedException; LiquidityPort (+3 defaults)
ledger.internal + DefaultBatchLedgerService; DefaultWithdrawalService (gate check)
ledger.internal.persistence  BalanceRepository (+lockForUpdateAny, applyDeltas, insertBalances, balancesOf),
                JournalRepository (+nextEntryIds, insertEntries, insertPostings), AccountRepository (+nextAccountIds,
                insertDepositAccounts, countCustomerAccounts)
treasury      + BulkBankCommand, CreatedBulkBank; TreasuryService (+createBulkBank, setWithdrawalGate)
treasury.internal  DefaultTreasuryService, TreasuryLiquidityPort; persistence BankTreasuryRepository/Row (+gate)
simulation    RunSnapshotTaken, SimulationRuns, RunView, RunStatus, RunOutcome, ScenarioNotFoundException,
              InvalidScenarioException, RunNotFoundException, SimulationBusyException, GenerationBankFailedException
simulation.internal.scenario  ScenarioParams (records), ScenarioJson, Rates, BuiltInScenarios, ScenarioService
simulation.internal.engine    CustomerGenerator, GeneratedCustomers, Segment, VirtualClock, BehaviourModel,
              CompiledBehaviour, RunState, TickPlanner, TickDecisions, ScheduledEvent, RunEngine, RunFingerprint
simulation.internal           RunService, RunExecutor, RunRecovery, DefaultSimulationRuns, CustomerGenerationService
simulation.internal.persistence ScenarioRepository, SimRunRepository, SimRunRow, SimCustomerRepository,
              CustomerGenerationRepository
simulation.web  ScenarioController, RunController, CustomerGenerationController, request/response records,
              SimulationProblemHandler (@RestControllerAdvice(basePackageClasses=ScenarioController.class), highest precedence)
metrics.internal  SnapshotListener, MetricSnapshotRepository, RunReportService, RunReport
metrics.web       RunStreamController, RunReportController, MetricsProblemHandler
```

## Progress (resume from here)
- Done and tested: M3.1, M3.2, M3.3, M3.4, M3.5, M3.6, M3.7. Nothing committed.
- Next: M3.8, M3.9, M3.10, M3.11, M3.12, M3.13, then the one Sonnet + ledger-guard review (CLAUDE.md §11).
- Open risk: `batch_open_100k_ms` 47-49 s and `bulk_bank_100k_ms` 38.9 s, so the 30 s DoD is not met by setup alone. Decide in M3.12.
- M3.7 API for M3.8: `CompiledBehaviour.compile`, `new RunState(...)`, `TickPlanner.customerStreams/plan`, `RunState.apply` after commit. Call `plan` for every tick; skip the ledger call when `decisions.isEmpty()`.

- M3.8–M3.13 and the review fixes done (2026-12-10). Open: 100k run takes 64 s / 83 s (target < 30 s). Nothing committed.

## Deviations found during execution
- M3.4: `sim_run_guard` also allows `QUEUED -> ERROR` (a failed setup tx rolls back to QUEUED, so M3.9 must be able to mark it ERROR).
- M3.4: `ck_sim_run_not_failed` uses `outcome IS NOT DISTINCT FROM 'FAILED'` (the `=` form let NULL outcomes through).
- M3.6 note for M3.7/M3.8: the daily limit uses `VirtualClock.day(t * tickSeconds)` (tick start), not the tick end.
- M3.8: the batch result is applied to RunState inside the tick tx, before the snapshot (not after commit); a rollback ends the run, so the state is discarded anyway.

## Tasks
Paths: main = `backend/src/main/java/com/bankrun/`, test = `backend/src/test/java/com/bankrun/`, mig = `backend/src/main/resources/db/migration/`, res = `backend/src/main/resources/`. Commands run from `backend/` with the CLAUDE.md §3 environment. Every check except M3.6/M3.7 needs Docker.

| ID | Task | Diff | Files (may touch) | Acceptance check | Depends on |
|----|------|------|-------------------|------------------|------------|
| M3.1 | Ledger batch API (D2, D3) + `LiquidityPort` default methods (D4) | S+ | main `ledger/{BatchLedgerService,OpenDepositAccountsCommand,OpenedDepositAccounts,WithdrawalBatch,BatchOutcome,BatchWithdrawalResult,LiquidityPort}.java`, `ledger/internal/DefaultBatchLedgerService.java`, `ledger/internal/persistence/{BalanceRepository,JournalRepository,AccountRepository}.java`; test `ledger/{BatchLedgerServiceTests,BatchLiquidityLoopTests}.java` | `./mvnw -B -ntp -Dtest='BatchLedgerServiceTests,BatchLiquidityLoopTests,LedgerServiceTests,WithdrawalServiceTests,WithdrawalLiquidityPortTests,LedgerInvariantsTests,ModularityTests' test` | — |
| M3.2 | HTTP withdrawal gate → 423 (D5) | S | main `ledger/WithdrawalGateClosedException.java`, `ledger/internal/DefaultWithdrawalService.java`, `ledger/web/LedgerProblemHandler.java`; test `ledger/WithdrawalGateTests.java` | `./mvnw -B -ntp -Dtest='WithdrawalGateTests,WithdrawalApiTests,WithdrawalBankFailedApiTests,WithdrawalLiquidityPortTests,IdempotencyRaceTests' test` | M3.1 |
| M3.3 | Treasury: V8 gate, `createBulkBank`, `setWithdrawalGate`, `raisableCash`, sim-stamped `raiseCash`, reserve the `sim:` key prefix (D4) | S+ | mig `V8__treasury_withdrawal_gate.sql`; main `treasury/{TreasuryService,BulkBankCommand,CreatedBulkBank}.java`, `treasury/internal/{DefaultTreasuryService,TreasuryLiquidityPort}.java`, `treasury/internal/persistence/{BankTreasuryRepository,BankTreasuryRow}.java`; test `treasury/{BulkBankTests,BatchWaterfallTests,WithdrawalGateLeverTests}.java`, `treasury/internal/RaisableCashPropertiesTests.java` | `./mvnw -B -ntp -Dtest='BulkBankTests,BatchWaterfallTests,WithdrawalGateLeverTests,RaisableCashPropertiesTests,TreasuryServiceTests,TreasurySchemaTests,BankApiTests,DerivedKeyNamespaceTests,WaterfallExecutionTests,ModularityTests' test` | M3.1 |
| M3.4 | V9 simulation schema + scenario model/validation/normalization (D11) + simulation API exceptions | S | mig `V9__simulation.sql`; main `simulation/{ScenarioNotFoundException,InvalidScenarioException,RunNotFoundException,SimulationBusyException,GenerationBankFailedException}.java`, `simulation/internal/scenario/{ScenarioParams,ScenarioJson,Rates}.java`; test `simulation/{SimulationSchemaTests}.java`, `simulation/internal/scenario/ScenarioJsonTests.java` | `./mvnw -B -ntp -Dtest='SimulationSchemaTests,ScenarioJsonTests,ModularityTests' test` | — |
| M3.5 | Built-in scenario JSONs + loader + scenario service/API + `SimulationProblemHandler` (all simulation error mappings) | H | res `scenarios/{calm,rumor,svb-like,digital-run}.json`; main `simulation/internal/scenario/{BuiltInScenarios,ScenarioService}.java`, `simulation/internal/persistence/ScenarioRepository.java`, `simulation/web/{ScenarioController,ScenarioResponseBody,SimulationProblemHandler}.java`; test `simulation/{BuiltInScenariosTests,ScenarioApiTests}.java` | `./mvnw -B -ntp -Dtest='BuiltInScenariosTests,ScenarioApiTests,ScenarioJsonTests' test` | M3.4 |
| M3.6 | Pure customer generator + virtual clock (D6, D8) | S | main `simulation/internal/engine/{CustomerGenerator,GeneratedCustomers,Segment,VirtualClock}.java`; test `simulation/internal/engine/{CustomerGeneratorTests,CustomerGeneratorPropertiesTests,VirtualClockTests}.java` | `./mvnw -B -ntp -Dtest='CustomerGeneratorTests,CustomerGeneratorPropertiesTests,VirtualClockTests' test` | — |
| M3.7 | Pure behaviour model + tick planner (D6, D7) | S | main `simulation/internal/engine/{BehaviourModel,CompiledBehaviour,RunState,TickPlanner,TickDecisions}.java`; test `simulation/internal/engine/{BehaviourModelTests,BehaviourModelPropertiesTests,TickPlannerTests}.java` | `./mvnw -B -ntp -Dtest='BehaviourModelTests,BehaviourModelPropertiesTests,TickPlannerTests' test` | M3.4, M3.6 |
| M3.8 | Run engine: setup, per-tick tx + batch posting, policy event queue, snapshots + `RunSnapshotTaken`, fingerprint, `SimulationRuns` (D9, D10) | S+ | main `simulation/{RunSnapshotTaken,SimulationRuns,RunView,RunStatus,RunOutcome}.java`, `simulation/internal/engine/{RunEngine,ScheduledEvent,RunFingerprint}.java`, `simulation/internal/DefaultSimulationRuns.java`, `simulation/internal/persistence/{SimRunRepository,SimRunRow,SimCustomerRepository}.java`, `simulation/package-info.java`; test `simulation/{SimulationFixtures,RunEngineTests,RunDeterminismTests}.java`, `simulation/internal/engine/RunFingerprintTests.java` | `./mvnw -B -ntp -Dtest='RunEngineTests,RunDeterminismTests,RunFingerprintTests,ModularityTests' test` | M3.1, M3.3, M3.5, M3.7 |
| M3.9 | Run API: idempotent `startRun`, `RunExecutor`, `RunRecovery`, `POST /api/scenarios/{id}/runs`, `GET /api/runs/{id}` (D13, D14) | S | main `simulation/internal/{RunService,RunExecutor,RunRecovery}.java`, `simulation/web/{RunController,StartRunRequestBody,StartRunResponseBody,RunStatusResponseBody}.java`, `res/application.yml` (`bankrun.simulation.*`); test `simulation/{RunApiTests,RunRecoveryTests,RunServiceTests}.java` | `./mvnw -B -ntp -Dtest='RunApiTests,RunRecoveryTests,RunServiceTests,ModularityTests' test` | M3.8 |
| M3.10 | `POST /api/banks/{id}/customers:generate` (D1, D14) | S | main `simulation/internal/CustomerGenerationService.java`, `simulation/internal/persistence/CustomerGenerationRepository.java`, `simulation/web/{CustomerGenerationController,GenerateCustomersRequestBody,GenerateCustomersResponseBody}.java`; test `simulation/{CustomerGenerationApiTests,CustomerGenerationServiceTests}.java` | `./mvnw -B -ntp -Dtest='CustomerGenerationApiTests,CustomerGenerationServiceTests,DerivedKeyNamespaceTests' test` | M3.8 |
| M3.11 | Metrics: V10, snapshot listener, report, SSE stream, `@EnableAsync` (D12) | S | mig `V10__metrics.sql`; main `BankrunApplication.java`, `metrics/package-info.java`, `metrics/internal/{SnapshotListener,MetricSnapshotRepository,RunReportService,RunReport}.java`, `metrics/web/{RunStreamController,RunReportController,MetricsProblemHandler}.java`; test `metrics/{MetricsSchemaTests,SnapshotListenerTests,RunStreamApiTests,RunReportApiTests}.java` | `./mvnw -B -ntp -Dtest='MetricsSchemaTests,SnapshotListenerTests,RunStreamApiTests,RunReportApiTests,EventPublicationSchemaTests,ModularityTests' test` | M3.8 (M3.9 for the HTTP tests) |
| M3.12 | Calibration, lever tests, performance test; tune † values only | S | res `scenarios/*.json` († values, and SVB/Digital balance-sheet ratios only if failure timing misses); test `simulation/{ScenarioCalibrationTests,PolicyLeverTests,RunPerformanceTests}.java`; `docs/metrics.md` | `./mvnw -B -ntp -Dtest='ScenarioCalibrationTests,PolicyLeverTests' test` then `./mvnw -B -ntp -Dbankrun.perf=true -Dtest=RunPerformanceTests test` | M3.9, M3.11 |
| M3.13 | Integration: full verify, greps, ADR-004, DoD evidence | S | glue fixes in M3.1–M3.12 files only; `docs/adr/ADR-004-scenario-engine-batch-posting-determinism.md` | script below | all |

### Task notes
**M3.1**
- Implement D2 and D3 exactly. Validate inputs in the record compact constructors (`InvalidEntryException`).
- `lockForUpdateAny(long[] sorted)`: `WHERE account_id = ANY(CAST(:ids AS bigint[])) ORDER BY account_id FOR UPDATE`. Missing ids → `AccountNotFoundException`.
- `balancesOf`: `unnest … WITH ORDINALITY JOIN account_balance ORDER BY ord`.
- `openFundedDepositAccounts`:
  - lock the reserve;
  - pre-allocate account ids and entry ids from the identity sequences, sorted;
  - insert accounts with `OVERRIDING SYSTEM VALUE`;
  - insert `account_balance` rows with `balance_minor = b_i`, normal_sign −1;
  - insert the entries and 2n postings;
  - apply the reserve `+Σ`, checked against the expected value.
- `BatchLedgerServiceTests` (unmanaged M1 bank, no port bean):
  - open 1000 accounts → balances, reserve += Σ, 1000 DEPOSIT entries with keys `prefix+i` and `sim_run_id`/`sim_time` set, reconcile clean;
  - settle with all requests funded → outcomes, `balancesAfter`, reserve, entries kind WITHDRAWAL, keys `prefix+"w"+id`;
  - an over-balance request → `REJECTED_INSUFFICIENT_FUNDS`, with others settled;
  - duplicate id in a batch, foreign-bank account or non-deposit account → `InvalidEntryException`, nothing persisted;
  - the same prefix twice → `DuplicateIdempotencyKeyException`, and the second tx leaves nothing;
  - shortfall on an unmanaged bank → `InsufficientLiquidityException`;
  - print `M3_METRIC batch_open_100k_ms` and `batch_settle_20k_ms` (one 100k open, one 20k settle).
- `BatchLiquidityLoopTests` use a `@Primary` scripted fake port in a nested `@TestConfiguration` imported only by this class (M2 risk: context caching). The fake has: `raisableCash` value, a `raiseCash` that posts a CAPITAL-kind refill, a `BANK_FAILED` mode, an insolvent-after-raise mode, and a gate flag. Cases:
  - k sizing;
  - ILLIQUID mid-batch: the prefix settles and the rest is `BANK_FAILED`;
  - INSOLVENT: the funded prefix settles and the rest is rejected;
  - the gate → all `GATE_CLOSED`;
  - the loop terminates with a 0-cap port.

**M3.2**
- Insert the check between `isFailed` and `WithdrawalDecision`.
- 423 ProblemDetail with extensions `accountId` and `bankId`; nothing persisted.
- Tests (fake port, own config): 423 with `application/problem+json`; no `withdrawal_request` row; after the gate opens the same key → 201; failed + gate closed → 503 (failed wins).

**M3.3**
- `createBulkBank`: share private steps with `createBank`. Deposits go through `BatchLedgerService.openFundedDepositAccounts`. Store the row with `'{}'` seeds. Validate the `sim:` key prefix, 1..1,000,000 deposits and `addExact`.
- `BulkBankTests`:
  - 10,000 deposits: balances equal the request, `balanced()`, reconcile clean, `seed_deposit_account_ids = '{}'`, deposit ids ascending;
  - a duplicate key → exception;
  - `createBank` with key `sim:x` → `InvalidIdempotencyKeyException`;
  - print `M3_METRIC bulk_bank_100k_ms` for one 100k bank.
- `RaisableCashPropertiesTests` (jqwik, pure planner): for random sheets and rates, `need ≤ raisable ⇒ plan(need).covers()`, and `raisable ≤ L1 + L2A + loans + G`.
- `BatchWaterfallTests` (real port, Scenario A sheet from M2):
  - a batch that drains cash → entries `sim:…:wf0:l1/l2a/cb` stamped with `sim_run_id`/`sim_time`;
  - an ILLIQUID batch → the prefix paid, the rest `BANK_FAILED`, bank FAILED, reconcile clean, `balanced()`;
  - an INSOLVENT batch (Scenario B) likewise;
  - **twin-bank equivalence**: 50 seeded withdrawals as one batch vs one by one through `WithdrawalService` on an identical bank (no failure) → identical outcomes and customer balances, and `|cash+L1+L2A+loans difference| ≤ 3 × waterfallCalls`.
- `WithdrawalGateLeverTests`: `setWithdrawalGate(true)` → HTTP 423 → `false` → 201; a FAILED bank still returns 503.

**M3.4**
- `ScenarioParams` is an immutable record tree.
- `ScenarioJson.parse(String) → ScenarioParams` throws `InvalidScenarioException` with a field path.
- `normalize`, `canonicalJson`, `sha256`, and `applyOverrides(params, seed?, customers?, durationHours?, policy?)`.
- `Rates.rate(String)` / `multiplier(String)` follow the regexes of D11 and return scale 6 BigDecimal (`setScale(6, UNNECESSARY)`).
- `ScenarioJsonTests`: the D11 example parses; each validation rule has one failing case; key order and whitespace do not change the sha; `"0.1"` normalizes to `"0.100000"`; float money is rejected; an override replaces the whole policy.
- `SimulationSchemaTests` (JdbcTemplate): CHECKs, the guard trigger (terminal immutable, illegal transition, immutable columns, `bank_id` only from NULL), the origin XOR, and the mutation ban (55000).

**M3.5**
- The four JSON files use exactly the D11 table values.
- `BuiltInScenarios` upserts them on `ApplicationReadyEvent`.
- Endpoints: `GET /api/scenarios` (built-ins first by code, then custom by id), `GET /api/scenarios/{id}`, `POST /api/scenarios` → 201 with normalized params.
- The handler maps:

  | Exception | HTTP / type |
  |---|---|
  | `InvalidScenarioException` | 400 `invalid-scenario` |
  | `ScenarioNotFoundException` | 404 `scenario-not-found` |
  | `RunNotFoundException` | 404 `run-not-found` |
  | `SimulationBusyException` | 503 `simulation-busy` + `Retry-After: 5` |
  | `GenerationBankFailedException` | 409 `bank-failed` |
  | treasury `BankNotFoundException` | 404 `bank-not-found` |
  | ledger `InvalidIdempotencyKeyException` | 400 |
  | ledger `IdempotencyKeyReusedException` | 422 |
  | missing header | 400 |
  | catch-all | 500 without details |

**M3.6**
- `CustomerGenerator.generate(SplittableRandom gen, int n)` per D8 (4 draws per customer).
- `VirtualClock(tickSeconds, durationSeconds)` with `ticks()`, `endOfTick(t)`, `isHourBoundary(simTime)` and `day(simTime)`.
- Tests:
  - same seed → identical arrays;
  - a different seed → different arrays;
  - every balance and degree within its D8 bounds;
  - segment counts sum to n;
  - total equals `Σ` via `addExact`;
  - jqwik: no value outside the bounds for any seed and n ≤ 2000;
  - pin the SHA-256 of the canonical output for (seed 42, n 1000) as a regression guard (recorded from the first green run).

**M3.7**
- `CompiledBehaviour.compile(ScenarioParams, tickMinutes)` produces the D7 constants.
- `BehaviourModel.probability(…)` and `amount(balance, fracMicro)` are pure; draws are passed in.
- `TickPlanner.plan(RunState, t, policyState, cust[], arrival) → TickDecisions(int[] customerIdx, long[] amount)` in arrival order. It implements exactly 2 draws per customer, the QUEUED/DONE states, the gate and the daily limit.
- `BehaviourModelTests` covers V1–V5, the amount vectors and the constant derivation for 1/5/15-minute ticks.
- `BehaviourModelPropertiesTests`: p ∈ [0, 1e9]; p is non-decreasing in shock, share, degree and uninsured; relief never raises p; deterministic.
- `TickPlannerTests`:
  - gate closed → no requests and the queue grows;
  - daily limit caps per virtual day and resets at the day boundary;
  - **CRN**: toggling one lever leaves `cust[i]` states identical for customers it does not affect;
  - the arrival order is a permutation that is identical for the same seed.

**M3.8**
- Implement D9 and D10 exactly.
- `SimulationFixtures.startAndRunSync(code, seed, customers, hours, policyOverride)` inserts a QUEUED run and calls `RunEngine.execute(runId)` synchronously.
- `RunEngineTests` (Calm, 2,000 customers, 6 h):
  - COMPLETED, SURVIVED;
  - `snapshot_count` = 7, with `RunSnapshotTaken` recorded through `@RecordApplicationEvents`;
  - every withdrawal entry has `sim_run_id` and `sim_time` = end of its tick;
  - reconcile clean and `balanced()`;
  - an injected failure (e.g. a fake `TreasuryService` throwing at tick 3, via its own config) → ERROR, partial ledger reconciles;
  - SVB-like with 2,000 customers stops at failure with `failed_at_sim_time` a multiple of 300.
- `RunDeterminismTests` asserts the DoD determinism bullet.
- `RunFingerprintTests` uses golden canonical text for a tiny hand-built input.

**M3.9**
- Implement D13 and D14.
- `StartRunRequestBody` fields: `seed?`, `customers?` (≤ `bankrun.simulation.max-customers`, default 1,000,000), `durationHours?`, `policy?`.
- Response 202 with `Location: /api/runs/{id}` and body `{runId, scenarioId, seed, customers, durationHours, statusUrl, streamUrl, reportUrl}`.
- `RunApiTests` (RANDOM_PORT):
  - 202, then poll GET `/api/runs/{id}` until COMPLETED (Calm, 1,000 customers, 3 h; 60 s deadline);
  - replay 200 with identical bytes and `Idempotent-Replayed: true`;
  - key reuse 422; no key 400; unknown scenario 404;
  - busy 503 with `max-pending=0` through `@TestPropertySource`.
- `RunRecoveryTests`: insert QUEUED and RUNNING rows, invoke `RunRecovery.recover()` → ABORTED with `error_code` RESTART; COMPLETED rows untouched.

**M3.10**
- Implement D14 for generate:
  1. `treasury.status` → 404 or 409;
  2. generate with `new SplittableRandom(seed).split()`;
  3. `openFundedDepositAccounts(prefix "gen:" + key + ":")`;
  4. insert `customer_generation` + `sim_customer`;
  5. a same-key race → fresh-tx replay.
- Response 201 `{generationId, bankId, count, seed, currency, totalDepositsMinor, retail, sme, corporate}`; replay 200 with identical bytes.
- `CustomerGenerationApiTests`: 201 / 200 / 422 / 400 (count 0, 100,001, float) / 404 unmanaged bank / 409 FAILED bank. Liquidity `cashMinor` rises by `totalDepositsMinor`; reconcile clean.
- `CustomerGenerationServiceTests`: a race of 10 same-key threads → 1 generation.

**M3.11**
- Implement D12.
- `SnapshotListenerTests`: publish via a run; poll the table with a 10 s deadline loop; a duplicate event leaves 1 row; append-only gives 55000.
- `RunStreamApiTests`: `java.net.http` `ofLines()`; `Content-Type: text/event-stream`; snapshot ids strictly increasing from 0 to 10800 for a 3 h run, then `end`. `Last-Event-ID: 3600` resumes at 7200. Unknown run → 404 problem.
- `RunReportApiTests`: 409 while RUNNING (`max-concurrent=0` keeps it QUEUED); 200 after COMPLETED with values equal to the snapshot extremes; `resultSha256` equals the `sim_run` value.

**M3.12**
- `ScenarioCalibrationTests` asserts the DoD bands, using the report service for the numbers.
- Procedure:
  - change only † values, one knob at a time: shock peak first, then contagion;
  - SVB/Digital balance-sheet ratios change only if failure timing misses;
  - print `M3_METRIC calib_<code>_seed<k> outflow24=… failedAt=…`;
  - after the bands pass, record the final values in the JSON and the numbers in `docs/metrics.md`.
- `PolicyLeverTests` asserts the DoD lever list at 10,000 customers, seed 1.
- `RunPerformanceTests` (`@EnabledIfSystemProperty(named = "bankrun.perf", matches = "true")`):
  - Rumor and SVB-like at 100,000 customers;
  - print `M3_METRIC run_<code>_100k_ms`, `setup_ms`, `loop_ms`, `snapshot_ms`, `withdrawals`;
  - assert < 30,000 ms each.
- Record all measured numbers in `docs/metrics.md`.

**M3.13 integration script**
```bash
cd backend && ./mvnw -B -ntp verify | tee /d/Tools/tmp/m3-verify.log
grep -E 'Tests run:.*Failures: 0, Errors: 0' /d/Tools/tmp/m3-verify.log | tail -1
./mvnw -B -ntp -Dbankrun.perf=true -Dtest=RunPerformanceTests test | grep M3_METRIC
grep -rnE '\b(double|float|Double|Float)\b' src/main/java && echo "CHECK FLOATS" || echo "no floating point in main"
grep -rnE 'new BigDecimal\([^"]|BigDecimal\.valueOf\([^)]*\.[0-9]' src/main/java || echo "BigDecimal construction OK"
grep -rn '\.divide(\|\.setScale(' src/main/java | grep -v RoundingMode && echo "MISSING ROUNDING" || echo "rounding OK"
grep -rnE 'Math\.random|new Random\(|Instant\.now\(|currentTimeMillis|LocalDateTime\.now' src/main/java/com/bankrun/simulation | grep -v RunExecutor && echo "NONDETERMINISM" || echo "simulation deterministic"
grep -rnE '\bHash(Map|Set)\b|parallelStream' src/main/java/com/bankrun/simulation/internal/engine && echo "ORDER RISK" || echo "engine order-stable"
grep -rn 'com.bankrun.treasury\|com.bankrun.simulation\|com.bankrun.metrics' src/main/java/com/bankrun/ledger && echo "LEDGER DEP" || echo "ledger has no outward deps"
grep -rn 'com.bankrun.metrics' src/main/java/com/bankrun/simulation && echo "CYCLE RISK" || echo "simulation does not use metrics"
git diff --quiet HEAD -- src/main/resources/db/migration/V1__baseline.sql src/main/resources/db/migration/V2__event_publication.sql src/main/resources/db/migration/V3__ledger_core.sql src/main/resources/db/migration/V4__withdrawal_request.sql src/main/resources/db/migration/V5__ledger_forbid_truncate.sql src/main/resources/db/migration/V6__ledger_treasury_support.sql src/main/resources/db/migration/V7__treasury.sql && echo "V1-V7 untouched"
git diff --quiet HEAD -- src/test/java/com/bankrun/ModularityTests.java && echo "ModularityTests unchanged"
git diff --stat HEAD -- src/test/java/com/bankrun/ledger src/test/java/com/bankrun/treasury | grep -v 'Tests.java.*new' || true   # existing M1/M2 test files must show no modifications
```
ADR-004 (about 1 page) covers:
- the batch API and set-based `unnest` vs JDBC batch vs COPY;
- per-entry 2-leg postings and the deferred-trigger cost;
- the D3 loop and batch-vs-sequential equivalence;
- fixed-point probabilities as a deviation from the BigDecimal rule;
- stream layout and CRN;
- a fresh bank per run, and the external-write caveat;
- events + polling SSE;
- the gate as 423, not persisted;
- the daily limit as simulation-only, and the deposit-rate lever as behaviour-only (no interest booked);
- LCR stored as `NUMERIC(24,6)`;
- PLAN §3 deviations (`sim_customer` instead of `customer`, no `panic_threshold`, extra `sim_run` columns).

No STATUS or PLAN edits, and no commit.

## Parallel groups
- Group A (parallel): M3.1 ∥ M3.4 ∥ M3.6. They touch ledger, `simulation/internal/scenario` + V9, and `simulation/internal/engine` (generator/clock) respectively, with no shared files.
- Group B (parallel, after its own dependency): M3.2 ∥ M3.3 (after M3.1), M3.5 (after M3.4), M3.7 (after M3.4 + M3.6).
- Then M3.8. Then M3.9 ∥ M3.10 ∥ M3.11. They touch different web and internal files; `SimulationProblemHandler` is written once, in M3.5. Then M3.12 → M3.13.
- Migration numbers are fixed: V8 (M3.3), V9 (M3.4), V10 (M3.11).
- The orchestrator runs every Maven acceptance check itself, serially, so parallel runs never clobber `target/`.

## Risks for this milestone
- **Deferred balance trigger cost.** It fires 3 times per entry at COMMIT. A 100k bulk bank means about 300k firings. It may dominate the 30 s budget. Mitigation:
  - `setup_ms` is measured separately;
  - never put N postings in one entry, because the trigger is O(N²);
  - if setup still breaks the budget, a later migration may add an index-only path. Never weaken the check.
- **`UPDATE … FROM unnest` with duplicate ids** silently applies once. Deltas must be aggregated per account, and the returned count and balances verified.
- **RETURNING order is not guaranteed.** That is why ids are pre-allocated from the sequence.
- **Array binding**: use `Long[]`/`String[]` + `CAST(:x AS bigint[])`. `IN (:ids)` with 20k ids hits the 32,767-parameter limit.
- **Lock order.** The batch takes one ascending statement over customers + reserve + the treasury set. Treasury only re-locks held rows and takes `bank_treasury` last. The gate and CB toggles lock only `bank_treasury`.
- **Conservative capacity drift** (rounding between combined and split waterfall plans). The D3 loop falls back to k = 1. Covered by the property test and the twin-bank test.
- **State mirror divergence.** `RunState` is updated only after commit and refreshed from `balancesAfter`. External HTTP writes on a run bank void determinism (documented).
- **Hidden nondeterminism**: HashMap iteration, `PriorityQueue` iteration, JSONB key order, locale formatting, split order. Guarded by greps, the fingerprint test and the "2 draws per customer per tick" rule.
- **Long overflow** in fixed-point math. Bounds are in D7 and D8; use `multiplyExact`, and BigDecimal for `share_ppm`.
- **Async listener ordering and readiness.** The PK makes inserts idempotent; SSE polls in order; the report checks persisted count ≥ `snapshot_count`.
- **An `Executor` bean disables Boot's `applicationTaskExecutor`.** Keep the run pool private. `@EnableAsync` is required for `@ApplicationModuleListener`.
- **Calibration may not converge** with the starting values. Tune only the listed knobs, one at a time, and record every trial number. Never widen the bands silently.
- **Performance is laptop- and Docker-noisy** (M2 saw 2× variance). The perf test is opt-in; record several runs.
- **Path `customers:generate`**: verify that the literal colon maps in `PathPatternParser` (first API test).
- **Test context caching with fake ports**: `@Primary` fakes go only in their own test classes (M2 lesson).
- **Fixtures must satisfy invariants**: an asset ratio sum ≥ 1.01 keeps equity > 0 after FLOOR (M2 lesson: verify hand-written fixtures).

### Carried over from M2 known issues
| Issue | M3 handling |
|---|---|
| Deposit into a FAILED bank | Fixed for `customers:generate` (409). `AccountService.deposit` is still open. |
| No upper bound on amounts | Bounded for generated banks (D8). The HTTP `createBank` bound is still open. |
| `bank_treasury` read per withdrawal | Amortized to once per tick in the batch. HTTP is unchanged (M5). |
| `NOT VALID` constraints | V8 adds only a fast-default column, so it is not needed. Keep the note for future ALTERs. |
| CB flat fee and LCR simplifications | Unchanged; documented in ADR-004. Insurance is now per customer because there is 1 account per customer. |
| 9-row lock set | Amortized per tick in the batch. HTTP still pays it (M5). |

## Concepts the learning notes must cover
- Discrete-event vs fixed-increment simulation: virtual clock, scheduled-event queue with a deterministic tiebreak, why customers are never sleeping threads (ADR-001).
- Diamond–Dybvig (self-fulfilling runs, the sequential-service constraint), contagion through observed outflows and network degree, and why uninsured depositors run first (SVB).
- Reproducible randomness: `SplittableRandom` seeding and split order, per-customer streams, common random numbers, and what "bit-for-bit identical" compares (and excludes).
- Fixed-point arithmetic for probabilities vs `BigDecimal` for money ratios; FLOOR at compile time; overflow bounds.
- JDBC batching (`addBatch`, `reWriteBatchedInserts`), set-based `unnest` arrays, `COPY`, the 32,767-parameter limit, sequence pre-allocation and `OVERRIDING SYSTEM VALUE`.
- Deferred constraint triggers and their cost; why each withdrawal stays a 2-leg entry.
- Batch settlement equivalence: FIFO priority, liquidity capacity sizing, ILLIQUID vs INSOLVENT inside a batch.
- Policy levers as regulators use them: redemption gates (HTTP 423), withdrawal limits, deposit insurance caps, lender of last resort, deposit-rate competition.
- Calibration against real data (SVB −25% on 9 March 2023; BIS on digital-speed runs) and its limits.
- Spring Modulith events: `@ApplicationModuleListener`, the event publication registry, after-commit async, idempotent listeners; module dependency direction and avoiding cycles.
- SSE vs WebSocket, `Last-Event-ID` resume, polling-backed streams; async run execution and ABORTED-on-restart recovery.

### Critical Files for Implementation
- D:\bank-run-simulator\backend\src\main\java\com\bankrun\ledger\internal\JdbcLedgerService.java (lock/post pattern the batch service mirrors)
- D:\bank-run-simulator\backend\src\main\java\com\bankrun\ledger\internal\DefaultWithdrawalService.java (check order, gate insertion, waterfall key namespace)
- D:\bank-run-simulator\backend\src\main\java\com\bankrun\treasury\internal\TreasuryLiquidityPort.java (raiseCash/raisableCash, lock protocol)
- D:\bank-run-simulator\backend\src\main\java\com\bankrun\treasury\internal\DefaultTreasuryService.java (createBank → createBulkBank, `sim:` key reservation)
- D:\bank-run-simulator\backend\src\main\resources\db\migration\V3__ledger_core.sql (deferred balance trigger, identity columns, unique keys the batch relies on)
