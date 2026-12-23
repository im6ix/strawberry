# Multi-Agent Phase 4 — Strawberry Supervisor & Spawning

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (runtime/threads), Phase 3 (approvals)
Status: Not started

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
