# Multi-Agent Phase 2 — Context & Recall

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (agents, threads, turn chain)
Status: Not started

## Workspace & merge workflow (mandatory)

- Work only in a dedicated git worktree on its own branch, never in the main checkout.
- Branch: `phase-2-context-and-recall`. Worktree path: `.worktrees/phase-2-context-and-recall` (`.worktrees/` is git-ignored).
- Start only from a clean `main` with all previous phases already merged. If `main` has uncommitted changes or Phase 1 is not merged, stop and report instead of creating the worktree.
- From the main repo root create the worktree: `git worktree add .worktrees/phase-2-context-and-recall -b phase-2-context-and-recall main`. Then work only inside it.
- Confirm the baseline tests pass in the new worktree before editing (`./gradlew :app:testDebugUnitTest --console=plain`).
- Do all reading, edits, builds, tests, and commits inside this worktree. Do not edit the design spec or plan files.
- Keep changes strictly to this phase's scope (see "Not in this phase"). Commit on the phase branch when implementation and tests pass; do not merge yet.
- Run a fresh read-only audit session in the worktree using the standard post-implementation audit prompt against this phase plan and diff. Fix findings in the same branch and re-audit; merge only after the audit passes with no blocking issues.
- After the audit passes: from the main checkout confirm `main` is clean, merge the phase branch into `main`, run the full test suite on merged `main`, then remove the worktree (`git worktree remove .worktrees/phase-2-context-and-recall`) and delete the merged branch (`git branch -d phase-2-context-and-recall`).
- If the audit fails or is unfinished, leave the worktree/branch in place, do not merge, and do not start the next phase. Never continue a later phase in this worktree; the next phase begins from its own fresh worktree off updated `main`.

## Output

Model calls stay inside each model's context window, long threads stay fast and coherent, and agents can look up their own past conversations:

- Prompt assembly is budgeted per run: fixed agent identity + team directory + tool schemas, plus thread summary, verbatim recent messages, and the current message, sized against the running model's context window with room reserved for output and tool calls.
- Each thread keeps a rolling summary with a watermark. When the verbatim tail grows past the threshold (using the smallest context window among the agents who can participate in that thread), older messages are incrementally folded into the summary off the critical path or lazily before the next run. Summary preserves task state, decisions, outcomes, open questions, key links, and speaker identities; recent messages stay verbatim.
- Editing or deleting messages at/before the summary watermark invalidates the summary and recomputes it lazily; raw messages are never deleted by compaction.
- Old images outside the current turn become short placeholders instead of being re-sent as base64.
- Agents have text-based recall tools for threads they own or belong to: search messages and summaries, list threads (title/date/summary snippet), and open a thread (summary + capped recent window). No embeddings or vector search.
- In a new chat with the same agent, asking “what was that quiz about?” makes the agent search/list its threads, open the relevant one, and answer from it.

## What to do

- Build the budgeted prompt assembler and token estimator, using the context window already available from model catalog metadata; keep memory and tool outputs within their budgets.
- Add thread summary and watermark storage; implement the incremental summarizer and compaction trigger (including the smallest-window rule for groups), run it asynchronously or lazily, and handle invalidation on edits/deletes and thread deletion.
- Render multi-agent transcripts with clear speaker labels and replace old history images with placeholders.
- Add the three recall tools, scope them to threads the calling agent owns or is a member of, clip/bound their results and token footprint, and include prompt guidance to use them when the user references earlier conversations.
- Keep all recall deterministic text search (SQLite FTS where available, `LIKE` fallback); do not add embedding models, vector indexes, or semantic search.

## Not in this phase

Durable memory entries, learning notes/sweeps, or `remember`; approvals; spawning; calendar; UI beyond whatever minimal transcript rendering the budget changes require.

## Done when

Long direct and group threads compact into summaries without losing task state, prompts stay within model context budgets, edits/deletes never reuse a stale summary, and an agent in a new thread can find and answer from an earlier thread using the recall tools.
