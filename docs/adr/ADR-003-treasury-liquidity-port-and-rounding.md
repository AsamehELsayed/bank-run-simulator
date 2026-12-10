# ADR-003: Treasury liquidity port, widened lock set and conservative rounding

- Status: accepted · Date: 2026-12-10 · Milestone: M2

## Context
M2 adds the treasury module: a bank balance sheet, a liquidity waterfall that raises cash when the reserve is short, and a failure state machine. The waterfall has to run inside the withdrawal transaction, so that the sales, the central bank draw, the failure flag and the withdrawal itself commit or roll back together. The withdrawal path, its idempotency and its controller live in `ledger`. `treasury` already depends on `ledger` to post entries, so `ledger` must not depend on `treasury`. Rounding also needs one rule, because the planner, the executor and the LCR calculator must never disagree by a minor unit.

## Decision
1. **A ledger-owned port (SPI) implemented by treasury.**
   - `com.bankrun.ledger.LiquidityPort` is a public interface in the ledger's top-level package, and `treasury.internal.TreasuryLiquidityPort` implements it. It has three methods: `withdrawalLockSet(bankId)`, `isFailed(bankId)` and `raiseCash(bankId, shortfall, journalKeyPrefix, createdBy)`.
   - `DefaultWithdrawalService` gets it through `ObjectProvider<LiquidityPort>`. With no bean it falls back to the internal `NoLiquidityPort`: empty lock set, never failed, `raiseCash` returns `UNSUPPORTED`. That reproduces M1 exactly (503 `insufficient-liquidity`, nothing persisted).
   - Compile-time dependencies stay `treasury → ledger` only, so `ModularityTests` is unchanged and green.
2. **Lock protocol.**
   - A managed bank's withdrawal locks 9 rows: the customer account, `CASH_RESERVE` and the 7 accounts returned by `withdrawalLockSet` (`EQUITY`, `HQLA_L1`, `HQLA_L2A`, `LOANS`, `CB_BORROWING`, `FIRE_SALE_LOSS`, `CB_PENALTY_EXPENSE`).
   - All 9 go through one `lockBalances` call, which is the same single `ORDER BY account_id FOR UPDATE` statement as in ADR-002, before any decision is made.
   - Treasury re-locks and posts only inside that set. Re-locking a held row is a no-op, so nothing is acquired out of order. The `bank_treasury` row is taken last, and only for the conditional `UPDATE` on failure.
   - Banks without a `bank_treasury` row lock only `{customer, reserve}`, as in M1.
3. **Rounding policy (conservative for the bank).** Money is always `long` minor units. `BigDecimal` is only for rates and intermediate products: built from a `String` or `valueOf(long)`, never from a `double`, and every `divide` and `setScale` has an explicit scale and `RoundingMode`. All values are ≥ 0, so FLOOR equals DOWN. The names FLOOR and CEILING are used explicitly in `RoundingPolicy`, the single source for all three calculators.

   | Rounds | Quantities | Why it is conservative |
   |---|---|---|
   | **FLOOR** (what the bank gets or counts as liquid) | haircut-adjusted HQLA, the Level 2 cap, sale proceeds, CB gross capacity and net draw, survival-ladder steps, survival hours | Liquidity is never overstated |
   | **CEILING** (what the bank owes, needs or gives up) | book value sold to raise the need, CB penalty fee, encumbered collateral, stressed outflows, hourly outflow | Needs and losses are never understated |
   | **FLOOR at scale 6** (ratios) | LCR (`0.9999995` reports as `0.999999`) | Compliance is never overstated |
   | **Exact** | fire-sale loss `= book sold − proceeds` | Entries balance without extra rounding |

4. **Failure semantics.** `OPERATING → FAILED` is terminal, enforced by the pure `BankLifecycle`, a conditional `UPDATE … WHERE status = 'OPERATING'` and a DB trigger.
   - **ILLIQUID:** the waterfall plan cannot cover the need. Nothing is sold or posted, the bank becomes `FAILED`, and the withdrawal is persisted as `REJECTED(BANK_FAILED)` (503). Selling assets at a discount without being able to pay would only destroy value.
   - **INSOLVENT:** the plan covers the need, but net equity (`EQUITY − FIRE_SALE_LOSS − CB_PENALTY_EXPENSE`) is ≤ 0 after posting it. The sales and the triggering withdrawal settle (201), and the bank is marked `FAILED` in the same transaction. The cash was really raised, so the request that broke the bank is paid, and every later withdrawal gets 503.
   - Exactly one `BankFailed` event is published, inside the transaction.

## Options considered
| Option | Pros | Cons |
|---|---|---|
| **`LiquidityPort` SPI + `ObjectProvider` fallback** ✅ | Acyclic modules, atomic with the withdrawal, M1 behaviour kept when no bean exists, `ModularityTests` untouched | An extra interface, and the lock set is decided by treasury through a port |
| Treasury-owned withdrawal orchestration | The waterfall sits next to the withdrawal | Splits the money path and its idempotency from the ledger, and M3's simulation would have to withdraw through treasury |
| Application events | Loose coupling | `@ApplicationModuleListener` runs async after commit, so it cannot fund a withdrawal atomically |
| Ledger calls the treasury API directly | Simplest call | A `ledger ↔ treasury` cycle, which `ModularityTests` rejects |

## Consequences
- Every withdrawal on a managed bank locks 9 rows instead of 2. Measured on this laptop in tests, 2 runs each (see `docs/metrics.md`):
  - `WaterfallConcurrencyTests`: 300 concurrent withdrawals, 9 locked rows each, took between 5414 ms and 7477 ms across four runs (6030, 5440, 5414, 7477 ms; about 40–55 withdrawals/s), with no deadlock and no lock timeout.
  - M1 `WithdrawalConcurrencyTests`: 1000 withdrawals, 2 locked rows each, took between 7382 ms and 9559 ms across four runs (9075, 9163, 7382, 9559 ms; about 105–135 withdrawals/s).
  - These are **not a benchmark**: the scenarios differ, and both serialize on the reserve hot row. The real comparison is M5.
- M5 sharded reserves must revisit the lock set, for example by locking the treasury accounts only when an unlocked pre-read shows the reserve is low, with a retry.
- Out-of-order locking would reintroduce deadlocks if treasury ever posted to an account outside `withdrawalLockSet`. `WaterfallConcurrencyTests` and code review guard this.
- Known model characteristic: with a CB penalty above about 7%, turning the CB lever on can lower survival after hour 72. The net CB capacity is `G/(1+p)`, which is less than the fire-sale proceeds of the same encumbered loans, `0.7·G/0.75`, once `p` exceeds about 7.1%. This is a property of the model, not a bug.
- The CB penalty is a flat fee booked upfront per drawdown. It stands in for penalty interest without a clock, and M3 may replace it with accrual on the virtual clock.
