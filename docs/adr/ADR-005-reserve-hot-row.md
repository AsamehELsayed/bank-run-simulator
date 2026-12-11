# ADR-005: The cash reserve hot row

- Status: proposed (the default stays PESSIMISTIC; results are in [benchmarks.md](../benchmarks.md))
- Date: 2026-12-11

## Context

Every withdrawal updates the bank's cash reserve. In the M1-M4 design it also locks the 7 treasury accounts, so all
withdrawals of one bank run one after another.

## Options

| Option | How | Cost |
|---|---|---|
| Pessimistic (baseline) | one `ORDER BY account_id FOR UPDATE` over customer, reserve and treasury accounts | one withdrawal at a time per bank |
| Optimistic + retry | read the reserve version, update it last with `WHERE version = :v` | on one hot row most attempts lose and redo all their work |
| Sharded reserve | N `CASH_RESERVE` rows, a withdrawal locks its customer and shard `accountId % N` | rebalancing entries, more complex shortfall path |

## Decision

Both alternatives are a fast path for the plain approve case only, selected by `bankrun.ledger.reserve-strategy`.
Shortfall, rejection and failure always go through the pessimistic path, which sweeps the shards into the primary
reserve first and spreads the cash again afterwards. The sweep and the spread are `RESERVE_TRANSFER` journal entries.

## Safety argument

A bank is failed only inside a transaction that holds every reserve row. A fast path reads the bank status after it
holds its own reserve row (shard lock, or the versioned UPDATE), so a committed failure is always visible to it.

## Consequences

- The slow path sweeps only when the primary reserve cannot cover a payable request, or its shard is short, and
  spreads again only if each part would still cover that request. Rejections move no cash.
- Near the end of a run most requests take the slow path, which costs a little more than the pessimistic baseline
  (it also locks the shard rows). Not measured: the load bank never runs short.
- The optimistic path takes the reserve with `FOR UPDATE NOWAIT` before its versioned UPDATE, because it already
  holds the customer row and every other path locks the reserve first. Retries back off and stop after 5 s.
- The fast path also stops locking the treasury accounts. The `fastpath-1-shard` benchmark variant measures that
  effect separately from sharding.

## Known limits

- `bankrun.ledger.lock.wait` times the single-withdrawal `FOR UPDATE` only, not the batch lock or the optimistic write.
- The optimistic path writes its journal entry itself instead of through `LedgerService.post`.
