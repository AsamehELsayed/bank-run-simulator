# Delegation prompt templates

## Implementation task (Haiku or Sonnet)

```
You are implementing task <Mx.N> of the Bank Run Simulator (Java 21+ / Spring Boot backend in backend/, Angular frontend in frontend/, PostgreSQL).

Goal: <one or two sentences>

You may create or edit ONLY these files:
- <path>
- <path>
Do not touch other files. If you believe another file must change, stop and say so in your report.

Context (from docs/PLAN.md):
<paste only the relevant data-model / API / invariant lines>

Project rules:
- Money: never double/float. Cash = long minor units + currency code. Rates = BigDecimal built from String, explicit RoundingMode.
- Ledger postings are append-only; every journal entry's postings sum to 0.
- Randomness only via seeded SplittableRandom.
- Concurrency/DB tests use Testcontainers PostgreSQL, never H2.
- Follow existing code style in the repo.

Acceptance check — run it and include the output tail in your report:
<command>

Report: files changed, what you did in 3–6 bullets, acceptance output, anything you were unsure about.
```

## Review task (Sonnet)

```
Review the changes for milestone <Mx> of the Bank Run Simulator. Do NOT edit files.
Diff: run `git diff <base>..HEAD` (or `git diff` if uncommitted).
Check:
1. Correctness and missing edge cases; tests that assert real behaviour.
2. Spring Boot / Angular idioms (transactions boundaries, DTO vs entity leakage, signals/standalone).
3. Money & concurrency (ledger-guard checklist, Java edition): double/float money, BigDecimal(double), missing RoundingMode, mixed currencies, missing FOR UPDATE / @Version, inconsistent lock order, idempotency only in app code (no unique constraint), mutable postings, unseeded randomness, non-reproducible simulation.
For each finding: severity (critical/major/minor), file:line, concrete failing scenario, suggested fix. Mark CONFIRMED only if you ran something that shows it.
End with "Clean areas" (what you checked and found fine).
```
