# Mx — <name> : detailed plan

## Goal
<one paragraph, from PLAN.md>

## Definition of Done
- [ ] <copied from PLAN.md, each item testable>

## Tasks
| ID | Task | Diff | Files (may touch) | Acceptance check | Depends on |
|----|------|------|-------------------|------------------|------------|
| Mx.1 | ... | H | backend/src/main/java/.../Foo.java | `./mvnw -q -Dtest=FooTest test` | — |
| Mx.2 | ... | S+ | ... | ... | Mx.1 |

## Parallel groups
- Group A (parallel): Mx.1, Mx.3   (no shared files)
- Then: Mx.2 → Mx.4

## Risks for this milestone
- <e.g. deadlock if lock order is not fixed>

## Concepts the learning notes must cover
- <e.g. pessimistic vs optimistic locking>
