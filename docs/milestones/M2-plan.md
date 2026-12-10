# M2 — Balance sheet + Treasury : detailed plan

> Written by the planning agent (Opus, effort medium) on 2026-12-10, on branch `milestone/m2-treasury`. Binding rules: CLAUDE.md §4 (money), §5 (determinism), §6 (architecture), §7 (testing), §9 (API). Builds on the M1 code as it is in the repo (commit `878f5a9`) and on ADR-002.

## Goal
Give each bank a real balance sheet and a treasury that can keep it liquid:
- asset classes (cash, HQLA L1, HQLA L2A, loans) stored as reference data, each with an LCR haircut, a fire-sale discount, a central-bank (CB) haircut and liquidation hours;
- `POST /api/banks`, which creates a bank with an initial balance sheet (assets, customer deposits, equity) through ledger entries only, idempotently;
- a **liquidity waterfall**: cash reserve → sell HQLA L1 → sell HQLA L2A → CB facility (borrow against loans at a penalty rate, can be switched off) → fire-sale loans. Realized losses reduce equity;
- the **bank failure state machine** `OPERATING → FAILED` (terminal; reason `ILLIQUID` or `INSOLVENT`). After failure, every withdrawal gets `503 bank-failed`;
- `GET /api/banks/{id}/liquidity`: cash, HQLA after haircut, LCR and survival horizon, computed with `BigDecimal` and the written rounding policy below.

When a withdrawal finds the cash reserve too small, the waterfall runs in the same transaction as the withdrawal, so the asset sales and the payout commit or roll back together. Invariant 2 (assets = liabilities + equity) holds after any sequence of operations.

## Key design decisions (binding for all tasks)

**D1. Module interaction: a ledger-owned port (SPI) implemented by treasury.**
- `com.bankrun.ledger.LiquidityPort` is a public interface in the ledger's top-level package, and `treasury.internal.TreasuryLiquidityPort` implements it. `DefaultWithdrawalService` gets it through `ObjectProvider<LiquidityPort>`. If no bean exists, it falls back to the internal `NoLiquidityPort`, which reproduces M1 behaviour: empty lock set, never failed, `UNSUPPORTED`.
- Compile-time dependencies stay `treasury → ledger` only. The ledger never imports anything from `com.bankrun.treasury`, so there are no cycles and `ModularityTests` stays unchanged and green.
- Rejected alternatives:
  - **Treasury-owned withdrawal orchestration.** The withdrawal logic, its idempotency and the `ledger.web` controller live in the ledger. Moving them would split the money path, and M3's simulation would have to go through treasury to withdraw.
  - **Application events.** `@ApplicationModuleListener` runs async after commit, so it cannot fund a withdrawal atomically.
  - **Ledger calling the treasury API directly.** This creates a cycle.
- This is dependency inversion: the ledger states what it needs ("raise X cash for bank B inside my tx") and treasury decides how.

**D2. Lock protocol (no deadlocks, fixed ascending order kept).**
- For a bank with a treasury profile, a withdrawal locks the customer account, the CASH_RESERVE and the 7 bank-level accounts that `LiquidityPort.withdrawalLockSet(bankId)` returns (EQUITY, HQLA_L1, HQLA_L2A, LOANS, CB_BORROWING, FIRE_SALE_LOSS, CB_PENALTY_EXPENSE). All of them are locked in **one** `lockBalances` call, which is one `ORDER BY account_id FOR UPDATE` statement, before any decision is made.
- Treasury then calls `ledger.lockBalances(...)` again and `ledger.post(...)` only on accounts in that set. Re-locking a row that is already held is a no-op, so nothing new is acquired out of order.
- Global order is: `account_balance` rows ascending, then the `bank_treasury` row (UPDATE on failure). The lever change (`setCentralBankFacility`) locks only `bank_treasury`, so it cannot close a cycle.
- Banks without a treasury profile (all M1 test banks created via `AccountService.openBank`) still lock only `{customer, reserve}`.
- Cost: every withdrawal on a managed bank locks 9 rows instead of 2. Withdrawals are already serialized on the reserve hot row, so the extra cost is small. It is measured in M2.8 and revisited in M5 (sharded reserves).

**D3. Balance-sheet model and accounts.**
- Each treasury-managed bank has exactly one account of each type:

  | Account | Natural sign |
  |---|---|
  | `CASH_RESERVE`, `HQLA_L1`, `HQLA_L2A`, `LOANS` | assets, +1 |
  | `CUSTOMER_DEPOSIT` (many), `CB_BORROWING` | liabilities, −1 |
  | `EQUITY` | −1, may go negative |
  | `FIRE_SALE_LOSS`, `CB_PENALTY_EXPENSE` (new type) | +1, contra-equity expense accounts |
- **Net equity** = `EQUITY − FIRE_SALE_LOSS − CB_PENALTY_EXPENSE`, using natural balances.
- **Invariant 2**: `Σ assets = Σ liabilities + net equity`. It follows from trial balance = 0 and no projection drift (the same reasoning as M1 D4), and it is checked explicitly by `BalanceSheet.balanced()`.
- New `EntryKind`s: `ASSET_PURCHASE`, `ASSET_SALE`, `CB_LOAN`, `FIRE_SALE`. New `RejectReason`: `BANK_FAILED`.

**D4. `asset_class` reference data (V7 seed, treasury-owned, read-only).**

| code | account_type | haircut (LCR) | fire_sale_discount | cb_haircut | liquidation_hours | waterfall_rank |
|---|---|---|---|---|---|---|
| `CASH` | CASH_RESERVE | `0.000000` | `0.000000` | NULL | 0 | 1 |
| `HQLA_L1` | HQLA_L1 | `0.000000` | `0.000000` | NULL | 2 | 2 |
| `HQLA_L2A` | HQLA_L2A | `0.150000` | `0.050000` | NULL | 24 | 3 |
| `LOANS` | LOANS | `1.000000` (not HQLA) | `0.300000` | `0.250000` | 72 | 5 |

- Rank 4 is the CB facility, which is not an asset class.
- `haircut` is the Basel LCR haircut.
- `fire_sale_discount` is the price discount when the bank sells now: proceeds = book × (1 − discount).
- `cb_haircut` applies only to LOANS, the only CB collateral left once the waterfall reaches step 4, because HQLA has been sold by then.
- `liquidation_hours` is used only by the survival-horizon ladder in M2. The waterfall itself is instantaneous in M2, and M3's virtual clock may enforce timing.
- `AssetClassCatalog` loads the 4 rows once and keeps them immutable in memory.

**D5. Waterfall algorithm (pure `WaterfallPlanner`, executed by `TreasuryLiquidityPort`).**
- Input: `need` = amount − cash (> 0), the locked balances, the rates, `cbEnabled` and `cbPenaltyRate`. Let `r` = the remaining need.
- **Sale step** (L1, L2A, loans), with `k = 1 − discount` and `avail` = sellable book:
  - `b = min(avail, ceil(r / k))`, `p = floor(b × k)`, `loss = b − p`, and `r -= p`. Skip the step when `b = 0`.
  - When `b` is not capped, `floor(b·k) ≥ r` holds because `r` is an integer.
  - Legs: `CASH +p` (omitted if `p = 0`), `FIRE_SALE_LOSS +loss` (omitted if 0), `asset −b`.
  - Kind is `ASSET_SALE` for L1/L2A and `FIRE_SALE` for loans.
- **CB step** (only if `cbEnabled` and `r > 0`):
  - Gross capacity `G = max(0, floor(LOANS × (1 − cb_haircut)) − CB_out)`.
  - `fee(x) = ceil(x × penalty)`.
  - If `r + fee(r) ≤ G`, then `x = r`; otherwise `x = floor(G / (1 + penalty))`. This guarantees `x + fee(x) ≤ G`, because `G − x` is an integer ≥ `x·penalty`.
  - Legs: `CASH +x`, `CB_PENALTY_EXPENSE +fee` (omitted if 0), `CB_BORROWING −(x+fee)`. Kind `CB_LOAN`. Then `r -= x` and `CB_out += x + fee`.
- **Fire sale of loans**: only unencumbered loans can be sold, `avail = max(0, LOANS − ceil(CB_out / (1 − cb_haircut)))`, where `CB_out` includes any draw from this plan.
- **Outcome**:
  - If `r > 0` at the end, the plan does not cover the need. Nothing is posted, the bank fails as `ILLIQUID`, and the withdrawal is persisted `REJECTED(BANK_FAILED)`.
  - If it covers, all planned entries are posted and then the withdrawal.
- Waterfall journal keys are `"waterfall:" + key + {":l1" | ":l2a" | ":cb" | ":fire"}` (the withdrawal itself stays `"withdrawal:" + key`). `waterfall:` is not an API prefix, so no client key can produce it; the step suffix holds no further colon, so distinct (key, step) pairs never collide. At most 270 characters, within the 300 limit.
- Each planned entry's legs sum to 0 by construction, and the planner never emits a zero leg.

**D6. Central bank facility.**
- Per bank, stored in `bank_treasury`:
  - `cb_facility_enabled`: the on/off lever. Default `true`. It can be changed through `TreasuryService.setCentralBankFacility` and is used by M3 scenarios.
  - `cb_penalty_rate NUMERIC(9,6)`: default `"0.010000"`.
- The penalty is a **flat fee per drawdown**, booked upfront as `CB_PENALTY_EXPENSE`, and the bank owes `x + fee`. This stands in for penalty interest over the stress horizon without using any clock. M3 may replace it with accrual on the virtual clock.
- Collateral is LOANS at `cb_haircut 0.250000`.
- The facility is assumed to have a term longer than 30 days, so it adds 0 to the 30-day LCR outflows.
- This is Bagehot's rule: lend freely, against good collateral, at a penalty rate.

**D7. Failure state machine.**
- `BankStatus { OPERATING, FAILED }` and `FailureReason { ILLIQUID, INSOLVENT }`.
- **ILLIQUID**: the waterfall plan cannot cover the need. Nothing is sold, the status becomes FAILED, and the withdrawal is persisted as `REJECTED(BANK_FAILED)`. The tx commits.
- **INSOLVENT**: the plan covers the need, but net equity ≤ 0 after posting it. The sales and **this** withdrawal settle (the bank pays the request that broke it, and then it is closed), and the status becomes FAILED in the same tx.
- `FAILED` is terminal. This is enforced by:
  - pure `BankLifecycle.transition`, which throws on `FAILED`;
  - the conditional SQL `UPDATE … WHERE status = 'OPERATING'`, which must update exactly 1 row;
  - a DB trigger that forbids any change once `OLD.status = 'FAILED'`, and forbids `DELETE`.
- Withdrawal check order after the locks:
  1. raced-key re-check;
  2. `port.isFailed`: if failed, persist `REJECTED(BANK_FAILED)` and answer 503;
  3. customer funds: if insufficient, persist `REJECTED(INSUFFICIENT_FUNDS)` and answer 409;
  4. reserve check: if short, call `raiseCash`;
  5. post the withdrawal.
- A replay of a `BANK_FAILED` key returns the same 503 body.
- `BankFailed` (treasury API event) is published inside the tx.
- Equity changes only inside the waterfall, so solvency is checked only there.

**D8. LCR (simplified Basel III), `LiquidityCalculator`.**
- `level1 = cash + floor(HQLA_L1 × (1 − 0.000000))`
- `l2a = min(floor(HQLA_L2A × (1 − 0.150000)), floor(level1 × 2 / 3))`. This is the Basel cap "L2 ≤ 40% of HQLA", which is equivalent to L2 ≤ ⅔ · L1.
- `HQLA = level1 + l2a`. Loans count 0.
- **Net cash outflows over 30 days** = stressed outflows − min(inflows, 75% outflows).
  - In this model inflows = 0 (no contractual loan repayments are modelled), so net outflows = outflows.
  - `outflows = ceil(insured × "0.050000") + ceil(uninsured × "0.250000") + 0 × CB_BORROWING`.
  - Run-off rates are constants in `TreasuryParameters`. Insured uses 5%, the Basel stable retail rate. Uninsured uses 25%, a simplification between Basel less-stable retail (10%) and non-financial corporate (40%).
  - Insured/uninsured is split **per customer deposit account** against the bank's `deposit_insurance_cap_minor` (default `25_000_000` minor units): `insured_i = min(balance_i, cap)`. M3 may aggregate per customer.
- `LCR = HQLA / netOutflows`, `divide(…, 6, RoundingMode.FLOOR)`.
  - If `netOutflows = 0`, LCR is `null` (undefined, no outflows) and `lcrCompliant = true`.
  - Otherwise `lcrCompliant = LCR ≥ 1.000000`.

**D9. Survival horizon (unit: whole hours, 0..720).**
- Stressed outflow per hour: `o = ceilDiv(netOutflows30, 720)`. The 30-day LCR stress is spread evenly over 720 hours.
- Liquidity ladder, with each step becoming available at its hour:
  - h0: cash;
  - h0: CB net capacity `floor(G / (1 + penalty))`, if enabled;
  - h2: L1 proceeds `floor(L1 × (1 − 0))`;
  - h24: L2A proceeds `floor(L2A × 0.95)`;
  - h72: fire-sale proceeds of unencumbered loans `floor(U × 0.70)`, where `U = max(0, LOANS − ceil((CB_out + G) / 0.75))`, assuming the CB capacity has been fully drawn.
- `available(h)` = the sum of steps with hour ≤ h.
- `H = min(720, min{h ≥ 1 : o·h > available(h)} − 1)`.
  - Implementation: walk the segments `[s_k, s_{k+1})` and compute `f = floor(A_k / o) + 1`. The first segment with `f < s_{k+1}` gives `H = f − 1`.
  - `survivalHorizonCapped = true` when the 720 cap applies or `o = 0`.
  - A FAILED bank has `H = 0`.
- Pure function of balances and rates; no clock.

**D10. Rounding policy (conservative for the bank). Written in `RoundingPolicy` Javadoc and ADR-003.**
- Money is always a `long` of minor units. `BigDecimal` is used only for rates and intermediate products:
  - built with `new BigDecimal("…")` or `BigDecimal.valueOf(long)` (exact);
  - **never** `new BigDecimal(double)` or `valueOf(double)`;
  - every `divide` and `setScale` has an explicit scale and `RoundingMode`;
  - conversion to minor units is `setScale(0, mode).longValueExact()`.
- **FLOOR** for anything the bank *gets or counts as liquid*: haircut-adjusted HQLA, the L2 cap, sale proceeds, CB capacity and net draw, ladder steps, survival hours.
- **CEILING** for anything the bank *owes, loses, needs or must give up*: book value sold to raise `r`, CB penalty fee, encumbered collateral, stressed outflows, hourly outflow.
- **Ratios** (LCR): scale 6, FLOOR, so compliance is never overstated. For example `0.9999995` reports as `0.999999`.
- **Losses** are derived exactly (`loss = b − p`), so entries balance without extra rounding.
- All quantities are ≥ 0, so FLOOR = DOWN. The code uses the names FLOOR and CEILING explicitly.
- Rates from the DB are read as `NUMERIC(9,6)` → `getBigDecimal` (scale 6). The API accepts `cbPenaltyRate` as a **JSON string** matching `^0(\.\d{1,6})?$`, converted with `setScale(6, UNNECESSARY)`.

**D11. Bank creation (`TreasuryService.createBank`), idempotent.**
- Equity is derived: `equity = cash + L1 + L2A + loans − Σdeposits` (`Math.addExact`/`subtractExact`), and it must be > 0, otherwise 422 `invalid-balance-sheet`.
- Steps in one tx (`TransactionTemplate`, same shape as M1 D7):
  1. `accountService.openBank(name, equity, key)`: creates the bank, CASH_RESERVE and EQUITY, and posts CAPITAL with key `"capital:"+key`.
  2. `openBankAccount` × 6.
  3. For each deposit `i`: `openCustomerDepositAccount` + a direct `DEPOSIT` ledger entry keyed `"seed:"+createKey+":"+i`.
  4. One `ASSET_PURCHASE` entry, key `"bank-"+bankId+":asset-purchase"`: Dr L1/L2A/LOANS for each non-zero amount, Cr CASH for their sum. Skip it if the sum is 0. This leaves exactly `cashMinor` in the reserve.
  5. Insert the `bank_treasury` row (`idempotency_key UNIQUE`, `request_sha256`, account ids, `seed_deposit_account_ids BIGINT[]`, `initial_equity_minor`).
- Fast path and replay:
  - On the fast path `findByKey`: the same SHA-256 returns the replay (`replayed=true`, HTTP 200); a different hash throws `IdempotencyKeyReusedException` (422).
  - A race throws `DuplicateKeyException`/`DuplicateIdempotencyKeyException`. The loser reads the winner's row in a fresh tx and replays it.
- The fingerprint is SHA-256 hex of a canonical string: `name|currency|cash|l1|l2a|loans|cap|cbEnabled|penalty(plain, scale 6)|d1,d2,…`.
- The create response contains only immutable data, so replay bodies are byte-identical.
- At most 1000 deposits per request. The seeding locks are uncontended because no one can see the bank before commit.

**D12. Backward compatibility.** Banks without a `bank_treasury` row get M1 behaviour unchanged: a reserve shortfall throws `InsufficientLiquidityException` (503 `insufficient-liquidity`, nothing persisted). All M1 tests stay green without edits.

**D13. Determinism.** The economic logic is pure and has no clock. `failed_at` and `occurred_at` are DB audit timestamps and are never inputs to any calculation. M3 adds `sim_time` columns via migration.

## Package layout
```
com.bankrun.ledger                 (+ LiquidityPort, LiquidityResult, BalanceSheet, DepositExposure;
                                    AccountType += CB_PENALTY_EXPENSE; EntryKind += ASSET_PURCHASE, ASSET_SALE,
                                    CB_LOAN, FIRE_SALE; RejectReason += BANK_FAILED)
com.bankrun.ledger.internal        (+ NoLiquidityPort; DefaultWithdrawalService changed)
com.bankrun.treasury               (API) TreasuryService, CreateBankCommand, CreatedBank, BankAccountIds,
                                   LiquidityReport, BankStatus, FailureReason, BankFailed,
                                   TreasuryException, BankNotFoundException, InvalidBalanceSheetException
com.bankrun.treasury.internal      DefaultTreasuryService, TreasuryLiquidityPort, CreateBankFingerprint,
                                   AssetClass, AssetClassCatalog, RoundingPolicy, TreasuryParameters,
                                   WaterfallPlanner, WaterfallInput, WaterfallPlan, PlannedEntry,
                                   LiquidityCalculator, LiquidityInput, LiquidityFigures, BankLifecycle
com.bankrun.treasury.internal.persistence  AssetClassRepository, BankTreasuryRepository, BankTreasuryRow
com.bankrun.treasury.web           BankController, CreateBankRequestBody, CreatedBankResponseBody,
                                   LiquidityResponseBody, TreasuryProblemHandler
                                   (@RestControllerAdvice(basePackageClasses = BankController.class), highest precedence)
```

## Public API signatures
```java
// ---- ledger additions
public enum AccountType { …, CB_PENALTY_EXPENSE(1, false); }
public enum EntryKind { CAPITAL, DEPOSIT, WITHDRAWAL, ASSET_PURCHASE, ASSET_SALE, CB_LOAN, FIRE_SALE }
public enum RejectReason { INSUFFICIENT_FUNDS, BANK_FAILED }

public record BalanceSheet(long bankId, Currency currency, Map<AccountType, Money> totals) {
  public Money total(AccountType t);   // zero if absent
  public Money assets();               // CASH_RESERVE + HQLA_L1 + HQLA_L2A + LOANS
  public Money liabilities();          // CUSTOMER_DEPOSIT + CB_BORROWING
  public Money equity();               // EQUITY - FIRE_SALE_LOSS - CB_PENALTY_EXPENSE (may be negative)
  public boolean balanced();           // assets == liabilities + equity (invariant 2)
}
public record DepositExposure(long bankId, Money cap, Money total, Money insured, Money uninsured, long accounts) {}

public interface LedgerService { …
  /** readOnly; joins caller tx. SUM of natural balances per account type for the bank. */
  BalanceSheet balanceSheet(long bankId);
  /** readOnly. Per CUSTOMER_DEPOSIT account: insured = LEAST(balance, cap), uninsured = GREATEST(balance - cap, 0). */
  DepositExposure depositExposure(long bankId, Money insuranceCap);
}
public interface AccountService { …
  /** REQUIRED tx. Bank-level account (HQLA_L1, HQLA_L2A, LOANS, CB_BORROWING, FIRE_SALE_LOSS, CB_PENALTY_EXPENSE)
   *  with zero balance row; other types -> InvalidEntryException; duplicate -> DB singleton index. */
  long openBankAccount(long bankId, AccountType type);
}

/** Implemented by treasury. All methods run inside the withdrawal transaction. */
public interface LiquidityPort {
  /** No locks held yet. Extra bank-level account ids to lock with customer+reserve; empty = unmanaged bank. */
  Set<Long> withdrawalLockSet(long bankId);
  /** Locks held. true if the bank is FAILED. */
  boolean isFailed(long bankId);
  /** MANDATORY tx, locks held. Raise >= shortfall into CASH_RESERVE via ledger entries keyed journalKeyPrefix+suffix;
   *  may mark the bank FAILED (ILLIQUID -> BANK_FAILED, nothing posted; INSOLVENT -> RAISED). */
  LiquidityResult raiseCash(long bankId, Money shortfall, String journalKeyPrefix, String createdBy);
}
public enum LiquidityResult { RAISED, BANK_FAILED, UNSUPPORTED }

// ---- treasury API
public interface TreasuryService {
  CreatedBank createBank(CreateBankCommand command);        // idempotent
  LiquidityReport liquidity(long bankId);                   // BankNotFoundException; REPEATABLE_READ readOnly snapshot
  void setCentralBankFacility(long bankId, boolean enabled);
  BankStatus status(long bankId);
}
public record CreateBankCommand(String name, Currency currency, long cashMinor, long hqlaL1Minor, long hqlaL2aMinor,
    long loansMinor, List<Long> depositsMinor, long depositInsuranceCapMinor, boolean centralBankFacilityEnabled,
    BigDecimal cbPenaltyRate, String idempotencyKey) {}
public record BankAccountIds(long cashReserve, long equity, long hqlaL1, long hqlaL2a, long loans,
    long cbBorrowing, long fireSaleLoss, long cbPenaltyExpense) {}
public record CreatedBank(long bankId, String name, String currency, long initialEquityMinor,
    BankAccountIds accounts, List<Long> depositAccountIds, boolean replayed) {}
public record LiquidityReport(long bankId, String currency, BankStatus status, FailureReason failureReason,
    Instant failedAt, long cashMinor, long hqlaL1Minor, long hqlaL2aMinor, long loansMinor, long totalAssetsMinor,
    long customerDepositsMinor, long insuredDepositsMinor, long uninsuredDepositsMinor, long cbBorrowingMinor,
    long realizedLossesMinor, long equityMinor, long hqlaAfterHaircutMinor, long netOutflows30dMinor,
    BigDecimal lcr /* scale 6, nullable */, boolean lcrCompliant, int survivalHorizonHours,
    boolean survivalHorizonCapped, boolean centralBankFacilityEnabled, BigDecimal cbPenaltyRate,
    long depositInsuranceCapMinor, boolean balanceSheetBalanced) {}
public enum BankStatus { OPERATING, FAILED }
public enum FailureReason { ILLIQUID, INSOLVENT }
public record BankFailed(long bankId, String reason, String triggeredByKey, Instant failedAt) {}
```
Pure internals:
- `WaterfallPlanner.plan(WaterfallInput) → WaterfallPlan(List<PlannedEntry> entries, long raisedMinor, long remainingMinor, long realizedLossMinor, long cbOutstandingAfterMinor)` with `covers() == remainingMinor == 0`.
- `PlannedEntry(EntryKind kind, String keySuffix, List<Leg> legs)`, where `Leg(AccountType account, long amountMinor)` is signed (debit > 0).
- `LiquidityCalculator.compute(LiquidityInput) → LiquidityFigures`.
- `BankLifecycle.assess(boolean covers, long netEquityAfter) → Optional<FailureReason>` and `BankLifecycle.transition(BankStatus, FailureReason) → BankStatus`.
- `RoundingPolicy.floorMinor(BigDecimal)`, `ceilMinor(BigDecimal)`, `ratio(long num, long den)`.

## HTTP contract
**`POST /api/banks`**
- Headers: `Idempotency-Key` (required). Body:
```json
{"name":"Demo Bank","currency":"EGP",
 "assets":{"cashMinor":1000,"hqlaL1Minor":2000,"hqlaL2aMinor":4000,"loansMinor":10000},
 "deposits":[{"balanceMinor":500},{"balanceMinor":4500},{"balanceMinor":10000}],
 "depositInsuranceCapMinor":1000,"centralBankFacilityEnabled":true,"cbPenaltyRate":"0.010000"}
```
- Optional fields and defaults: cap `25000000`, CB `true`, rate `"0.010000"`.
- Response 201 (replay 200 + `Idempotent-Replayed: true`, identical bytes):
```json
{"bankId":1,"name":"Demo Bank","currency":"EGP","initialEquityMinor":2000,
 "accounts":{"cashReserve":1,"equity":2,"hqlaL1":3,"hqlaL2a":4,"loans":5,"cbBorrowing":6,"fireSaleLoss":7,"cbPenaltyExpense":8},
 "depositAccountIds":[9,10,11]}
```

**`GET /api/banks/{id}/liquidity`** → 200, all `LiquidityReport` fields. Money fields are JSON integers in minor units. `lcr` and `cbPenaltyRate` are JSON **strings** (`"1.538461"`) or `null`, so the frontend never parses a float.

| Condition | HTTP | ProblemDetail `type` | Persisted? |
|---|---|---|---|
| Bank created / replay | 201 / 200 | — | yes / no |
| Missing / invalid `Idempotency-Key` | 400 | default / `urn:bankrun:problem:invalid-idempotency-key` | no |
| Bad body (negative amount, bad currency, rate not matching regex, >1000 deposits, deposit ≤ 0, float for integer) | 400 | default / `invalid-request` | no |
| Equity ≤ 0 or sum overflow | 422 | `urn:bankrun:problem:invalid-balance-sheet` | no |
| Same key, different payload | 422 | `urn:bankrun:problem:idempotency-key-reused` | no |
| Unknown or unmanaged bank on GET | 404 | `urn:bankrun:problem:bank-not-found` | — |
| Lock timeout | 503 + `Retry-After: 1` | `urn:bankrun:problem:ledger-busy` | no |

**`POST /api/accounts/{id}/withdrawals`** (M2 changes only):

| Condition | HTTP | type | Persisted? |
|---|---|---|---|
| Bank FAILED (before the request or failed ILLIQUID by it) | **503**, no `Retry-After` (terminal) | `urn:bankrun:problem:bank-failed` (ext: `withdrawalId`, `accountId`, `withdrawalStatus`, `rejectReason=BANK_FAILED`, `requestedAt`) | yes, REJECTED(BANK_FAILED); replay → same 503 + `Idempotent-Replayed` |
| Shortfall covered by the waterfall | 201 | — | yes, plus sale entries |
| Waterfall covers but makes the bank insolvent | 201, and the bank becomes FAILED | — | yes |
| Shortfall on an unmanaged bank | 503 | `insufficient-liquidity` (M1, unchanged) | no |

## Migrations
**`V6__ledger_treasury_support.sql`** (ledger-owned, M2.1):
- Verify the auto-generated constraint names first with `SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid IN ('account'::regclass,'journal_entry'::regclass,'withdrawal_request'::regclass) AND contype='c'`. The expected names are `account_type_check` and `journal_entry_kind_check`.
- `ALTER TABLE account DROP CONSTRAINT account_type_check, ADD CONSTRAINT ck_account_type CHECK (type IN (…8 existing…, 'CB_PENALTY_EXPENSE'))`.
- `ALTER TABLE journal_entry DROP CONSTRAINT journal_entry_kind_check, ADD CONSTRAINT ck_journal_entry_kind CHECK (kind IN ('CAPITAL','DEPOSIT','WITHDRAWAL','ASSET_PURCHASE','ASSET_SALE','CB_LOAN','FIRE_SALE'))`. DDL does not fire the append-only row triggers.
- `CREATE UNIQUE INDEX ux_account_bank_singleton_treasury ON account (bank_id, type) WHERE type IN ('HQLA_L1','HQLA_L2A','LOANS','CB_BORROWING','FIRE_SALE_LOSS','CB_PENALTY_EXPENSE')`.
- `ALTER TABLE withdrawal_request ADD CONSTRAINT ck_withdrawal_request_reject_reason CHECK (reject_reason IS NULL OR reject_reason IN ('INSUFFICIENT_FUNDS','BANK_FAILED'))`.

**`V7__treasury.sql`** (treasury-owned, M2.2):

`asset_class` columns:
- `code TEXT PRIMARY KEY CHECK (code IN ('CASH','HQLA_L1','HQLA_L2A','LOANS'))`
- `account_type TEXT NOT NULL UNIQUE`
- `haircut NUMERIC(9,6) NOT NULL CHECK (haircut BETWEEN 0 AND 1)`
- `fire_sale_discount NUMERIC(9,6) NOT NULL CHECK (fire_sale_discount >= 0 AND fire_sale_discount < 1)`
- `cb_haircut NUMERIC(9,6) NULL CHECK (cb_haircut IS NULL OR (cb_haircut >= 0 AND cb_haircut < 1))`
- `liquidation_hours INT NOT NULL CHECK (liquidation_hours >= 0)`
- `waterfall_rank SMALLINT NOT NULL UNIQUE`
- Seeded with the D4 rows as string literals, e.g. `'0.150000'`.

`bank_treasury` columns:
- `bank_id BIGINT PRIMARY KEY REFERENCES bank(id)`, `currency CHAR(3) NOT NULL`
- `idempotency_key TEXT NOT NULL CHECK (char_length BETWEEN 1 AND 255)` with `CONSTRAINT ux_bank_treasury_idempotency_key UNIQUE`
- `request_sha256 CHAR(64) NOT NULL`
- `status TEXT NOT NULL DEFAULT 'OPERATING' CHECK (status IN ('OPERATING','FAILED'))`
- `failure_reason TEXT NULL CHECK (failure_reason IN ('ILLIQUID','INSOLVENT'))`
- `failed_at TIMESTAMPTZ NULL`, `failed_by_key TEXT NULL`
- `CONSTRAINT ck_bank_treasury_status CHECK ((status='OPERATING' AND failure_reason IS NULL AND failed_at IS NULL) OR (status='FAILED' AND failure_reason IS NOT NULL AND failed_at IS NOT NULL))`
- `cb_facility_enabled BOOLEAN NOT NULL`
- `cb_penalty_rate NUMERIC(9,6) NOT NULL CHECK (cb_penalty_rate >= 0 AND cb_penalty_rate < 1)`
- `deposit_insurance_cap_minor BIGINT NOT NULL CHECK (deposit_insurance_cap_minor >= 0)`
- `initial_equity_minor BIGINT NOT NULL CHECK (initial_equity_minor > 0)`
- `cash_account_id`, `equity_account_id`, `hqla_l1_account_id`, `hqla_l2a_account_id`, `loans_account_id`, `cb_borrowing_account_id`, `fire_sale_loss_account_id`, `cb_penalty_account_id`: each `BIGINT NOT NULL REFERENCES account(id)`
- `seed_deposit_account_ids BIGINT[] NOT NULL`
- `created_at TIMESTAMPTZ NOT NULL DEFAULT now()`

Trigger `bank_treasury_guard()` `BEFORE UPDATE OR DELETE`:
- `DELETE` raises `55000`.
- An UPDATE where `OLD.status='FAILED'` and status, failure_reason, failed_at or failed_by_key changes raises `55000`.
- An UPDATE that changes `idempotency_key`, `request_sha256`, any `*_account_id`, `seed_deposit_account_ids` or `initial_equity_minor` raises `55000`.

## Hand-computed test vectors (binding; tests assert these exact numbers)
**Scenario A (CB on, ends ILLIQUID)**
- Setup: cash 1000, L1 2000, L2A 4000, loans 10000. Deposits [500, 4500, 10000] = 15000. Equity 2000, cap 1000, penalty 0.010000.
- **W1**: withdraw 9000 from deposit #3. Shortfall 8000.
  - L1: b = 2000, p = 2000 → `ASSET_SALE :l1 [CASH +2000, HQLA_L1 −2000]`, r = 6000.
  - L2A: b = min(4000, ceil(6000/0.95) = 6316) = 4000, p = 3800, loss 200 → `[CASH +3800, FIRE_SALE_LOSS +200, HQLA_L2A −4000]`, r = 2200.
  - CB: G = 7500, fee = ceil(22.00) = 22 → `CB_LOAN :cb [CASH +2200, CB_PENALTY_EXPENSE +22, CB_BORROWING −2222]`.
  - Then `WITHDRAWAL [CUST +9000, CASH −9000]`.
  - After: cash 0, L1 0, L2A 0, loans 10000, deposits 6000, CB 2222, net equity 1778. Check: 10000 = 6000 + 2222 + 1778.
- **W2**: 4500 from #2. CB: G = 7500 − 2222 = 5278, fee 45 → borrow 4500.
  - After: CB 6767, CB_PENALTY 67, net equity 1733, deposits 1500. Check: 10000 = 1500 + 6767 + 1733.
- **W3**: 1000 from #3. CB: G = 733, and 1000 + 10 > 733, so x = floor(733/1.01) = 725, fee = ceil(7.25) = 8, and 733 ≤ 733 holds. r = 275.
  - Fire: U = 10000 − ceil(7500/0.75) = 0, so the plan does not cover.
  - Result: **ILLIQUID**, nothing posted, `REJECTED(BANK_FAILED)`, 503. Balances are unchanged from after W2.
- **W4**: 100 from #1 → 503 `bank-failed`, no entries.

**Scenario B (CB off, ends INSOLVENT)**
- Setup: same assets. Deposits [9000, 7500] = 16500. Equity 500.
- **W1**: 9000 from #1.
  - L1 2000; L2A p 3800, loss 200; r = 2200.
  - Fire: b = ceil(2200/0.7) = 3143, p = floor(2200.1) = 2200, loss 943 → `FIRE_SALE :fire [CASH +2200, FIRE_SALE_LOSS +943, LOANS −3143]`.
  - Net equity = 500 − 200 − 943 = **−643** → the withdrawal is **SETTLED (201)** and the bank becomes **FAILED/INSOLVENT**.
  - After: cash 0, loans 6857, deposits 7500. Check: 6857 = 7500 − 643.
- **W2**: 100 from #2 → 503.

**Scenario E (L1 only)**
- Setup: cash 1000, L1 2000, L2A 0, loans 0. Deposits [2500]. Equity 500.
- Withdraw 1500 → `ASSET_SALE :l1 [CASH +500, HQLA_L1 −500]`.
- After: cash 0, L1 1500, deposits 1000. Check: 1500 = 1000 + 500.

**Planner edge cases**
- need 1, U = 1, d = 0.3: b = 1, p = 0 → `[FIRE_SALE_LOSS +1, LOANS −1]` with the CASH leg omitted; does not cover.
- need 1, U = 10: b = 2, p = 1, loss 1.
- CB with G = 101 and r = 500: x = 100, fee = 1.

**LCR / survival**
- **Ex1** (Scenario A at creation): insured 2500, uninsured 12500.
  - level1 = 3000, l2a = min(3400, 2000) = 2000, HQLA = 5000.
  - Outflows = 125 + 3125 = 3250. LCR = **"1.538461"**, compliant.
  - o = 5. Ladder: h0 = 1000 + 7425 (fee 75), h2 +2000, h24 +3800, h72 +0. Survival = **720, capped**.
- **Ex2**: cash 100, L1 0, L2A 1000, loans 20000, uninsured 20000 (cap 0), CB off.
  - HQLA = 100 + min(850, 66) = 166. Outflows 5000. LCR = **"0.033200"**, not compliant.
  - o = 7, so the bank fails at h = 15 → survival **14 h**, not capped.
- **Ex3**: Ex2 with CB on, penalty 0.010000. CB net capacity = floor(15000/1.01) = 14851 at h0 → survival **720, capped**. This vector shows the effect of the lever.
- **Ex4**: cash 100, L1 1000, uninsured 7200.
  - Outflows 1800, o = 3. HQLA 1100. LCR = **"0.611111"**.
  - Segment [0,2) has f = 34 ≥ 2. Segment [2,∞) has A = 1100, f = 367 → survival **366 h**.

## Definition of Done
- [ ] V6 and V7 apply on fresh `postgres:17-alpine`. `LedgerSchemaV6Tests` and `TreasurySchemaTests` prove:
  - new kinds/types accepted and unknown ones rejected;
  - treasury singleton index;
  - reject_reason CHECK;
  - asset_class seed values exact;
  - FAILED is terminal (UPDATE back to OPERATING fails with 55000) and DELETE fails;
  - immutable columns are protected.
- [ ] `POST /api/banks` creates the balance sheet only through ledger entries (CAPITAL, DEPOSIT × n, ASSET_PURCHASE). Replay gives 200 with identical bytes, key reuse gives 422, equity ≤ 0 gives 422, and a same-key race produces one bank.
- [ ] Every waterfall step has a unit test with the hand-computed numbers above (`WaterfallPlannerTests`), and Scenarios A, B, E pass end to end on Postgres (`WaterfallExecutionTests`).
- [ ] LCR and survival match Ex1–Ex4 exactly (`LiquidityCalculatorTests`). `RoundingPolicyTests` prove FLOOR/CEILING per D10.
- [ ] **Invariant 2**:
  - jqwik `BalanceSheetPropertiesTests` on the pure model: random balance sheets × random withdrawal sequences, each planned entry sums to 0, no negative asset, `assets == liabilities + equity` after every step;
  - DB `BalanceSheetInvariantsTests` (seeds 1..10 × 150 ops including failure): `balanceSheet().balanced()` and `reconcile().clean()` after every op, matching a `long` model.
- [ ] Failure state machine: `BankLifecycleTests` plus DB tests. The ILLIQUID path posts nothing. The INSOLVENT path settles the triggering withdrawal. Every later withdrawal gets 503 `bank-failed`, and replay is identical. Exactly one `BankFailed` event is published.
- [ ] `GET /api/banks/{id}/liquidity` returns the Ex1 numbers for the Scenario A bank, and Scenario A's state after W3 (FAILED, survival 0). Unknown or unmanaged bank gives 404.
- [ ] `WaterfallConcurrencyTests`: 300 concurrent withdrawals on a managed bank whose waterfall triggers mid-run end with:
  - no deadlock or 503 ledger-busy;
  - no negative balance;
  - invariant 2 holding and reconcile clean;
  - `settled + rejected == 300`;
  - final deposits = initial − Σ settled.
- [ ] All M1 tests are green **without modification**, and `ModularityTests` is unchanged and green. `grep -rn "com.bankrun.treasury" backend/src/main/java/com/bankrun/ledger` is empty.
- [ ] No `double`/`float`, `new BigDecimal(<double>)` or `BigDecimal.valueOf(<double>)` in `src/main`. Every `.divide(` and `.setScale(` has a `RoundingMode`.
- [ ] ADR-003 is written. `./mvnw -B -ntp verify` is green. The ledger-guard review has no open critical/major findings.

## Tasks
ENV = the Git Bash snippet from CLAUDE.md §3. Commands run from `backend/`. Every check needs Docker except M2.3 and M2.4, which are pure. Paths are under `backend/src/main/java/com/bankrun/` (main), `backend/src/test/java/com/bankrun/` (test) and `backend/src/main/resources/db/migration/` (mig).

| ID | Task | Diff | Files (may touch) | Acceptance check | Depends on |
|----|------|------|-------------------|------------------|------------|
| M2.1 | Ledger support: V6, new enum values, `BalanceSheet`/`DepositExposure` read API, `openBankAccount` | S+ | mig `V6__ledger_treasury_support.sql`; main `ledger/{AccountType,EntryKind,RejectReason,BalanceSheet,DepositExposure,LedgerService,AccountService}.java`, `ledger/internal/{JdbcLedgerService,JdbcAccountService}.java`, `ledger/internal/persistence/BalanceRepository.java`; test `ledger/{BalanceSheetQueryTests,LedgerSchemaV6Tests}.java` | `./mvnw -B -ntp -Dtest='BalanceSheetQueryTests,LedgerSchemaV6Tests,LedgerSchemaTests,LedgerServiceTests,ModularityTests' test` | — |
| M2.2 | Treasury schema + asset model + seed data + rounding policy + status enums | S | mig `V7__treasury.sql`; main `treasury/{BankStatus,FailureReason}.java`, `treasury/internal/{AssetClass,AssetClassCatalog,RoundingPolicy,TreasuryParameters}.java`, `treasury/internal/persistence/{AssetClassRepository,BankTreasuryRepository,BankTreasuryRow}.java`; test `treasury/TreasurySchemaTests.java`, `treasury/internal/RoundingPolicyTests.java` | `./mvnw -B -ntp -Dtest='TreasurySchemaTests,RoundingPolicyTests,ModularityTests' test` | — |
| M2.3 | Pure waterfall planner + bank lifecycle + invariant-2 property tests | S+ | main `treasury/internal/{WaterfallPlanner,WaterfallInput,WaterfallPlan,PlannedEntry,BankLifecycle}.java`; test `treasury/internal/{WaterfallPlannerTests,WaterfallPlannerPropertiesTests,BalanceSheetPropertiesTests,BankLifecycleTests}.java` | `./mvnw -B -ntp -Dtest='WaterfallPlannerTests,WaterfallPlannerPropertiesTests,BalanceSheetPropertiesTests,BankLifecycleTests' test` | M2.1, M2.2 |
| M2.4 | Pure LCR + survival-horizon calculator | S+ | main `treasury/internal/{LiquidityCalculator,LiquidityInput,LiquidityFigures}.java`; test `treasury/internal/{LiquidityCalculatorTests,LiquidityCalculatorPropertiesTests}.java` | `./mvnw -B -ntp -Dtest='LiquidityCalculatorTests,LiquidityCalculatorPropertiesTests,RoundingPolicyTests' test` | M2.3 |
| M2.5 | Ledger withdrawal path uses `LiquidityPort` (SPI, fallback, failed-bank 503) | S+ | main `ledger/{LiquidityPort,LiquidityResult,WithdrawalService}.java`, `ledger/internal/{DefaultWithdrawalService,NoLiquidityPort}.java`, `ledger/web/WithdrawalController.java`; test `ledger/{WithdrawalLiquidityPortTests,WithdrawalBankFailedApiTests}.java` | `./mvnw -B -ntp -Dtest='WithdrawalLiquidityPortTests,WithdrawalBankFailedApiTests,WithdrawalServiceTests,WithdrawalApiTests,WithdrawalConcurrencyTests,IdempotencyRaceTests,ModularityTests' test` | M2.1 |
| M2.6 | Treasury service: API types, `createBank`, `liquidity`, lever, `TreasuryLiquidityPort` (executor + failure) | S+ | main `treasury/{TreasuryService,CreateBankCommand,CreatedBank,BankAccountIds,LiquidityReport,BankFailed,TreasuryException,BankNotFoundException,InvalidBalanceSheetException}.java`, `treasury/internal/{DefaultTreasuryService,TreasuryLiquidityPort,CreateBankFingerprint}.java`, `treasury/internal/persistence/{BankTreasuryRepository,BankTreasuryRow}.java`; test `treasury/{TreasuryFixtures,TreasuryServiceTests,WaterfallExecutionTests,BankFailureTests}.java` | `./mvnw -B -ntp -Dtest='TreasuryServiceTests,WaterfallExecutionTests,BankFailureTests,WithdrawalServiceTests,WithdrawalLiquidityPortTests,ModularityTests' test` | M2.3, M2.4, M2.5 |
| M2.7 | HTTP: `POST /api/banks`, `GET /api/banks/{id}/liquidity`, ProblemDetail handler | H | main `treasury/web/{BankController,CreateBankRequestBody,CreatedBankResponseBody,LiquidityResponseBody,TreasuryProblemHandler}.java`; test `treasury/BankApiTests.java` | `./mvnw -B -ntp -Dtest='BankApiTests,WithdrawalApiTests,ModularityTests' test` | M2.6 |
| M2.8 | Invariant-2 DB sequences + waterfall concurrency test | S+ | test `treasury/{BalanceSheetInvariantsTests,WaterfallConcurrencyTests}.java` | `./mvnw -B -ntp -Dtest='BalanceSheetInvariantsTests,WaterfallConcurrencyTests,WithdrawalConcurrencyTests,LedgerLockOrderingTests' test` | M2.7 |
| M2.9 | Integration: full verify, greps, DoD evidence, ADR-003 | S | glue fixes in M2.1–M2.8 files only; `docs/adr/ADR-003-treasury-liquidity-port-and-rounding.md` | script below | M2.1–M2.8 |

### Task notes
**M2.1**
- V6 exactly as in "Migrations", after verifying the constraint names (record the query output in the report).
- `AccountType.CB_PENALTY_EXPENSE(1,false)`.
- `BalanceSheet` and `DepositExposure` are pure records; `balanced()` uses `Money` arithmetic only.
- `BalanceRepository` gets 2 queries:
  - sum per type: `SELECT a.type, COALESCE(SUM(ab.balance_minor),0) FROM account a JOIN account_balance ab ON ab.account_id=a.id WHERE a.bank_id=:b GROUP BY a.type`;
  - deposit exposure: `SUM(LEAST(balance_minor,:cap))`, `SUM(GREATEST(balance_minor-:cap,0))`, `SUM(balance_minor)` and `COUNT(*)` over `type='CUSTOMER_DEPOSIT'`.
- The currency comes from `BankRepository.findCurrency`. An unknown bank throws `InvalidEntryException`.
- `openBankAccount` rejects `CUSTOMER_DEPOSIT`, `CASH_RESERVE` and `EQUITY`.
- `BalanceSheetQueryTests`:
  - an M1 bank plus deposits → `balanced()`, equity = capital;
  - after manual entries using the new kinds (fixture `post` with `ASSET_SALE` legs into new accounts) → equity = EQUITY − losses;
  - deposit exposure with cap 1000 over [500, 4500, 10000] → insured 2500, uninsured 12500;
  - a duplicate `openBankAccount(HQLA_L1)` fails on `ux_account_bank_singleton_treasury`.
- `LedgerSchemaV6Tests`: new kinds insert; `'FOO'` kind fails (23514); `CB_PENALTY_EXPENSE` account inserts; reject_reason `'X'` fails.
- No withdrawal behaviour change.

**M2.2**
- V7 exactly as specified, with the seed rows as SQL string literals.
- `AssetClass` record: `code, AccountType accountType, BigDecimal haircut, fireSaleDiscount, cbHaircut (nullable), int liquidationHours, int waterfallRank`.
- `AssetClassCatalog` (`@Component`) loads the rows once (lazy, thread-safe, immutable map) and exposes `get(String code)`.
- `TreasuryParameters` holds constants built from Strings:
  - `INSURED_RUNOFF = new BigDecimal("0.050000")`, `UNINSURED_RUNOFF = new BigDecimal("0.250000")`;
  - `DEFAULT_CB_PENALTY = "0.010000"`, `DEFAULT_INSURANCE_CAP_MINOR = 25_000_000L`;
  - `STRESS_HORIZON_HOURS = 720`, `RATE_SCALE = 6`, `MAX_SEED_DEPOSITS = 1000`.
- `RoundingPolicy` (public final, static):
  - `floorMinor(BigDecimal)` and `ceilMinor(BigDecimal)`: `setScale(0, FLOOR/CEILING).longValueExact()`;
  - `times(long minor, BigDecimal rate)`: `BigDecimal.valueOf(minor).multiply(rate)`;
  - `ratio(long num, long den)`: scale 6, FLOOR; `den == 0` → null;
  - `rate(String)`: regex plus `setScale(6, UNNECESSARY)`.
  - The Javadoc states D10 verbatim.
- `BankTreasuryRepository`:
  - `insert(...)`, `findByBankId`, `findByKey`, `lockSet(bankId)`;
  - `markFailed(bankId, reason, key)`: conditional UPDATE `RETURNING failed_at`, and it must hit exactly 1 row;
  - `setCbEnabled`.
- `TreasurySchemaTests` (JdbcTemplate only):
  - seed values (compare with `compareTo` against String BigDecimals);
  - the CHECKs;
  - FAILED terminal (UPDATE to OPERATING → 55000);
  - DELETE → 55000;
  - changing `loans_account_id` → 55000;
  - status/reason consistency CHECK.
- `RoundingPolicyTests`: FLOOR vs CEILING on `0.5`, `0.000001`, negative-free inputs, `ratio(5000,3250)="1.538461"`, `ratio(x,0)=null`, `rate("0.1")` → `0.100000`, and `rate("0.1234567")` and `rate("1.0")` rejected.

**M2.3**
- Planner exactly per D5, only through `RoundingPolicy`.
- Input record fields:
  - `need`, `hqlaL1`, `hqlaL2a`, `loans`, `cbOutstanding` (longs ≥ 0);
  - `cbEnabled`, `cbPenaltyRate`;
  - `l1Discount`, `l2aDiscount`, `loansDiscount`, `loansCbHaircut`.
- Step order is fixed: L1 → L2A → CB → loans. Steps after `r` reaches 0 are skipped.
- `WaterfallPlannerTests` covers every step separately plus Scenarios A W1/W2/W3, B W1, E and the edge cases, asserting the exact legs, suffixes, `raised`, `remaining` and `loss`.
- `WaterfallPlannerPropertiesTests` (jqwik; amounts 0..10^12, rates as String-built BigDecimals from a small set). For every plan:
  - each entry's legs sum to 0 and are non-zero;
  - no account is debited beyond its available amount;
  - `covers()` implies `raised ≥ need`;
  - `raised − need < max step granularity` (≤ 1 unit per step when not capped);
  - `cbOutstandingAfter ≤ floor(loansAfter... )`: encumbered ≤ loans after;
  - losses ≥ 0.
- `BalanceSheetPropertiesTests` (jqwik): random initial sheet (equity > 0) × ≤ 30 random withdrawals applied to an in-memory `Map<AccountType, Long>` the same way the executor will apply them. Assert invariant 2 after each step, that ILLIQUID changes nothing, and that FAILED stays FAILED.
- `BankLifecycleTests`: covers the full transition table, `assess(true, 0)` = INSOLVENT and `assess(true, 1)` = empty.

**M2.4**
- Calculator exactly per D8/D9, using `RoundingPolicy` and `Math.ceilDiv`.
- Input fields: `cash`, `hqlaL1`, `hqlaL2a`, `loans`, `cbOutstanding`, `insured`, `uninsured`, `cbEnabled`, `cbPenaltyRate`, `failed`, plus the four `AssetClass`es.
- Output: `hqlaAfterHaircut`, `level1`, `level2aCounted`, `netOutflows30d`, `lcr` (nullable), `lcrCompliant`, `survivalHours`, `survivalCapped`, `ladder` (list of `(hour, amount)` for debugging).
- `LiquidityCalculatorTests`: Ex1–Ex4 exactly, plus zero outflows (LCR null, survival 720, capped) and failed (survival 0).
- `LiquidityCalculatorPropertiesTests` (jqwik):
  - L2A counted ≤ 40% of HQLA;
  - more cash never lowers LCR or survival;
  - more uninsured never raises them;
  - survival ∈ [0, 720].

**M2.5**
- `DefaultWithdrawalService.attempt` follows the D7 order. The lock set is `{customer, reserve} ∪ port.withdrawalLockSet(bankId)`, taken in **one** `lockBalances` call.
- On `LIQUIDITY_SHORTFALL`, `shortfall = amount − reserve` and `port.raiseCash(bankId, shortfall, "waterfall:"+key, requestedBy)`:
  - `UNSUPPORTED` → `InsufficientLiquidityException`;
  - `BANK_FAILED` → `requests.insertRejected(..., BANK_FAILED)`;
  - `RAISED` → re-read the reserve via `ledger.balanceOf` (or `lockBalances` again). If it is still < amount, throw `IllegalStateException`. Otherwise post as in M1.
- Port resolution: `ObjectProvider<LiquidityPort>.getIfAvailable(() -> NoLiquidityPort.INSTANCE)`, resolved per call or lazily once.
- `WithdrawalController`: REJECTED + `BANK_FAILED` → 503 problem `bank-failed` (no Retry-After, same extensions as 409, with `Idempotent-Replayed` on replay). REJECTED + `INSUFFICIENT_FUNDS` → 409 as before.
- Tests use a static nested `@TestConfiguration` with a `@Primary` scriptable fake port (failed flag; raiseCash posts a balancing CAPITAL-kind refill to the reserve or returns BANK_FAILED; records the lock set requested). They cover:
  - the lock set is passed through;
  - `isFailed` beats insufficient funds;
  - a BANK_FAILED row is persisted and the replay is identical;
  - RAISED settles;
  - UNSUPPORTED → 503 insufficient-liquidity with nothing persisted;
  - HTTP 503 `bank-failed` with `application/problem+json`.
- All M1 withdrawal tests must pass unchanged.

**M2.6**
- `createBank` per D11. It is not `@Transactional`; it uses a `TransactionTemplate` and validates before the tx: key, name, non-negative amounts, deposits > 0 and ≤ 1000, `addExact`, equity > 0, rate.
- `liquidity`: `@Transactional(readOnly=true, isolation=REPEATABLE_READ)`. It reads the row (404 if absent), `ledger.balanceSheet`, `ledger.depositExposure(cap)` and the catalog, then runs `LiquidityCalculator`.
- `TreasuryLiquidityPort` (`@Component`, methods `@Transactional(propagation=MANDATORY)`):
  - `withdrawalLockSet` returns the 7 ids, or empty when there is no row.
  - `raiseCash`:
    1. Re-lock all 8 ids via `ledger.lockBalances`.
    2. Build `WaterfallInput` and plan.
    3. If the plan does not cover: `markFailed(ILLIQUID)`, publish `BankFailed`, return `BANK_FAILED`.
    4. Otherwise post each `PlannedEntry` as a `NewEntry(bankId, kind, prefix+suffix, createdBy, legs → account ids)`.
    5. Compute net equity from the balances after posting. If `assess` gives INSOLVENT: `markFailed`, publish.
    6. Return `RAISED`.
- `TreasuryFixtures` provides `scenarioA()`, `scenarioB()`, `scenarioE()` and `newManagedBank(...)` with unique keys.
- `TreasuryServiceTests`: entries created (kinds/keys), balances equal the request, `balanced()`, replay identical, key reuse 422-type exception, equity ≤ 0 rejected, same-key race of 20 threads produces 1 bank.
- `WaterfallExecutionTests`: Scenarios A, B, E through `WithdrawalService`, asserting every balance, entry kind, key suffix and status listed above.
- `BankFailureTests`:
  - terminal state;
  - one `BankFailed` event (`@RecordApplicationEvents`);
  - later withdrawals REJECTED(BANK_FAILED) without entries;
  - `liquidity()` shows FAILED, the reason, survival 0 and `balanceSheetBalanced=true`;
  - `setCentralBankFacility(false)` makes the next shortfall skip the CB step.

**M2.7**
- `BankController` under `/api/banks`:
  - `@RequestHeader("Idempotency-Key")`;
  - `@Valid CreateBankRequestBody` with nested records, `@NotNull @PositiveOrZero Long` for assets, `@Size(max=1000)` deposits each `@Positive`, and `cbPenaltyRate` as a `@Pattern` String;
  - 201/200 + `Idempotent-Replayed`.
- `LiquidityResponseBody` renders `lcr` and `cbPenaltyRate` as `toPlainString()` Strings or null.
- `TreasuryProblemHandler` mirrors `LedgerProblemHandler` (it may extend `ResponseEntityExceptionHandler`, as the M1 handler does) and covers the treasury rows of the HTTP table, reusing the ledger exception types for key errors.
- `BankApiTests` (RANDOM_PORT + `java.net.http.HttpClient`):
  - 201 + replay byte-identical;
  - 400 cases (no header, `12.5`, negative, `"eur"`, rate `0.0100001`, 1001 deposits);
  - 422 equity ≤ 0 and key reuse;
  - GET liquidity for Ex1 returns the exact JSON values (`"lcr":"1.538461"`, `survivalHorizonHours`:720, `hqlaAfterHaircutMinor`:5000, `netOutflows30dMinor`:3250);
  - 404;
  - an end-to-end HTTP Scenario A ending in 503 `bank-failed`.

**M2.8**
- `BalanceSheetInvariantsTests`: seeds 1..10 (`new SplittableRandom(seed)`), each seed on a fresh managed bank with 8 deposits and random assets. 150 random ops: withdraw (incl. over-balance), deposit, replay, toggle CB.
- After every op: `balanceSheet().balanced()`, `reconcile().clean()`, no negative non-equity balance, and the status matches a pure model built from `WaterfallPlanner` and `BankLifecycle`. FAILED is never left.
- `WaterfallConcurrencyTests` (`@Timeout(180)`):
  - managed bank with cash 50,000, L1 200,000, L2A 300,000, loans 2,000,000 and 300 deposits of 10,000;
  - 300 virtual-thread withdrawals of seeded amounts in [1000, 10000] behind a latch;
  - assert the DoD list and print `M2_METRIC waterfall_withdrawals_300_ms=<n>`.
- Also re-run the M1 concurrency tests to make sure there is no regression.

**M2.9 — integration script**
```bash
ENV
cd backend && ./mvnw -B -ntp verify | tee /d/Tools/tmp/m2-verify.log
grep -E 'Tests run:.*Failures: 0, Errors: 0' /d/Tools/tmp/m2-verify.log | tail -1
grep -h 'M2_METRIC\|M1_METRIC' target/surefire-reports/*-output.txt || grep -h '_METRIC' /d/Tools/tmp/m2-verify.log
grep -rnE '\b(double|float|Double|Float)\b' src/main/java && echo "CHECK MONEY TYPES" || echo "no floating point in main"
grep -rnE 'new BigDecimal\([^"]|BigDecimal\.valueOf\([^)]*\.[0-9]' src/main/java || echo "BigDecimal construction OK"
grep -rn '\.divide(' src/main/java | grep -v RoundingMode && echo "DIVIDE WITHOUT ROUNDING" || echo "divide OK"
grep -rn '\.setScale(' src/main/java | grep -v RoundingMode && echo "SETSCALE WITHOUT ROUNDING" || echo "setScale OK"
grep -rn 'com.bankrun.treasury' src/main/java/com/bankrun/ledger && echo "LEDGER->TREASURY DEP" || echo "no ledger->treasury"
grep -rn 'Math.random\|new Random(\|Instant.now()\|System.currentTimeMillis' src/main/java/com/bankrun/treasury && echo "NONDETERMINISM" || echo "treasury deterministic"
git diff --quiet HEAD -- src/main/resources/db/migration/V1__baseline.sql src/main/resources/db/migration/V2__event_publication.sql src/main/resources/db/migration/V3__ledger_core.sql src/main/resources/db/migration/V4__withdrawal_request.sql src/main/resources/db/migration/V5__ledger_forbid_truncate.sql && echo "V1-V5 untouched"
git diff --quiet HEAD -- src/test/java/com/bankrun/ModularityTests.java && echo "ModularityTests unchanged"
```
ADR-003 (about 1 page) covers:
- LiquidityPort SPI vs the alternatives;
- the lock-set widening and its cost;
- contra-equity loss accounts;
- the waterfall order and its two failure modes;
- the CB flat-fee simplification;
- the rounding policy table;
- LCR simplifications (no inflows, per-account insurance, 25% uninsured run-off);
- survival-horizon definition;
- deviations from PLAN.md §3: extra `asset_class` columns, the `bank_treasury` table, the new account type.

No STATUS/PLAN edits and no commit.

## Parallel groups
- Group A (parallel): M2.1 ∥ M2.2. No shared files; V6 and V7 are independent.
- Group B (parallel): M2.3 ∥ M2.5. M2.3 touches only `treasury/internal` pure files and M2.5 only ledger withdrawal files.
- Then sequential: M2.4 (needs M2.3) → M2.6 → M2.7 → M2.8 → M2.9.
- Agents working in parallel must not run Maven at the same time in the same `backend/target`. The orchestrator runs every acceptance check itself, one after another.

## Risks for this milestone
- **Wider lock set on every managed-bank withdrawal** (9 rows). This affects correctness of order: everything must go through one `lockBalances` call before any `post`. M2.8 measures it. M5 sharding has to revisit it, e.g. lock treasury accounts only when an unlocked pre-read shows the reserve is low, with a retry.
- **Out-of-order lock acquisition** if treasury ever posts to an account that is not in `withdrawalLockSet`. `WaterfallConcurrencyTests` and a code review item guard this.
- **Flyway CHECK names** (`account_type_check`, `journal_entry_kind_check`) are generated by Postgres. Verify them before writing V6; a wrong name fails migration on every test.
- **Two `LiquidityPort` beans in tests**: the fake must be `@Primary` and imported only by its own test classes. Without it, context caching mixes the fake and the real port.
- **Rounding divergence** between planner, executor and calculator. All three use `RoundingPolicy` only, and the hand vectors are shared.
- **Non-terminating `BigDecimal.divide`** throws `ArithmeticException`. Always pass a scale; grep in M2.9.
- **Zero-amount legs** (`p = 0`, fee 0) would fail `NewEntry` validation. The planner omits them; covered by edge vectors.
- **Sign confusion on contra-equity accounts** (FIRE_SALE_LOSS is debit-normal but reduces equity). `BalanceSheet.equity()` is the single definition.
- **The INSOLVENT path pays the triggering withdrawal**, a deliberate modelling choice documented in ADR-003. ILLIQUID posts nothing. The tests pin both.
- **Same-key race on `POST /api/banks`**: the unique constraint plus a fresh-tx replay, as in M1 D7.
- **Seeding 1000 deposits in one tx** is slow. Capped at 1000; M3 uses the generator/batching.
- **jqwik on pure models only**: DB sequences use a seeded `SplittableRandom` (M1 D13). The pure model must apply plans exactly like the executor.
- **Parallel Maven runs clobbering `target/`**: acceptance checks are serialized.

## Concepts the learning notes must cover
- Bank balance sheet: assets, liabilities, equity; why A = L + E holds automatically with double entry; contra-equity and expense accounts (FIRE_SALE_LOSS, CB penalty).
- HQLA levels (L1, L2A), haircuts, and the Basel 40% Level 2 cap.
- LCR = HQLA / net cash outflows over 30 days; run-off rates; insured vs uninsured deposits; why inflows are capped at 75%.
- Survival horizon: the liquidity ladder, liquidation time, and how it differs from LCR.
- The liquidity waterfall and the fire-sale spiral (selling at a discount → realized loss → equity erosion).
- Central bank as lender of last resort (Bagehot): collateral, haircut, encumbrance, penalty rate, and the facility on/off lever (stigma).
- Illiquid vs insolvent: two different ways to fail; why SVB fell (HTM bond losses plus a concentrated uninsured-deposit run, at digital speed).
- State machines with a terminal state, enforced in code and in the DB.
- Rounding policy: `BigDecimal` scale and `RoundingMode`, FLOOR vs CEILING, being conservative for the bank, and why `new BigDecimal(double)` is wrong.
- Dependency inversion in a modular monolith: an SPI/port owned by the caller module, no cycles, Spring Modulith verification, `ObjectProvider` fallback.
- Atomic multi-entry operations: sales and payout in one transaction; idempotent derived journal keys.
- Lock-set design and lock ordering across tables; the trade-off between hot rows and wider locks.
- Property-based testing of a pure model vs seeded DB sequences.

