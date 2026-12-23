# Multi-Agent Phase 3 — Approvals & Permissions

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (turn chain runtime)
Status: Not started

## Workspace & merge workflow (mandatory)

- Work only in a dedicated git worktree on its own branch, never in the main checkout.
- Branch: `phase-3-approvals`. Worktree path: `.worktrees/phase-3-approvals` (`.worktrees/` is git-ignored).
- Start only from a clean `main` with all previous phases already merged. If `main` has uncommitted changes or Phases 1–2 are not merged, stop and report instead of creating the worktree.
- From the main repo root create the worktree: `git worktree add .worktrees/phase-3-approvals -b phase-3-approvals main`. Then work only inside it.
- Confirm the baseline tests pass in the new worktree before editing (`./gradlew :app:testDebugUnitTest --console=plain`).
- Do all reading, edits, builds, tests, and commits inside this worktree. Do not edit the design spec or plan files.
- Keep changes strictly to this phase's scope (see "Not in this phase"). Commit on the phase branch when implementation and tests pass; do not merge yet.
- Run a fresh read-only audit session in the worktree using the standard post-implementation audit prompt against this phase plan and diff. Fix findings in the same branch and re-audit; merge only after the audit passes with no blocking issues.
- After the audit passes: from the main checkout confirm `main` is clean, merge the phase branch into `main`, run the full test suite on merged `main`, then remove the worktree (`git worktree remove .worktrees/phase-3-approvals`) and delete the merged branch (`git branch -d phase-3-approvals`).
- If the audit fails or is unfinished, leave the worktree/branch in place, do not merge, and do not start the next phase. Never continue a later phase in this worktree; the next phase begins from its own fresh worktree off updated `main`.

## Output

Agents can pause and ask the user before acting, and can wait for permission without draining the battery:

- Approval cards appear in the thread with tappable options and post a notification when the thread is not open. Answering resumes the parked task; choosing Cancel aborts the whole task chain.
- Agents get an `ask_user(question, options[])` tool; options are fixed choices plus an always-present Cancel, and the chosen option is returned to the agent.
- Runtime policy gates block first use per agent of calendar access, calendar writes, and schedule create/update/pause/cancel. The card offers Allow once / Always allow for this agent / Cancel; "Always allow" records a grant per agent+capability. `spawn_agent` is always approval-gated with no always-allow grant (the spawn proposal UI arrives in Phase 4).
- Parked chains are persisted checkpoints. No coroutine, process, timer, wake lock, or polling stays alive while waiting; any thread can have parked work while new messages continue.
- Approvals expire after a configurable default of 24 hours, evaluated lazily and via background cleanup: the parked task is cancelled, a quiet one-line note appears in the thread, and the notification is cleared. Late answers are rejected. Recurring schedules keep their next runs.
- Background/scheduled runs can park on approvals too; answering enqueues continuation work through WorkManager when the app is not in the foreground.

## What to do

- Add persistent approval records and parked-chain checkpoints, with statuses for pending, answered, expired, and cancelled.
- Extend the turn-chain runtime to pause at arbitrary depth, serialize the parked state, and resume with the chosen action as the tool/gate result; make Cancel abort the chain and clean up checkpoints, approvals, and notifications.
- Add the `ask_user` tool and the runtime gate wrapper for sensitive tools, including per-agent capability grants and the "Allow once / Always allow / Cancel" card semantics.
- Add approval card rendering, answer actions, notifications with tap-through, and notification clearing.
- Add expiry handling (lazy + background cleanup) and background continuation enqueueing.
- Prepare the gate list so calendar and schedule capabilities can be used once those tools exist; leave the tools themselves for Phase 6.
- Keep memory writes and ordinary delegation/mentions ungated.

## Not in this phase

Calendar and schedule tools/capability implementations (only the gate mechanism and list); spawn behavior and proposal UX (Phase 4); memory or sweep.

## Done when

An agent can ask a question with options and resume with the answer, sensitive capabilities show a one-time permission card and remember "Always allow" per agent, cancelling stops the task, unanswered approvals expire quietly with no background cost, and background runs can park and resume after the app was closed.
