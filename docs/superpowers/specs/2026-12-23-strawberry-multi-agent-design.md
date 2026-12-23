# Strawberry Multi-Agent — Design

Date: 2026-12-23
Status: Design approved in conversation; awaiting written-spec review

## Goal

Turn Strawberry from a single chatbot with web search into an **agents app**. Agents are the primary persistent objects; chat threads are where you talk to them. You can create agents by telling the app what they should do, talk to each one directly, put chosen agents in group chats where they talk to and assign jobs to each other, and give them memory and background work. A built-in supervisor agent, Strawberry, is the default chat and the team's memory keeper, but routine work never routes through it.

## Core model

- **Agent** — persistent identity: name, avatar, public description, private instructions, model choice, memory, owned threads, permission grants, owned schedules. Auto-derived from the user's first request; editable later.
- **Strawberry** — built-in supervisor agent, seeded on install, undeletable, default chat. Knows it is the higher agent; runs the shared-memory sweep; can spawn agents (with approval). Not a hub or bottleneck.
- **Thread** — a conversation: a direct thread owned by one agent (one main thread + optional user-created extra threads), or a group thread with user-chosen member agents. Agents never create threads themselves.
- **Turn chain** — the runtime's unit of execution for one user message: a stack of agent runs with delegation frames, limits, and checkpointing for approvals.
- **Memory** — two injected buckets: shared (facts and preferences about the user, read by every agent) and per-agent (that agent's job knowledge and rules). Plus per-thread summaries and a searchable archive of each agent's own past threads.
- **Approval** — first-class paused request (agent question, permission gate, or spawn proposal) that suspends a turn chain and resumes it when the user answers.

## Scope

In scope:

- Persistent agents with auto-derived names, descriptions, avatars, and instructions.
- Direct threads per agent (main + user-created extra chats), group threads, and the turn-chain runtime with mentions/delegation, auto-routing, and limits.
- Shared + per-agent memory with explicit writes, passive learning notes, and a Strawberry-run periodic sweep.
- Context budgeting, per-thread rolling compaction, and on-demand history recall tools.
- Approvals: `ask_user`, policy gates with stored grants, spawn approvals, expiry, and checkpoint/resume including background runs.
- Agent-owned schedules with background execution through the existing scheduling machinery.
- Calendar read/write tools (Android CalendarContract).
- Data migration from the current single-agent database and schedules.
- Functional UI behaviors needed to use this (creation flow, new chat per agent, approval cards, memory editing); visual design is deferred.

Out of scope for this design/phase:

- Visual design, layout polish, and final navigation patterns for the new UI.
- Embedding models, vector indexes, or embedding-based RAG. Chat recall is in scope as deterministic text search and thread listing (see History recall).
- AI-generated avatar images (avatars are auto-picked emoji + color; photo/other overrides can come later).
- Per-agent tool enable/disable UI and custom tool configuration.
- Free-form text answers to approvals (fixed options + Cancel only).
- Multi-device sync, laptop coordination, credential vault, or OAuth-connected app integrations.
- Changing existing web browsing behavior, CAPTCHA assist flow, or schedule report/monitor semantics other than making them agent-owned.

## Phased delivery

Implementation is split into separate phase plans under `docs/superpowers/plans/`, built and reviewed one at a time; each phase builds on the previous one. Each phase is implemented in its own git worktree/branch created from up-to-date `main`, passes a read-only audit against its plan, and is merged into `main` only after the audit passes. Each phase has its own plan file and is not mixed with later phases.

1. **Core agents & subagents** — agent records, seeded Strawberry, direct threads, group chats, auto-router, mentions/delegation turn chains, team directory, limits, migration. No memory, compaction, approvals, spawning, schedules rework, or calendar.
2. **Context & recall** — budgeted prompt assembly, rolling thread summaries/compaction, text recall tools (`search_history`, `list_threads`, `open_thread`).
3. **Approvals & permissions** — approval cards/notifications, `ask_user`, policy gates and per-agent grants, checkpointed pause/resume, expiry and background continuation.
4. **Strawberry supervisor & spawning** — supervisor prompt, lazy detection of a needed specialist in the default chat, `spawn_agent` approval flow creating the helper's main thread and initial job.
5. **Memory & learning sweep** — shared and per-agent memory injection, `remember`, passive learning notes, Strawberry's periodic consolidation sweep.
6. **Schedules, background & calendar** — agent-owned schedules through the orchestration runtime, background approvals/resume, calendar read/write tools with permission gating and color fallback.
7. **UI polish & remaining surfaces** — memory view/edit, agent/group management, full visual/accessibility pass. Earlier phases carry only the minimal functional UI they need.

## Agents and identity

Each agent stores:

- `name` — auto-derived from the creation request (e.g. "University"); editable later.
- `avatar` — emoji + palette color auto-picked during creation, editable later; optional image path reserved for a future override.
- `description` — short **public** business card used by the auto-router, the team directory, and other agents when deciding who to mention. Generated during creation; editable later.
- `instructions` — **private** job brief derived from the creation message (what to do, where, what counts as important, when to report). Injected into its own prompt only; editable later.
- `model_id` — nullable override; null uses the global default model.
- `is_supervisor` — true only for Strawberry.
- `created_by_agent_id` — nullable provenance (null for user-created agents, creator id for spawned helpers).
- `created_at`, `updated_at`.

Creation flows:

1. **User-created:** the user taps "+" on the main chats page and sends the first message describing what the agent should do. A creation pass (LLM call) derives name, avatar, description, and instructions from that message. No approval is needed. The agent and its main thread are created and the first message runs as its initial job.
2. **Agent-spawned:** an agent calls `spawn_agent` (see Approvals). The runtime shows a one-tap approval card with the proposed name, avatar, description, and job. On approval the agent and its main thread are created and the task is assigned there. On cancel nothing is created.

Every agent gets the full default toolset (see Tools). Sensitive tools are gated at call time by capability approvals, not by tool checkboxes. Per-agent grants are created through "Always allow for {agent}" approval answers.

Deletion/archival lifecycle details are deferred with the UI. Data rules: Strawberry cannot be deleted; deleting another agent cancels its schedules, pending approvals, checkpoints, and grants, and removes/hides its threads; this behavior must be implemented in the store layer when agent management lands.

## Threads and thread creation rules

- **Direct thread:** belongs to exactly one agent (`kind = direct`, owner agent). Every agent has exactly one **main thread**, created with the agent. The main thread is the agent's default home: the initial job runs there, new schedules target it by default, and it is the default destination for agent-level system messages. Approval continuations resume in the thread where the approval was asked. Users can create extra direct threads with the same agent via a "New chat" action inside that agent; these share identity, memory, model, and permissions but have their own transcript and summary.
- **Group thread:** created by the user with a chosen set of member agents (`kind = group`). Members can be added/removed by the user. Group threads have a user-set or auto-generated title.
- **Agents never create threads.** Spawning a new agent creates that new agent's main thread. Delegation/mentions never create threads; delegated agents participate inside the existing thread.
- **Membership and access:** direct threads are accessible only to their owning agent. Group threads are accessible to current member agents. Removing a member ends its access (including recall access) to that thread.
- **Messages:** persisted per thread with order, sender (user or agent id), content, and existing attachment fields. Tool calls and tool results are not persisted as thread messages. Approval requests and answers appear inline in the thread at their point in the conversation, and are included in model context and summaries. Editing/deleting messages keeps existing chat behavior (edit removes the message and everything after it).

Thread titles: derived from the first user message unless set (group title can be auto-suggested from the user's request or member names).

## Context management

Today the app sends the full stored transcript on every run. The multi-agent runtime replaces that with a budgeted assembly on every model call.

### Run context assembly

For each agent run (including delegated runs, scheduled runs, and internal runs):

1. **Fixed per-agent prompt:** identity (name, description, private instructions, supervisor note if applicable), team directory (every agent's name + short description + supervisor tag), shared memory entries, own memory entries, current date/time and timezone, tool-use instructions, and tool schemas.
2. **Thread context:** the thread's rolling summary (older compacted conversation) plus the verbatim messages after the summary watermark, plus the current user message or delegated task.
3. **Within-run tool loop:** tool results (web pages, searches, history recall, calendar, schedules, approvals) live only inside that run and are clipped/token-capped per tool. Only the agent's final visible message is appended to the thread transcript.

Token budgeting:

- Usable budget = `ModelCatalog.contextWindow(modelId)` minus a reserve of 25–30% for the model's output and tool-call turns. All prompt sections (system, memory, summary, tail, tool schemas) count against it.
- Estimate tokens with a safety-margined estimator (approximate characters/token plus per-image cost) and leave headroom; never rely on exact tokenizer parity.
- The verbatim tail is filled newest-first while it fits after fixed prompt, memory, summary, and current message. Old images outside the current turn are represented as a short `[image]` placeholder rather than re-sent as base64.
- Image and memory sizes are part of the budget. Memory injection is bounded: the sweeper keeps memories compact, and the runtime enforces a memory token share so injected memory cannot crowd out the current task.
- Model context windows come from the gateway metadata already parsed by `ModelCatalog`; unknown models use the existing conservative default.

### Compaction

Each thread stores a `summary` (nullable text) and `summary_through_message_id` (watermark).

- **Trigger:** compact when the verbatim tail after the watermark exceeds roughly 50–60% of the usable window for the thread's effective model. For direct threads that is the owner agent's model; for group threads, use the smallest context window among current member agents so every member can fit summary + tail. Model changes or new smaller group members are handled lazily on the next run.
- **Operation:** take the oldest chunk of uncompacted messages (always leaving the newest messages verbatim), and run one incremental summarization call: `old summary + chunk transcript with speaker labels → new summary`. Store the new summary and watermark atomically. The call is a thread-level summarization pass (default/cheap internal model), runs asynchronously off the critical path after a turn, or lazily right before the next run if it has not completed. If summarization fails, the old summary/watermark stay unchanged and the next run retries.
- **What the summary preserves:** task state, decisions, outcomes, open questions, pending approvals and their answers, key links, user instructions not yet captured as memory, and in groups who said what. Chit-chat and tool chatter are dropped.
- **What stays verbatim:** the recent portion of the thread within the budget (target roughly the newest 25–30% of the usable window), plus the current turn.
- **Raw messages are never deleted by compaction.** They remain in SQLite for UI history and recall. Compaction only changes what is sent to the model.
- **Invalidation:** if messages at or before the watermark are edited/deleted, discard the summary/watermark and recompute lazily from the remaining messages; never reuse a stale summary. Deleting a thread removes its summary, pending approvals, and checkpoints.
- **Summary vs memory:** a summary is thread-local conversation state and is rewritten freely; it is never treated as durable memory and never triggers memory writes. Memory is shared/agent-scoped and swept separately.

### Prompt representation of multi-agent transcripts

The context builder renders the thread with speaker labels: user messages as user turns; other agents' messages labeled with their agent name; the running agent's own earlier messages as its assistant turns; approval cards as their question and chosen option/cancel outcome. Delegated tasks are represented as the delegating agent's visible @mention message plus the task instruction, and the delegated agent's final answer is returned to the delegator as the `delegate` tool result.

### History recall

Agents get three deterministic tools to answer questions about their own past conversations without bloating context. No embedding model, vector index, or semantic search is involved.

- `search_history(query)` — text search (SQLite FTS where available, `LIKE` fallback) over messages and thread summaries in threads the calling agent owns (direct) or is currently a member of (group). Returns a small number of hits with thread id, title, date, and short matching snippets.
- `list_threads()` — lists the agent's owned direct threads and group threads it belongs to, newest activity first, with title, last-activity date, and a short summary snippet (never the full transcript). This lets the agent find a thread even when the user's wording does not match keywords in it.
- `open_thread(thread_id)` — returns that thread's title, summary (if any), and a capped window of recent messages within a fixed token limit (for an owned/member thread only).

The agent prompt tells it to use these tools whenever the user refers to something from an earlier conversation that is not in the current thread (e.g. "what is that quiz about?" in a new chat): search first, fall back to listing recent threads, then open the matching thread.

Recall results are clipped and budgeted like any other tool result and exist only for that run. Another agent's private direct threads are never searchable. If a thread is deleted or the agent loses membership, it disappears from recall.

## Orchestration

### Entry and routing

- **Direct thread:** a user message starts a turn chain for the thread's owner agent.
- **Group thread:** explicit `@Name` mentions of member agents in the user message bypass routing and run those agents in mention order. Without mentions, a hidden **auto-router** (one cheap LLM call, not Strawberry) receives the user message, recent thread context, and current member directory (name + description), and returns one member agent to act first. The router is not a chat participant and posts no message. If the router fails or returns an invalid member, the runtime posts a short system notice asking the user to @mention someone; no agent runs. The chosen agent may then delegate to other members.
- **Strawberry's default chat:** ordinary messages run Strawberry directly; no router. Strawberry uses its supervisor behavior to spawn/delegate when appropriate (below).

### Turn chain and delegation

A turn chain executes one user message at a time per thread:

- Each frame is an agent run with its own prompt, model, tool loop, and checkpointable state.
- The chain is a stack of frames plus counters (total agent turns, delegation depth, visited agent/task signatures for loop detection).
- **Delegation/mention:** an agent calls `delegate(agent, task)`. The runtime posts a visible message from the delegating agent containing the @mention and task, then pushes a frame for the target agent in the same thread. The target runs with its own prompt + shared memory + own memory + current thread context, and its final message becomes the `delegate` tool result returned to the delegating agent, which resumes its run. Messages from both agents are visible in the thread in order.
- **Target rules:** in a group thread the target must be a current member. In a direct thread any teammate agent may be pulled in for that turn as a temporary participant; it does not become a thread member. Strawberry is a valid target like any agent.
- **Multiple user mentions:** each mentioned member runs as its own sequential turn chain in order, seeing messages produced by the previous ones.
- **Delegated agent approvals:** if a delegated agent triggers an approval, the entire chain (all frames) is checkpointed and parked; answering resumes the stack from where it paused. Cancel aborts the whole chain.
- **Limits:** default maximum delegation depth 3 and maximum 8 agent turns per user message (constants tunable in one place). The existing per-run tool-call cap (60) stays. Hitting the turn cap ends the chain with a brief notice; hitting the delegation depth returns a tool error to the caller so it can finish with what it has. Repeated identical `(agent, task)` delegation in one chain is refused with a tool error.
- **Stop/cancel:** stopping a running chain aborts all active work, marks the chain cancelled, and cancels any pending approvals created by it.
- **Concurrency:** one active (executing) chain per thread at a time; while one is active the composer's stop control behaves like today. A pending approval parks its chain and frees the thread; new user messages can start new chains, and the resumed continuation is queued after any active chain on that thread and sees messages added since the checkpoint. A thread deletion cancels parked chains/approvals for that thread.

## Strawberry supervisor

Strawberry is a seeded agent row with `is_supervisor = true`, a fixed built-in main thread, and a prompt that states it is the supervisor / higher agent:

- It sees the team directory (all agents and descriptions), can assign jobs via delegation, and can create agents via `spawn_agent` (always approval-gated, showing the proposed agent).
- It is the user's default chat. In that chat it can answer directly with its normal tools. When the user describes an ongoing/monitoring job or specialist need ("this is my uni website, check it daily, message me, add important things to the calendar"), Strawberry recognizes that a dedicated agent is appropriate and calls `spawn_agent` with a proposed name, description, avatar, private instructions, and initial task derived from the request. On approval the helper is created with its own main thread, the task is assigned there, and Strawberry gets "created and assigned" back and tells the user where the helper lives. If a suitable agent already exists, Strawberry can delegate to it in its current thread instead.
- It runs the periodic memory sweep (see Memory) as an internal background job.
- **Not a hub:** agents never depend on Strawberry, are not required to report to it, and do not route messages, delegation, or approvals through it. It is a regular delegation target only when explicitly involved by the user, group membership, or its own chat.

## Memory

Two durable buckets, stored as individual entries (id, scope, agent id, text, timestamps, source):

- **Shared memory** — general facts and preferences about the user (name, timezone, favorite color, courses, recurring accounts/habits). Injected into every agent's prompt; readable by all; written by explicit `remember(scope=shared)` or by the sweep.
- **Per-agent memory** — job knowledge and rules for one agent (e.g. Calendar: exams red, quizzes green; portal URL; what counts as important). Injected only into its owner's prompt; never injected into or directly readable by other agents. Another agent gets this knowledge only by mentioning/asking the owner. Written by explicit `remember(scope=agent)` or by the sweep.

### Explicit writes

- Tool `remember(scope, text)` with `scope ∈ {shared, agent}`. The agent infers scope from what the user said: general user facts/preferences → shared; rules or knowledge about how this agent does its job → its own memory. The prompt documents this rule.
- Writes are immediate and need no approval. Duplicate identical entries are avoided; otherwise new entries are appended and reconciled by the next sweep.
- User can view/edit/delete entries in a Memory screen later (no approval flow for memory).

### Passive learnings

- After every agent run (chat, delegated, or scheduled), a lightweight extraction pass reads that run's transcript and writes zero or more **learning notes** to an inbox table: text, attributed agent id, source thread id, created time, consumed time (null until swept). Notes cover durable user facts and job learnings the agent observed while working. The working agent does not rewrite memory mid-task; it only produces notes.
- Extraction failure never fails the agent run; notes are simply missed and can be re-learned later.

### Periodic sweep (Strawberry)

- Internal background job scheduled through the existing WorkManager background scheduling machinery; default cadence daily; silent, not a chat message, not a user-editable schedule. It does not hold the app awake and runs under normal WorkManager constraints.
- For each agent that has unconsumed notes: an internal ask run provides that agent's name/description, current memory entries, and pending notes, and returns (a) durable user learnings for the shared bucket and (b) job learnings/updates for its own memory.
- Each agent's own memory is reconciled/updated from its job learnings (merge duplicates, replace outdated facts, discard noise).
- Strawberry then reconciles shared memory: current shared entries + all agents' user learnings (including Strawberry's own) → cleaned shared entries with duplicates merged, superseded facts replaced, contradictions resolved, noise dropped. The result is written back as shared entries and injected into all agents going forward.
- Notes are marked consumed only after successful writes; a failed sweep leaves them pending for the next run. The sweep posts no chat messages and never asks for approval.
- Sweep keeps memory compact: entries are merged/superseded so injected memory stays small and within its context budget.

## Approvals and permissions

An approval is a persisted row: thread id, requesting agent id, kind, question/payload, options, status (`pending`, `answered`, `expired`, `cancelled`), created time, expiry time, answer/time. On creation the active turn chain is checkpointed and parked (no coroutine, process, timer, or wake lock stays alive), an approval card appears in the thread, and a notification is posted when the thread is not visibly open.

Answering resumes the parked chain: the chosen option becomes the tool result (or gate outcome) and the agent continues from the checkpoint. Options always include a Cancel action (appended by the runtime if the agent did not include one); choosing Cancel aborts the entire turn chain. Allow-once options resume only that call; an "Always allow for {agent}" option records a grant and resumes.

### Kinds

1. **`ask_user` tool** — `ask_user(question, options[])`. Options are fixed choices (recommended 2–6; runtime appends Cancel). Used for decisions, missing details, or consent the model chooses to request. Answers return the chosen option label.
2. **Policy gates** — enforced by the runtime before executing gated capabilities, regardless of whether the agent asked:
   - `calendar_read` — reading calendars/events.
   - `calendar_write` — creating/updating/deleting events.
   - `schedule_manage` — creating, updating, pausing, or cancelling schedules (listing its own schedules is allowed ungated).
   - `spawn_agent` — always approval-gated per call; no persistent grant (each proposed helper is shown explicitly).
   Gate cards offer **Allow once / Always allow for {agent} / Cancel** for capability gates. Grants are stored per agent + capability. Agents cannot bypass a gate.

### Expiry and background behavior

- Default TTL: 24 hours, configurable in settings. Pending approvals are data only; there is no per-approval timer, wake lock, or polling. Expiry is enforced lazily when approvals are read/app opens/continuations run, plus cleanup from the background scheduler.
- Expired approvals become `expired`; their parked chain is cancelled; a quiet one-line note appears in the thread; the notification is cleared. Late answers to expired approvals are rejected. A recurring schedule whose run expired is unaffected — its next scheduled run proceeds normally.
- Approvals triggered during background/scheduled runs park the same way. When answered, the continuation is enqueued (WorkManager if the app is not foreground) and resumes from the checkpoint. If the thread or agent was deleted or the approval expired meanwhile, the continuation is dropped with the same cleanup.
- Answer notifications tap through to the thread/approval; foreground UI updates via the existing change events.

## Schedules and background work

The schedules system (cron/report/monitor/baseline/notifications) stays and becomes agent-aware:

- `schedules` gain `agent_id` (owner) and `thread_id` (target). New schedules created by an agent are owned by that agent and target its main thread by default. Existing schedules migrate to Strawberry ownership and keep posting to their migrated original chat thread.
- A scheduled run executes through the same turn-chain runtime as an agent's own background run: the owner agent's identity, instructions, memory, model, tools, and limits apply; it can delegate or trigger approvals, parking/resuming exactly like foreground runs.
- Result delivery and notification behavior stay as today (report always posts; monitor posts only on meaningful change; `NO_REPLY` stays quiet). A background run that cannot proceed (approval expired, CAPTCHA) reports briefly or stays quiet per existing schedule rules; existing human-assist handoff behavior for foreground browsing remains.
- Schedule creation/update/pause/cancel by an agent requires the `schedule_manage` gate. The internal memory sweep is scheduled through the same background scheduling infrastructure but is not stored as a user-visible schedule and has no approval gate.

## Tools

Existing tools stay, scoped per agent:

- Web: `web_search`, `visit`, `find_on_page`, `interact`, plus the human-assist flow for CAPTCHAs.
- Schedules: create, list, update, pause, cancel (mutations gated by `schedule_manage`).

New tools:

- `remember(scope, text)` — explicit memory write.
- `delegate(agent, task)` — visible @mention and delegated run in the same thread (rules under Orchestration).
- `ask_user(question, options[])` — approval-card question (always Cancel available).
- `spawn_agent(proposed name/avatar/description/instructions, task)` — approval-gated agent creation; returns once the new agent's main thread has the task assigned.
- `search_history(query)`, `list_threads()`, `open_thread(thread_id)` — own-thread recall (rules under Context management).
- Calendar tools — list calendars/events, create/update events (read/write gated by `calendar_read`/`calendar_write`). Uses Android CalendarContract with existing runtime calendar permission handling. Per-event colors are provider-dependent: verify writable color support on the device during planning; if the provider ignores per-event colors, fall back to dedicated color-group calendars (e.g. Exams red, Quizzes green) and report which mechanism was used in the tool result.

Team directory and memory are prompt context, not tools. The auto-router and summarizer are internal runtime calls, not agent tools.

## Data model and migration

SQLite additions (implemented in the existing store layer with a schema migration):

- `agents` — id, name, description, instructions, avatar emoji/color, avatar path (nullable), model_id (nullable), is_supervisor, created_by_agent_id (nullable), created_at, updated_at.
- `threads` — id, kind (`direct`/`group`), title, owner_agent_id (nullable, direct only), is_main (direct only), summary (nullable), summary_through_message_id (nullable), created_at, updated_at.
- `thread_members` — thread_id, agent_id (group membership).
- `messages` — existing content/attachments extended with thread id and nullable sender agent id; role distinguishes user vs agent messages. Existing chat messages migrate into Strawberry-owned direct threads with sender = Strawberry.
- `memories` — id, scope (`shared`/`agent`), agent_id (nullable), text, source (`explicit`/`sweep`), created_at, updated_at.
- `learning_notes` — id, agent_id, thread_id (nullable), text, created_at, consumed_at (nullable).
- `approvals` — id, thread_id, requesting_agent_id, kind, payload/question, options JSON, status, created_at, expires_at, answered_at, answer; plus ordering link so cards appear at the right point in the thread.
- `run_checkpoints` — id, thread_id, approval_id/chain id, serialized parked chain state, status, created_at, expires_at; deleted or marked done after resume/cancel/expire.
- `grants` — id, agent_id, capability, created_at (unique per agent + capability).
- `schedules` — add agent_id, thread_id; existing rows mapped to Strawberry and their migrated chat thread.

Migration steps:

1. Seed Strawberry (supervisor agent, fixed built-in identity) with a new empty main direct thread.
2. Convert each existing `chats` row into a direct thread owned by Strawberry (non-main) preserving messages, attachments, and ordering; old assistant messages attributed to Strawberry.
3. Map existing schedules to Strawberry ownership and their migrated thread.
4. Preserve global default model and other preferences; agents default to no override.
5. Old single-agent system prompt is replaced by the Strawberry supervisor prompt.

## Components

To keep units small and testable:

- **Stores** — `AgentStore` (agents, directory, grants), conversation store (threads/members/messages/summaries, migration, recall search), `MemoryStore` (entries + learning notes + sweep updates), `ApprovalStore` (approvals + checkpoints). Each owns its SQLite tables and provides plain suspend/transactional methods; no Android UI dependencies.
- **Context builder / token budget** — pure functions assembling the prompt sections for an agent run, estimating tokens, fitting tail/memory, and deciding compaction need. Deterministic and unit-testable without Android.
- **Thread compactor** — incremental summarization pass over thread messages; engine-agnostic via `ChatModel`.
- **Auto-router** — single hidden model call selecting a group member from descriptions; isolated and fakeable.
- **Turn-chain runner / orchestrator** — executes user message → frames → delegation → tools → approvals/checkpoints → results; owns limits, loop detection, cancellation, thread serialization. The core unit under scripted-model tests.
- **Memory sweeper** — background job: per-agent ask runs + Strawberry merge run; transactional note consumption.
- **Background integration** — extend `ScheduledRunExecutor`/worker wiring to run agent-owned schedules through the orchestrator and to resume parked chains; internal sweep uses its own Worker.
- **Tools** — new tools registered per run with runtime policy checks; calendar/schedule/spawn tools wrap the stores and approval gates.
- **UI (functional, visual design deferred later)** — model layer exposes agents, threads with speaker labels, approval cards/actions, memory entries editing, creation flow, new-chat-per-agent action, group creation.

## Error handling and edge cases

- Model/network failure in an agent run: existing chat error behavior; in a delegated frame, return an error tool result to the delegator so it can report or retry; in a scheduled run, existing brief failure reporting rules apply.
- Cancel/Stop aborts all frames of the chain; parked approvals from that chain become cancelled and checkpoints are cleaned up.
- Summarizer/router/sweep failures degrade gracefully (unchanged summary, mention prompt fallback, notes stay pending) without failing user-visible runs.
- Approval expiry/busy thread/thread deletion rules as described in Approvals and Orchestration.
- No stale checkpoint may resume into a deleted thread/agent; cleanup validates ownership and status transactionally.
- Token budget overflow during a run is handled by clipping/summarizing oldest tool results within that run, never by dropping the system prompt or current task.

## Testing strategy

Follow the repo's existing patterns: Kotlin/JVM tests with scripted `ChatModel` adapters, Robolectric for Android components, in-memory/temp SQLite for stores, Compose UI tests for functional UI later, WorkManager test harness where workers are involved, and injected clocks.

Key test areas:

- Store migrations from the current schema (chats/messages/schedules → Strawberry threads + schedules).
- Context assembly and token budget: fixed sections, memory injection, tail fitting, images-as-placeholders, compaction trigger incl. smallest-group-model rule, watermark invalidation on edit/delete.
- Orchestration: direct run, user @mention ordering, router success/invalid fallback, delegation visibility and tool result return, nested delegation limits/loop refusal, temp participant rules in direct vs group, summary/context rendering with speaker labels, stop cancels chain.
- Approvals: ask_user card/options/cancel, policy gates and grants, spawn approval (create vs cancel), expiry laziness and late-answer rejection, checkpoint persistence and resume in foreground/background, notification clearing.
- Memory: explicit `remember` scopes, note extraction after runs, sweep merging shared + per-agent with supersede/dedupe, failed sweep leaves notes pending, memory visibility isolation.
- Recall: text search/list/open scope only owned/member threads, snippet caps, removal from group revokes access, no embedding dependency.
- Schedules: owner agent identity/memory applied on background run, target thread delivery, existing schedule migration, approval parking during background run.
- Strawberry: default chat direct run, spawn proposal driven by a lazy user request, supervisor not involved in ordinary agent-to-agent delegation.

## Deferred notes

- Final UI/navigation and visual design will follow in a later design pass; only functional behavior is specified here.
- Calendar per-event color support must be verified on-device; fallback path is specified under Tools.
- Additional capabilities can be added to the policy gate list later without changing the approval mechanism.
