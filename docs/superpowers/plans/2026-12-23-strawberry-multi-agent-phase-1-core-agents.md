# Multi-Agent Phase 1 — Core Agents & Subagents

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: nothing (first phase)
Status: Not started

## Workspace & merge workflow (mandatory)

- Work only in a dedicated git worktree on its own branch, never in the main checkout.
- Branch: `phase-1-core-agents`. Worktree path: `.worktrees/phase-1-core-agents` (`.worktrees/` is git-ignored).
- Start only from a clean `main` with all previous phases already merged (for Phase 1, a clean `main`). If `main` has uncommitted changes or the previous phase is not merged, stop and report instead of creating the worktree.
- From the main repo root create the worktree: `git worktree add .worktrees/phase-1-core-agents -b phase-1-core-agents main`. Then work only inside it.
- Confirm the baseline tests pass in the new worktree before editing (`./gradlew :app:testDebugUnitTest --console=plain`).
- Do all reading, edits, builds, tests, and commits inside this worktree. Do not edit the design spec or plan files.
- Keep changes strictly to this phase's scope (see "Not in this phase"). Commit on the phase branch when implementation and tests pass; do not merge yet.
- Run a fresh read-only audit session in the worktree using the standard post-implementation audit prompt against this phase plan and diff. Fix findings in the same branch and re-audit; merge only after the audit passes with no blocking issues.
- After the audit passes: from the main checkout confirm `main` is clean, merge the phase branch into `main`, run the full test suite on merged `main`, then remove the worktree (`git worktree remove .worktrees/phase-1-core-agents`) and delete the merged branch (`git branch -d phase-1-core-agents`).
- If the audit fails or is unfinished, leave the worktree/branch in place, do not merge, and do not start the next phase. Never continue a later phase in this worktree; the next phase begins from its own fresh worktree off updated `main`.

## Output

The app becomes an agents app at its core:

- Strawberry exists from first launch as a permanent supervisor agent with a main thread; it is the default chat. Old chats appear as its threads, and existing schedules keep working.
- Agents are persistent records with auto-derived name, avatar, public description, private instructions, and optional model. Tapping `+` starts a new agent from the user's first message; the app derives those fields (with a safe deterministic fallback if derivation fails), creates the agent's main thread, and runs the request.
- Every agent has a main thread. A `New chat` action inside a direct agent chat creates another thread for the same agent — same identity, separate transcript.
- You can talk to any agent in direct threads; every agent message is attributed to the speaking agent.
- Every agent prompt includes a team directory (other agents' names and descriptions) and knows it can hand work to another agent with a visible `@mention` (delegation tool). In direct chats any teammate can be pulled in; in group chats only members can be mentioned or delegated to.
- Group chats can be created from Home by choosing member agents. A message without a mention is auto-routed to one member; explicit `@mentions` run those members in order. A delegated agent runs with its own identity/instructions and its final answer returns to the delegating agent, which then finishes.
- A turn chain handles one user message at a time with limits: maximum delegation depth, maximum agent turns per message, refusal of repeated identical delegation, and Stop cancels the whole chain.
- Existing web tools (search, visit, find on page, interact, CAPTCHA assist), attachments/edit/delete, and schedule tools continue to work.

## What to do

- Add the agent model and store, seed the permanent Strawberry supervisor, and create/ensure its main thread on app start.
- Move storage from chats to threads + messages + thread membership while migrating all existing chats, messages, and assistant attribution to Strawberry; keep schedule targets pointing at the migrated threads.
- Build per-agent prompt assembly: identity, public description, private instructions, supervisor note where applicable, team directory, the existing tone/browsing/schedule guidance, and delegation instructions.
- Build the create-agent-from-first-message flow (auto-derived name/description/avatar/instructions, fallback on failure) and create the main thread with the agent.
- Build the turn-chain runtime: save the user message, pick target agents (direct owner; group `@mentions` or auto-router), run each agent with its own prompt and thread transcript, support delegation via a tool that posts the visible `@mention` message and returns the target's answer to the caller, save every agent message with its sender, and enforce depth/turn/loop limits and cancellation.
- Add a cheap hidden group auto-router that picks one member from the message and member descriptions; when it cannot pick, save a short notice asking for an `@mention` instead of running an agent.
- Add group thread creation and membership, plus a minimal Home dialog to choose agents for a new group.
- Update the minimal functional UI: Home lists threads with `+` creating a new agent and group creation; chat header shows the agent or group; speaker labels appear when more than one agent speaks; direct chats get the `New chat` action.
- Keep existing schedule/background behavior compatible and attribute scheduled messages to the owning agent.
- Adapt existing tests and fixtures to the thread/agent world so the full suite passes.

## Not in this phase

Shared or per-agent memory, `remember`, learning notes or sweeps; context budgeting, compaction or recall tools; approvals, `ask_user`, permission gates or `spawn_agent`; Strawberry's lazy spawn behavior; agent-owned schedules or background orchestration; calendar tools; full visual polish, memory screens, or agent-management screens.

## Done when

The app launches to a working Strawberry default chat, old chats and schedules still work, `+` creates an agent from one message, direct and group chats work with routing and visible delegation, an agent can delegate to a teammate and receive the answer back, and the existing suite passes.
