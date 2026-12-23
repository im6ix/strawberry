# Multi-Agent Phase 2 — Context & Recall

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phase 1 (agents, threads, turn chain)
Status: Not started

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
