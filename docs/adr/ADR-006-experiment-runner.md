# ADR-006: Experiment runner (Monte Carlo grid)

- Status: accepted
- Date: 2026-12-11

## Context

M6 asks how often the bank survives across a grid of deposit insurance caps and contagion levels. One run is one
sample, so each cell needs several seeds.

## Options

| Option | How | Cost |
|---|---|---|
| Separate in-memory model | simulate balances without the database | fast, but a second money path whose results can drift from the ledger |
| Batch of ordinary runs | every grid point and seed is a `sim_run` on the real engine and ledger | slower; fills the database with banks |
| Queue plus workers | persist jobs, workers pull them, resume after restart | more moving parts than one local user needs |

## Decision

Batch of ordinary runs, executed by a fixed pool (`bankrun.experiment.parallelism`, default 4).

- One experiment at a time, enforced by a partial unique index on `status = 'RUNNING'` (second one gets 503).
- Every cell uses the same seeds (`baseSeed .. baseSeed + seeds - 1`, common random numbers), so a difference
  between two cells comes from the parameters, not from luck.
- The uninsured share is not an input. It is measured from each run at t=0 and shown per cap.
- Ratios are scale-6 strings rounded down.
- A `RUNNING` experiment becomes `ABORTED` at startup; it is not resumed.

## Consequences

- Experiment results follow the same invariants as a single run, because they are single runs.
- Each run creates a bank, so run time and database size grow with `cells x seeds x customers`. The request limits
  (200 runs, 20,000 customers) bound it.
- With few seeds the probability is coarse: 5 seeds can only show steps of 20%.
- The cap only decides which customers get the uninsured panic penalty (balance above the cap, whole customer).
  Corporate balances start at 1M USD and drive most of the outflow, so caps up to 1M can leave survival unchanged
  while failure times move. This is a limit of the behaviour model, not a statement about real banks.
