---
name: start-milestone
description: Start the next (or a named) milestone of the Bank Run Simulator safely — runs environment preflight (disk space on C:/D:, JDK 21, Docker, DB port 5433, git state), creates the milestone branch, shows the user what the milestone will build and teach, then hands off to the run-milestone skill for planning and delegated execution. Use when the user says "/start-milestone", "ابدأ الـ milestone", "ابدأ M1", "start M2", "نبدأ المرحلة الجاية", or wants to begin work on a milestone.
argument-hint: "[M1|M2|...]  (default: next not-done milestone in STATUS.md)"
---

# Start Milestone

The entry point for every milestone. It catches the environment problems that have already bitten this project (full C: drive, JDK 17 default, port 5432 taken by another project, Docker down) *before* any subagent starts. Then it hands control to `run-milestone`.

Reply in Egyptian Arabic with English technical terms.

## Step 1 — Preflight
Run:
```bash
bash .claude/skills/start-milestone/scripts/preflight.sh
```
- **FAIL lines block the start.** Explain each in one line, together with the fix:
  - Docker down: start Docker Desktop.
  - C: under 1GB: free space.
  - Port taken: set `POSTGRES_PORT`.
- Fix it yourself only when the fix is safe and inside the repo. Anything on the user's machine (freeing disk space, starting apps, stopping another project's container) is the user's call. Ask, then re-run preflight.
- **WARN lines do not block.**
  - Uncommitted changes: show `git status --short` and ask whether to commit them first, then continue on their answer.
  - No remote: mention it once.

## Step 2 — Pick the milestone
- Target is the argument if one was given (e.g. `M2`); otherwise it is the "next milestone" line from preflight.
- If the target is not the first not-done row, say so: milestones build on each other. Continue only if the user confirms.
- If the target is already `in_progress` or `review`, this is a **resume**. Skip Step 3's branch creation if the branch exists, and tell the user it is a resume.

## Step 3 — Branch
One branch per milestone keeps `main` green and gives one PR per milestone, which looks good on GitHub and LinkedIn.
```bash
git switch main && git switch -c milestone/<id>-<short-slug>   # e.g. milestone/m1-ledger
```
- If the branch already exists, run `git switch` to it.
- If git is not clean and the user chose not to commit, stop here and ask.

## Step 4 — Brief the user (short)
From `docs/PLAN.md`, show the milestone's:
- **Goal** (1 line)
- **Deliverables** (bullets)
- **DoD** (bullets)
- **What you'll learn** (the "هتتعلم" line)
- **Models:** planning by Opus (effort medium); `[H]` tasks by Haiku; `[S]`/`[S+]` tasks by Sonnet; review by Sonnet, plus `ledger-guard` if there are `[S+]` tasks.

Max ~15 lines. Do not wait for approval. The user started the milestone, so that is the go-ahead.

## Step 5 — Hand off
Invoke the `run-milestone` skill with the milestone id as its argument (Skill tool, `skill: "run-milestone"`, `args: "<id>"`). Follow it from its Step 1 through Step 7: plan → delegate → verify → review → learning notes → close.

## Step 6 — After run-milestone closes
- Offer the commit on the milestone branch (`feat(<id>): ...` plus the Co-Authored-By line). Commit only on the user's yes.
- If a remote exists, offer to push and open a PR into `main`. Pushing and opening the PR also need the user's yes.
- Remind the user to read `docs/learning/<id>.md`, and name the next milestone.

## Rules
- Every backend command uses the env snippet from `CLAUDE.md` §3 (JDK 21, everything on D:).
- Never stop, remove or reconfigure containers that are not this project's (e.g. `kusoor-db`).
- Never push, merge or force anything without the user's explicit yes.
