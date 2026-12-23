# Multi-Agent Phase 6 — Schedules, Background & Calendar

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (runtime), Phase 3 (approvals/checkpoints), Phase 5 (agent memory injection)
Status: Not started

## Workspace & merge workflow (mandatory)

- Work only in a dedicated git worktree on its own branch, never in the main checkout.
- Branch: `phase-6-schedules-and-calendar`. Worktree path: `.worktrees/phase-6-schedules-and-calendar` (`.worktrees/` is git-ignored).
- Start only from a clean `main` with all previous phases already merged. If `main` has uncommitted changes or Phases 1–5 are not merged, stop and report instead of creating the worktree.
- From the main repo root create the worktree: `git worktree add .worktrees/phase-6-schedules-and-calendar -b phase-6-schedules-and-calendar main`. Then work only inside it.
- Confirm the baseline tests pass in the new worktree before editing (`./gradlew :app:testDebugUnitTest --console=plain`).
- Do all reading, edits, builds, tests, and commits inside this worktree. Do not edit the design spec or plan files.
- Keep changes strictly to this phase's scope (see "Not in this phase"). Commit on the phase branch when implementation and tests pass; do not merge yet.
- Run a fresh read-only audit session in the worktree using the standard post-implementation audit prompt against this phase plan and diff. Fix findings in the same branch and re-audit; merge only after the audit passes with no blocking issues.
- After the audit passes: from the main checkout confirm `main` is clean, merge the phase branch into `main`, run the full test suite on merged `main`, then remove the worktree (`git worktree remove .worktrees/phase-6-schedules-and-calendar`) and delete the merged branch (`git branch -d phase-6-schedules-and-calendar`).
- If the audit fails or is unfinished, leave the worktree/branch in place, do not merge, and do not start the next phase. Never continue a later phase in this worktree; the next phase begins from its own fresh worktree off updated `main`.

## Output

Agents can own recurring background work and act on the user's calendar:

- Schedules have an owning agent and a target thread. Existing schedules migrate to Strawberry ownership while keeping their target thread. New schedules created by an agent are owned by that agent and target its main thread by default.
- A scheduled run executes as the owning agent: its identity, instructions, memory, model, tools, and limits apply, and it goes through the same turn-chain runtime — it can delegate to other agents and trigger approvals.
- Approvals raised by a background run park it; answering resumes it through WorkManager even if the app was closed; expiry/cancel/thread-deletion cleanup follows Phase 3 rules. Scheduled results post to the target thread and notify per existing report/monitor rules (including NO_REPLY staying quiet).
- Agents get calendar read/write tools backed by Android CalendarContract, with the device calendar permission handled. Reading calendars/events and creating/updating events are gated by `calendar_read` / `calendar_write` approvals (from Phase 3).
- Per-event colors are verified on-device. If the calendar provider ignores event colors, the tool falls back to dedicated color-group calendars (e.g. Exams red, Quizzes green) and reports which mechanism it used.
- Examples work end-to-end: the University agent checks the site on its schedule, reports new items, and the Calendar agent colors exams red and quizzes green per its own memory.

## What to do

- Add schedule ownership (`agent_id`) and target thread to schedule storage; migrate existing schedules to Strawberry + their migrated thread; keep the schedule tools scoped to the calling agent/thread.
- Rework background scheduled execution to run through the agent runtime/turn chain with the owning agent's prompt, memory, tools, and model instead of the legacy single prompt; attribute delivered messages to the owning agent.
- Integrate background runs with approval checkpoints: park on approval, continue via WorkManager when answered, apply expiry/cleanup, and update the background worker wiring/factory to resume continuations.
- Implement calendar read/write tools: list calendars/events, create/update events, runtime permission request flow, `calendar_read`/`calendar_write` gating, provider color-support check, colored-calendar fallback, and clear tool results describing what happened.
- Ensure schedule creation/updates from within agents remain behind `schedule_manage` approval gates and that schedules still follow existing cron/report/monitor semantics.
- Update tests/fixtures for migrated schedules and background runs.

## Not in this phase

OAuth calendar APIs, credential vault, laptop sync; changing schedule report/monitor rules; full visual UI or calendar management screens.

## Done when

Existing schedules still fire and deliver to their threads as Strawberry; an agent can create a schedule for itself; a due schedule runs with that agent's identity/memory, can delegate or hit approvals, parks/resumes from background correctly, and a scheduled check can add color-coded calendar events after permission.
