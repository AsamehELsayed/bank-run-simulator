---
name: run-milestone
description: Execute the next milestone of the Bank Run Simulator (Spring Boot + Angular) using delegated subagents — Opus (effort medium) writes the detailed plan, Haiku does easy tasks, Sonnet does medium tasks, Sonnet reviews, ledger-guard checks money/concurrency code — then writes Arabic learning notes. Use when the user says "نفذ الـ milestone الجاية", "run the next milestone", "/run-milestone", "كمّل M2", or asks to continue building the project.
---

# Run Milestone

Builds one milestone of the Bank Run Simulator end to end. You (the main session) are the **orchestrator**: you plan, delegate, verify, and teach. You do not write large amounts of code yourself — subagents do.

Reply to the user in Egyptian Arabic with English technical terms.

## Sources of truth
- `docs/PLAN.md` — design, data model, invariants, milestone definitions (Deliverables, DoD, Tasks with `[H]`/`[S]`/`[S+]` tags).
- `docs/milestones/STATUS.md` — which milestone is next.
- `CLAUDE.md` (from M0 on) — project rules, especially money rules.

## Step 1 — Pick the milestone
Read STATUS.md. Target = the first row not `done` (or the one the user named). If a row is `in_progress`/`review`, resume it: read its plan file and continue from the first unchecked task. Set status to `planning` if new.

## Step 2 — Detailed plan (Opus, effort medium)
Spawn an `Agent` with `subagent_type: "Plan"`, `model: "opus"`, `effort: "medium"` (the user explicitly asked for medium effort on planning). Give it: the milestone section from PLAN.md, the data model and invariants, the current repo tree, and the template in `references/plan-template.md`. It returns the plan; you write it to `docs/milestones/Mx-plan.md`.

Each task in the plan must have: id, difficulty (`H`/`S`/`S+`), files it may touch, acceptance check (a command or test name), depends-on.

Show the user a 5-line summary of the plan, then continue (their standing instruction is to proceed autonomously within the goal).

## Step 3 — Execute by delegation
Set status `in_progress`. For each task in dependency order, spawn an `Agent`:

| Tag | model | Notes |
|---|---|---|
| `H` | `haiku` | boilerplate: DTOs, configs, scaffolds, simple components, scripts |
| `S` | `sonnet` | normal features and tests |
| `S+` | `sonnet` | money, ledger, locking, idempotency, simulation determinism. Always followed by the ledger-guard review in Step 5 |

Use the prompt template in `references/delegation-prompts.md`. Every prompt is self-contained (subagents start cold): goal, exact files, relevant PLAN.md excerpt, acceptance check, the money rules, "run the acceptance check before reporting".

Parallelism: run tasks in parallel **only** if their file lists don't overlap and neither depends on the other. Otherwise sequential. Never let two agents edit the same file.

After each agent returns: check its report against the files actually changed (`git diff --stat`), run its acceptance check yourself. If it failed, re-delegate once with the error output (escalate `H` → `sonnet`). If it fails twice, stop and tell the user.

## Step 4 — Verify the whole milestone
Run (as applicable): `./mvnw -q verify` in `backend/`, `npm run build` and `npm test -- --watch=false` in `frontend/`, `docker compose up -d` health check. Go through the milestone's DoD in PLAN.md item by item and mark each ✅/❌ with evidence (command + result). Do not claim done on anything not run.

## Step 5 — Review (Sonnet)
Set status `review`. Spawn `Agent` `model: "sonnet"`, `subagent_type: "general-purpose"`:
- general code review of the milestone diff (correctness, Spring/Angular idioms, tests that really assert something);
- **plus**, if any `S+` task exists, apply the ledger-guard checklist (`~/.claude/skills/ledger-guard/references/checklist.md`), translated to Java: `double`/`float` for money, `BigDecimal` built from double, missing `RoundingMode`, missing `FOR UPDATE`/`@Version`, lock order, idempotency enforced only in app code, mutable postings, `Math.random()` instead of seeded RNG.
It reports findings with severity; it does not edit. You delegate fixes (critical/major only) to `sonnet`, then re-run Step 4. Max 2 review rounds; leftovers go to "Known issues" in the learning notes.

## Step 6 — Learning notes (for the user)
Write `docs/learning/Mx.md` in Egyptian Arabic using `references/learning-template.md`: what was built, every concept explained from zero with a small code excerpt from the real repo, the decisions and their trade-offs, what broke and how it was fixed, 5 interview questions with short answers, and "جرّب بنفسك" exercises. This is mandatory — the user's goal is to learn, not only to ship.

## Step 7 — Close
- Update STATUS.md (`done`, plan link, notes link, date) and the status table in PLAN.md.
- Propose a commit message (`feat(Mx): ...` + Co-Authored-By line). Commit only if the user asks.
- Add any measured numbers (tests count, benchmark results) to `docs/metrics.md` — these feed the LinkedIn post in M6. Never invent numbers.
- Tell the user: summary, DoD table, link to the learning notes, what M(x+1) is.

## Rules
- Money: never `double`/`float`; `long` minor units for cash, `BigDecimal` (from String) for rates; explicit `RoundingMode`; append-only postings.
- Concurrency tests run against real Postgres via Testcontainers, never H2.
- Randomness only via seeded `SplittableRandom`.
- Frontend never computes money; it displays API values.
- Report honestly: failing tests or skipped steps are stated, not hidden.
