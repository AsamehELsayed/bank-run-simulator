# ADR-004: Scenario engine, batch posting and determinism

- Status: accepted · Date: 2026-12-10 · Milestone M3

## Context
The economic run must push up to 100k customers through the same ledger as the HTTP path, reproducibly.

## Decisions
1. **Set-based batch posting** (`BatchLedgerService`). Ids are pre-allocated from the sequences and rows are written with `unnest` arrays, a fixed number of statements per tick. Rejected: JDBC batch (generated ids and bind-parameter limits), `COPY` (no `RETURNING`).
2. **One 2-leg entry per withdrawal.** The deferred balance trigger stays unchanged. A single entry with N postings would make that trigger O(N²).
3. **Settlement order** is FIFO. When cash runs short the batch sizes a waterfall call to the longest prefix it can fund. Results equal one-by-one processing except waterfall rounding.
4. **Fixed-point probabilities** (`long`, 1e-9). A deviation from the BigDecimal-for-rates rule, approved by the user on 2026-12-10. Rates are parsed as `BigDecimal` and converted once with `FLOOR`; money and stored ratios are unaffected.
5. **Randomness**: root seed split into generator, behaviour and arrival streams; one stream per customer; two draws per customer per tick whatever its state, so changing a lever does not shift other customers' draws.
6. **A fresh bank per run.** External writes to a run's bank are safe but void reproducibility.
7. **Levers commit before the tick transaction**, so the treasury row is never held while balances are locked.
   **Snapshots as events**, redelivered if the listener fails. Simulation publishes, metrics stores (idempotent on `(run, sim_time)`), SSE polls the table and holds back a row until earlier hours have arrived.
8. **Withdrawal gate** is HTTP 423 and is not persisted, so the same key can retry after reopening.
9. **Daily limit** exists only in the simulation. The **deposit-rate lever** changes behaviour only; no interest is booked.
10. LCR is stored as `NUMERIC(24,6)` because the ratio is unbounded.

## Deviations from PLAN.md section 3
`sim_customer` replaces `customer`; there is no `panic_threshold` (segment multiplier and network degree do that job); `sim_run` has extra columns. The batch result is applied to the in-memory state before the tick commits; a rollback ends the run.

## Consequences
- **The 30 s budget for 100k customers is not met**: 64 s (Rumor) and 83 s (SVB-like) on the dev laptop, see `docs/metrics.md`. Opening 100k accounts alone takes about 39-49 s, mostly database writes and the deferred trigger. Open.
- Run execution and recovery assume a single node.
