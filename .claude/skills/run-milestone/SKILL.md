---
name: run-milestone
description: Execute the next milestone of the Bank Run Simulator (Spring Boot + Angular) inline with a low token budget (short plan, no implementation subagents, one final review), then write Arabic learning notes. Use when the user says "نفذ الـ milestone الجاية", "run the next milestone", "/run-milestone", "كمّل M2", or asks to continue building the project.
---

# Run Milestone

Builds one milestone of the Bank Run Simulator end to end. You (the main session) plan, implement, verify and teach. Follow the token budget in CLAUDE.md §11.

Reply to the user in Egyptian Arabic with English technical terms.

## Sources of truth
- `docs/PLAN.md` — design, data model, invariants, milestone definitions (Deliverables, DoD, Tasks with `[H]`/`[S]`/`[S+]` tags).
- `docs/milestones/STATUS.md` — which milestone is next.
- `CLAUDE.md` (from M0 on) — project rules, especially money rules.

## Step 1 — Pick the milestone
Read STATUS.md. Target = the first row not `done` (or the one the user named). If a row is `in_progress`/`review`, resume it: read its plan file and continue from the first unchecked task. Set status to `planning` if new.

## Step 2 — Short plan (inline, no subagent)
Write `docs/milestones/Mx-plan.md` yourself: task table (id, `H`/`S`/`S+`, files, acceptance check) plus only the decisions that are not already in PLAN.md or the code. Max 150 lines. Read only the files you need, by section.

## Step 3 — Execute inline
Set status `in_progress`. Do the tasks yourself, one at a time, in dependency order. Do not spawn implementation subagents. Run each task's acceptance check with quiet output (`| tail -20`), then mark it in the plan's task table so a new session can resume from that row.

## Step 4 — Verify the whole milestone
Run (as applicable): `./mvnw -q verify` in `backend/`, `npm run build` and `npm test -- --watch=false` in `frontend/`, `docker compose up -d` health check. Go through the milestone's DoD in PLAN.md item by item and mark each ✅/❌ with evidence (command + result). Do not claim done on anything not run.

## Step 5 — Review (Sonnet)
Set status `review`. This is the milestone's ONE subagent. Spawn `Agent` `model: "sonnet"`, `subagent_type: "general-purpose"`, report capped at 60 lines:
- general code review of the milestone diff (correctness, Spring/Angular idioms, tests that really assert something);
- **plus**, if any `S+` task exists, apply the ledger-guard checklist (`~/.claude/skills/ledger-guard/references/checklist.md`), translated to Java: `double`/`float` for money, `BigDecimal` built from double, missing `RoundingMode`, missing `FOR UPDATE`/`@Version`, lock order, idempotency enforced only in app code, mutable postings, `Math.random()` instead of seeded RNG.
It reports findings with severity; it does not edit. You fix critical/major findings inline, then re-run Step 4. One review round; leftovers go to "Known issues" in the learning notes.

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
