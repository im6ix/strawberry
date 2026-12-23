# Multi-Agent Phase 5 — Memory & Learning Sweep

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (agents/threads), Phase 2 (prompt assembly/budgeting), Phase 4 (Strawberry supervisor identity)
Status: Not started

## Output

Agents accumulate and share knowledge about the user without asking for memory approvals:

- Two durable memory buckets exist: **shared memory** (facts and preferences about the user, injected into every agent and readable by all) and **per-agent memory** (job knowledge and rules; injected only into that agent and not directly readable by others). Both are lists of concise entries.
- Agents get a `remember(scope, text)` tool that writes immediately with no approval. The agent chooses shared for general user facts/preferences and its own memory for job-specific rules — e.g. “my favorite color is red” → shared; “Calendar: exams red, quizzes green” → Calendar's own memory.
- After every agent run (chat, delegated, or scheduled), a lightweight extraction pass drops learning notes into an inbox (user facts and job learnings, attributed to the agent/thread). The working agent does not rewrite memory mid-task.
- A periodic silent background sweep (default daily, using the existing background scheduling machinery) runs as Strawberry's job: for each agent with pending notes, an internal ask run reviews that agent's memory + notes and returns user learnings for shared memory and job updates for its own memory; each agent's own memory is updated, then Strawberry merges all user learnings with existing shared memory (dedupe, supersede outdated facts, resolve conflicts, drop noise) and writes shared memory.
- Notes are marked consumed only after successful writes; a failed sweep leaves them pending for next time. The sweep never posts a chat message and never asks for approval.
- Memory injection is bounded and kept compact by curation; prompt assembly reserves a memory share so it cannot crowd out the current task.
- Memory is visible and editable by the user (full Memory screen arrives in Phase 7; data/access supports it from this phase).

## What to do

- Add memory entries storage (shared + per-agent, source explicit/sweep, timestamps) and learning-note inbox storage.
- Add the `remember` tool and its scope guidance in prompts, plus memory injection into per-agent prompt assembly within the memory budget.
- Add the post-run learning-note extractor (cheap internal model pass, failure never breaks the run).
- Build the periodic sweep worker: per-agent ask/update pass, Strawberry shared-memory merge pass, transactional consumption of notes, failure retry behavior, and no user-visible messages.
- Use the existing background scheduling/WorkManager infrastructure for the sweep, not a user-visible schedule.
- Make sure agents' private memories stay isolated (other agents only get them by asking the owner via mention).

## Not in this phase

Approval prompts for memory (explicitly never); semantic/vector search (not used); the polished Memory screen (Phase 7); memory-aware calendar behavior beyond the agent's own stored rules.

## Done when

Telling Calendar “exams red, quizzes green” persists in Calendar's memory and shapes its later behavior; telling any agent “my favorite color is red” makes it available to every agent; passive learnings from runs are consolidated by a silent daily Strawberry sweep; no approvals are required; and failed sweeps don't lose pending learnings.
