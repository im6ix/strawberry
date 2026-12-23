# Multi-Agent Phase 4 — Strawberry Supervisor & Spawning

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (runtime/threads), Phase 3 (approvals)
Status: Not started

## Workspace & merge workflow (mandatory)

- Work only in a dedicated git worktree on its own branch, never in the main checkout.
- Branch: `phase-4-supervisor-and-spawning`. Worktree path: `.worktrees/phase-4-supervisor-and-spawning` (`.worktrees/` is git-ignored).
- Start only from a clean `main` with all previous phases already merged. If `main` has uncommitted changes or Phases 1–3 are not merged, stop and report instead of creating the worktree.
- From the main repo root create the worktree: `git worktree add .worktrees/phase-4-supervisor-and-spawning -b phase-4-supervisor-and-spawning main`. Then work only inside it.
- Confirm the baseline tests pass in the new worktree before editing (`./gradlew :app:testDebugUnitTest --console=plain`).
- Do all reading, edits, builds, tests, and commits inside this worktree. Do not edit the design spec or plan files.
- Keep changes strictly to this phase's scope (see "Not in this phase"). Commit on the phase branch when implementation and tests pass; do not merge yet.
- Run a fresh read-only audit session in the worktree using the standard post-implementation audit prompt against this phase plan and diff. Fix findings in the same branch and re-audit; merge only after the audit passes with no blocking issues.
- After the audit passes: from the main checkout confirm `main` is clean, merge the phase branch into `main`, run the full test suite on merged `main`, then remove the worktree (`git worktree remove .worktrees/phase-4-supervisor-and-spawning`) and delete the merged branch (`git branch -d phase-4-supervisor-and-spawning`).
- If the audit fails or is unfinished, leave the worktree/branch in place, do not merge, and do not start the next phase. Never continue a later phase in this worktree; the next phase begins from its own fresh worktree off updated `main`.

## Output

Strawberry behaves as the supervisor and can create new specialist agents on request, without becoming a bottleneck:

- Strawberry knows it is the supervisor, sees the full team directory, and can assign jobs to existing agents.
- In its default chat, when the user describes an ongoing or specialist need (e.g. “this is my uni website, check it daily, send me a message and add what's important to the calendar”), Strawberry recognizes that a new agent is needed and calls `spawn_agent` with proposed name, avatar, description, private instructions, and the initial job extracted from the request.
- The user sees a one-tap approval card showing the proposed helper and its job. On approval the helper is created, gets its own main thread, and the initial task is assigned in that thread; Strawberry gets a short “created and assigned” result and tells the user where the helper lives. On cancel nothing is created and the task stops.
- If a suitable agent already exists, Strawberry can delegate to it in its current thread instead of creating another.
- Any agent can spawn a helper through the same `spawn_agent` tool, always approval-gated per attempt (no always-allow grant). Spawned agents record who created them.
- Agents remain independent: ordinary agent-to-agent talk and delegation never route through Strawberry, and Strawberry is only involved when the user talks to it, it is in the group, or it runs its sweep.

## What to do

- Add the `spawn_agent` tool with the proposed name/avatar/description/instructions/task payload and wire it to the approval flow.
- On approval, create the agent (reusing the creation flow), create its main thread, post/assign the initial job there, and start its run; return a concise result to the spawning agent.
- Update Strawberry's prompt/persona with supervisor awareness and instructions for recognizing lazy/specialist requests, spawning when needed, or delegating to an existing suitable agent.
- Make the default chat's approval card present the proposed agent clearly (Create / Cancel).
- Ensure spawned helpers become normal agents visible in the team directory and manageable like any other.
- Keep user-created `+` agents un-gated and unchanged.

## Not in this phase

Memory sweep (Phase 5); agent-owned schedules/calendar tools (Phase 6 — the spawn card can mention the job, but the new agent sets up schedules/calendar later); full agent management screens.

## Done when

Told in Strawberry's default chat to check a university site daily and add important updates to the calendar, Strawberry proposes a new `University` agent with sensible auto fields and job instructions; approving creates the agent, its main thread, and its first task; cancelling leaves nothing behind; and an agent can request a helper through the same approval card.
