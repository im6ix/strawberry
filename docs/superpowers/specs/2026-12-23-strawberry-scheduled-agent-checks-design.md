# Strawberry Scheduled Agent Checks — Design

Date: 2026-12-23
Status: Approved design, ready for implementation planning

## Goal

Let the agent schedule its own work on the phone so it can check sites repeatedly, monitor for changes, and send ordinary chat messages back to the user without relying on a laptop or VPS.

The user creates and manages schedules by talking to the agent. There is no new schedule UI. Scheduled work is stored on device, runs in the background through WorkManager, and posts its result into the chat where the schedule was created. Important results also produce an Android notification that opens that chat.

The same feature supports two modes:

- **Report** — deliver a result every run (digest, reminder, routine check).
- **Monitor** — keep a verified baseline observation, stay quiet when nothing meaningful changed, and message the user only for a real change or a condition the user asked about.

## Scope

In scope:

- Agent tools to create, list, update, pause, cancel, and record observations for schedules.
- A cron parser/next-run engine supporting 5-field cron or a one-time future timestamp, with IANA timezones and DST handling.
- Persistent schedule/run storage, a WorkManager-backed background runner, chat message delivery, and notifications.
- Dynamic system prompt updates: personal-assistant identity, human/concise reply style, current date/time/timezone, and schedule guidance.
- Offline, deterministic tests using a Grapes-style scripted model adapter.

Out of scope for this phase:

- Credential vault, auto-login, and saved usernames/passwords. A background run that hits sign-in or CAPTCHA reports that it could not get in; credentials come later.
- Chat bubbles, message-redesign UI, and multi-agent/group-chat/laptop sync.
- Exact-minute background execution, foreground-service alarm clocks, Rust/native implementation, or OAuth-connected apps/calendar APIs.
- A user-facing schedule management screen. Existing chat history clearing remains the only related settings action, and its copy is updated to mention scheduled checks.

## Language decision

Implement this feature in Kotlin, not Rust. The parts that touch Android — WorkManager, notifications, WebView/CookieManager, SQLite, Compose/Activity lifecycle — are Kotlin/Android APIs. Cron logic is small, pure, and fast in Kotlin. Rust would add NDK/JNI build and test complexity without a current benefit. Keep the data model and scheduling semantics language-neutral so a shared sync/agent core can move to Rust later when laptop coordination is built.

## Architecture overview

New packages/areas:

- `schedule/`
  - `CronSchedule` — parse/validate 5-field cron and calculate timezone-aware next occurrences.
  - `ScheduleModels` — `Schedule`, `ScheduleRun`, `Recurrence`, `Observation`, modes and statuses.
  - `ScheduleStore` — SQLite persistence for schedules, runs, baselines, revisions, and overlaps.
  - `ScheduleScheduler` / `WorkManagerScheduleScheduler` — enqueue/cancel the next wakeup.
  - `ScheduleWorker` — WorkManager worker that delegates to the executor.
  - `ScheduledRunExecutor` — real background run orchestration.
- `tools/ScheduleTools.kt` — the agent-facing schedule tools and validation.
- `notify/ScheduleNotifier.kt` plus presence tracking — channel, notification gate, tap-to-open-chat.
- `StrawberryApp` / `AppContainer` — application-level shared graph for activity, worker, stores, scheduler, notification services, and chat-change events.
- `ChatModel` interface (extracted from `GoApiClient`) — lets production use the real HTTP SSE client while tests use scripted model adapters.

`MainActivity` and the activity ViewModels move to the shared `AppContainer` so foreground and background paths use the same stores, secure prefs, scheduler, and chat events. Existing screens stay otherwise unchanged.

## Data model

`ScheduleStore` uses its own app-private SQLite database.

### `schedules`

- `id`
- `chat_id` — chat where the schedule was created; background messages are written here.
- `title`, `prompt` — user-facing title and complete standalone instruction for every run.
- `kind` — `once` or `recurring`.
- `cron` — 5-field expression for recurring schedules.
- `run_at` — UTC epoch for one-time schedules.
- `time_zone` — IANA timezone used for cron evaluation and display.
- `mode` — `report` or `monitor`.
- `model_id` — model captured when the schedule is created.
- `enabled` — pause/resume state.
- `revision` — incremented on every update; workers carry the revision they were scheduled with.
- `next_run_at` — next scheduled UTC instant, null when paused/complete.
- `created_at`, `updated_at`.
- `completed_at` — set when a one-time schedule finishes, or kept null until completion.
- Baseline observation columns: `baseline_source_url`, `baseline_value`, `baseline_summary`, `baseline_checked_at`. Only a verified observation is stored as baseline.

### `schedule_runs`

- `id`, `schedule_id`, `revision`.
- `scheduled_for` — intended occurrence instant.
- `started_at`, `finished_at`.
- `status` — `running`, `succeeded`, `failed`, `skipped`, or `cancelled`.
- `error` — short technical detail for debugging (never shown raw to the user).
- `message_id` — row id of the assistant chat message produced by this run, when one was saved.
- Observation columns for this run: `observation_status` (`verified`/`unavailable`), `observation_source_url`, `observation_value`, `observation_summary`, `observation_checked_at`.

### Model behavior

- `Observation` requires a non-empty `sourceUrl` and `summary`. Verified observations require non-empty `value`; unavailable observations have `value = null`.
- An unavailable observation never replaces a verified baseline and never counts as a change.
- `schedule_list` shows schedules, timing, mode, enabled state, next run, baseline summary, and last status. The agent uses schedule ids internally and does not expose them to the user.
- Clearing chat history clears all schedules, run records, and pending wakeups in addition to chats. Existing chat messages remain until that action clears them as part of normal history clearing.

## Cron and time handling

- Support standard 5-field cron: minute, hour, day-of-month, month, day-of-week.
- Support `*`, numeric lists (`1,3,5`), ranges (`1-5`), steps (`*/15`, `1-30/5`), and Sunday as `0` or `7`.
- Validate ranges and reject invalid expressions with a tool error, never an exception.
- When both day-of-month and day-of-week are restricted, use standard cron semantics: match if either day rule matches. When one is `*`, match the restricted one.
- Recurring schedules use the stored IANA timezone. `nextAfter(instant)` computes the next instant strictly after the supplied instant, correct across DST changes, month ends, leap years, and impossible dates (an impossible date such as February 30 returns no next occurrence).
- One-time schedules require a future ISO-8601 timestamp with offset. Past timestamps are rejected.
- Enable `java.time` core library desugaring for API 24–25 support.
- Agent tools receive current local date/time and timezone in the system prompt; `timeZone` defaults to the device timezone when omitted.

## Agent tools

All schedule tools return structured JSON results compatible with the existing `ToolResult` convention. Validation failures return `ok=false` with a clear human-readable error that the agent can relay.

Management tools are available in normal foreground chat runs and are bound to the current chat id and current model id:

- **`schedule_create`**
  - Arguments: `title`, `prompt`, `kind` (`once`/`recurring`), optional `cron`, optional `runAt`, optional `timeZone`, optional `mode` (`report` default or `monitor`), optional `baselineObservation` (`status: verified`, `sourceUrl`, `value`, `summary`).
  - Validates required timing fields for the kind, cron/runAt validity, timezone, non-empty text, and that an API key is saved.
  - Creates the row, computes `nextRunAt`, enqueues the wakeup, returns the schedule id, human-readable timing, and next run.
  - Never claims success if persistence or scheduling fails.
- **`schedule_list`**
  - Lists schedules with id, title, prompt, timing, timeZone, mode, enabled, chat binding, next run, baseline, and last run status.
- **`schedule_update`**
  - Arguments: `id` plus optional changed fields (`title`, `prompt`, `kind`, `cron`, `runAt`, `timeZone`, `mode`, `baselineObservation`, `enabled`).
  - Re-validates the resulting definition, increments revision, cancels old pending work, and enqueues the new next occurrence when enabled.
  - Enabling a completed one-time schedule requires a new future `runAt`.
- **`schedule_pause`**
  - Arguments: `id`. Sets `enabled=false`, clears next run, increments revision, cancels pending work. Retains baseline and history.
- **`schedule_cancel`**
  - Arguments: `id`. Deletes the schedule and its pending work; prior chat messages stay.
- **`schedule_record_observation`**
  - Available **only inside a scheduled run**, bound to the current schedule run.
  - Arguments: `status` (`verified`/`unavailable`), `sourceUrl`, `summary`, and `value` (`null` required for unavailable, non-empty required for verified).
  - Allowed once per run. Verified updates the run observation and schedule baseline; unavailable records uncertainty without overwriting a verified baseline.
  - Returns the record result so the agent can confirm what it saved.

Scheduled/background runs do not receive `schedule_create`, `schedule_update`, `schedule_pause`, or `schedule_cancel` in their tool registry. They receive normal browsing/search/interact tools plus `schedule_record_observation`.

## System prompt

`AgentLoop` receives a dynamic system prompt built at run start with:

- `{dateTime}` — current local date/time formatted for the user's device/timezone.
- `{timeZone}` — current IANA/device timezone id.

Prompt text:

```text
You are Strawberry, a personal assistant that lives on the user's phone. You can search the web, read pages, interact with sites, and schedule background checks to help the user get things done.

Current local date and time: {dateTime}
User's time zone: {timeZone}

How to talk
- Write like a thoughtful person texting: natural, direct, and human. Use contractions and plain language.
- Keep replies short unless the user asks for detail: usually one to three sentences, or one short paragraph. A simple answer should feel simple, not like a report.
- Don't restate the question, narrate your tool use, or add filler like "Here's what I found" or "I hope this helps."
- Use markdown only when it actually helps — short lists for steps or options, a table for comparisons, a code block for code. Don't wrap short chat replies in headings.
- Cite source URLs briefly when a claim depends on a page you read. If something isn't certain, say what you know and what's missing.
- If something fails, say plainly what happened and what the user can do next. No stack traces or internal tool names.
- Match the user's language and tone. Don't use emojis unless the user does.

Browsing
- Search once to get seed URLs, then follow links you discover instead of repeating the same search.
- When a page fails, skip it and continue with another source.
- Use find_on_page to search text you've already visited rather than loading the page again.
- If content loads lazily or needs a click, use interact with the page_id. Use it sparingly and only for the page you are actually reading.
- Finish with a direct answer, not a list of everything you read.

Scheduled checks
- You can create background jobs that run later or on a schedule. Use the schedule tools when the user asks you to check something repeatedly, monitor for a change, or remind them later.
- Write each schedule's prompt as a complete, standalone instruction: say what to check, where to look, and exactly what would be worth telling the user. Don't rely on this conversation being present later.
- Pick a timezone using the user's timezone above. Use 5-field cron for recurring jobs or a future ISO timestamp for one-time jobs.
- Prefer mode "report" for digests or reminders that should deliver every run, and "monitor" for checking whether something changed. For monitor jobs, if the source is accessible now, check it before creating the schedule, pass the initial baselineObservation, and tell the user what you found. Later runs compare against the last verified baseline; unavailable never means changed.
- Before changing or cancelling a schedule, use schedule_list to find the exact one. Never claim a job is saved, paused, or cancelled until the tool confirms it.
- Scheduled jobs run in the background and their messages appear in this chat. The user sees only the final message of a scheduled run, not your working notes.
- In a scheduled run, write the chat message as a short, human update; skip the preamble. In monitor mode, if nothing meaningful changed or the user's condition isn't met, reply exactly NO_REPLY so the run stays quiet. In report mode, always send the requested update.
- Do not create or edit schedules from inside a scheduled run.
- A schedule only sends a notification when it produces a message; failures should be reported briefly so they don't fail silently.
```

The wrap-up notice becomes:

```text
You've reached the tool limit. Stop browsing and give the best concise answer you can from what you already have, with source URLs.
```

### Background run prompt

A synthetic user turn is sent to the model and is not saved to the chat transcript. It contains:

- Schedule title and stored standalone prompt.
- Mode (`report`/`monitor`).
- Previous verified observation (or “none yet”).
- Run instructions: the user sees only the final message; deliver a short human update; monitor mode replies exactly `NO_REPLY` when nothing meaningful changed or the condition is not met; report mode always delivers; if a page needs sign-in/CAPTCHA, say briefly that it could not be checked; don't retry endlessly; do not create/edit schedules.
- First monitor run without a baseline records one and sends a short baseline message.

`NO_REPLY` suppression applies only to monitor runs. Report runs always save their final non-empty answer; an empty report answer is treated as a failure.

## WorkManager scheduling and worker flow

Add `androidx.work:work-runtime-ktx` and use `OneTimeWorkRequest` per occurrence, persisted by WorkManager across app close and reboot. Work requests use `NetworkType.CONNECTED`; the next occurrence is computed and enqueued after each run completes (or after create/update/resume).

Scheduling details:

- Each request carries `scheduleId`, `revision`, and `scheduledFor`; initial delay is `max(0, scheduledFor - now)`.
- Requests are tagged per schedule for cleanup. Unique work names per occurrence prevent duplicate wakeups for the same occurrence.
- Create/update/update-to-resume schedules the next occurrence; pause/cancel/history-clear cancels pending work for that schedule (or all schedules).
- Enabling/updating increments revision; any stale worker exiting after an update must not overwrite the newer schedule's next run.
- Missed/hung occurrences: if a previous run of the same schedule is still running, a due occurrence is recorded as `skipped` and the next one is scheduled without overlapping. Recurring next runs are computed from completion time with `nextAfter(now)`, so missed intervals are coalesced rather than replayed in a burst.
- Android may delay WorkManager execution under Doze/battery optimizations; a force-stopped app does not run jobs until reopened. These platform limits are accepted; the UI does not promise exact-minute delivery.

Worker/executor steps:

1. Verify the schedule still exists, is enabled, matches the worker revision, and is due; otherwise exit without side effects.
2. Check for an active `running` run of the same schedule. If present, insert/record a skipped run and schedule the next occurrence.
3. Insert a `running` run row.
4. Build a fresh background runtime for this run:
   - Resolve API key/default schedule model/session id from shared container.
   - Construct a fresh hidden `AndroidWebViewEngine(applicationContext)` (destroyed after the run) plus `FastFetcher` with the shared `WebViewCookieJar`; cookies are app-wide through `CookieManager`.
   - Use a background assist gateway that cannot open the assistant screen; if a challenge/login is hit, let the agent report it briefly.
   - Register normal browsing/search/interact tools plus `schedule_record_observation`; omit schedule management tools.
   - Build `AgentLoop` with the dynamic system prompt and scripted-model-friendly `ChatModel` client.
5. Run the agent loop with the synthetic background prompt. Do not save that synthetic prompt to chat history.
6. On success:
   - If `mode == monitor` and trimmed final answer equals `NO_REPLY` (case-insensitive), save no chat message and post no notification; mark run succeeded.
   - Otherwise require a non-empty answer, save it as an assistant message in the bound chat (`ChatStore.saveMessage` returns its row id), link `message_id`, mark succeeded, emit chat-change event, and notify when the gate allows.
7. On failure (network/HTTP/API key/model/tool exception):
   - Save one short plain-language assistant message in the bound chat, e.g. `I couldn't run "…" because …`, mark run failed, link message, emit chat-change, and notify if allowed.
   - No stack traces or raw internal tool names in the chat.
8. On cancellation (pause/cancel/update/history-clear):
   - Do not save a failure chat message or notification; record the run as `cancelled` when possible and rethrow cancellation.
9. Update the schedule:
   - Recurring: compute next occurrence after now and enqueue next work if still enabled and same revision.
   - One-time: mark completed/disabled with next run null.
   - If revision changed while running, leave the newer schedule's wakeup alone.

The background worker always schedules the next occurrence after handling a run (including failures) so one error doesn't permanently stop a recurring check.

## Chat delivery and notifications

- Scheduled run messages are normal assistant messages in the bound chat (`role = assistant`). No special chat-bubble UI or new screen is added in this phase.
- `ChatStore.saveMessage` returns the inserted row id so runs can link their message.
- A shared chat-change event bus notifies the UI. If the app is open on the bound chat and idle, `ChatViewModel` refreshes the transcript live; `ChatsViewModel` refreshes the Home list. Opening the chat later reads the persisted message from SQLite.
- Notification channel: `scheduled_updates`, name “Scheduled updates”.
- Add `POST_NOTIFICATIONS` permission for Android 13+. The system permission dialog is requested when the first schedule is created from a foreground run; if denied, chat messages still save and notifications are skipped silently.
- Notification gate: post only when a background run saved a chat message AND the app is not currently foreground on that exact chat. If the app is foreground on another screen/chat, notify. If the app is background/closed, notify.
- Notification content: schedule title or “Strawberry” title, short message preview/body, distinct id per message/run. Tapping opens the chat (single-top activity + chat id extra), including cold start through the launcher intent handling. Failures notify the same way because they produce a chat message.
- No notification is posted for quiet `NO_REPLY` monitor runs or cancelled work.

## Errors and edge cases

- Invalid cron/timezone/past one-time timestamp/missing API key on create → tool error; no schedule row or wakeup created.
- Pausing/cancelling during a run cancels its worker; no stale message or reschedule.
- Updating a schedule while a run is in flight increments revision so the old worker's completion cannot overwrite new timing.
- Missing API key at run time → failure chat message explaining no API key is saved; next scheduled run continues.
- A challenge/login in background → agent replies briefly that the page couldn't be checked because it needs sign-in/verification; no attempt to open the assistant screen while backgrounded.
- Clearing chat history cancels all schedule work and clears schedule storage; update the existing confirmation copy to mention scheduled checks.
- Duplicate occurrence protection via unique work names/revision checks; same-schedule overlap skipped.
- Database/store errors bubble to the worker as failures where possible; no silent swallowed user-visible failure.

## Testing strategy

Follow Grapes' offline testing style. No test uses a live model, a real agent, or external network.

### Scripted model adapter

Extract a `ChatModel` interface from `GoApiClient`:

```kotlin
interface ChatModel {
    suspend fun stream(request: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult
}
```

Production wires `GoApiClient` (SSE HTTP). Tests use a scripted fake adapter that:

- records every `ChatRequest` (model, messages, tool schemas) for assertions;
- returns scripted timed chunks/events or a queued sequence of `answer`, `tool(name, args, id)`, and failure actions;
- lets the real `AgentLoop` execute real tools against real SQLite/tools.

This mirrors Grapes' `fake_model(messages, tools) -> {"type": "tool"|"answer"}` pattern. Existing `GoApiClientTest` and one wire-level `FullRunTest` remain for SSE/client protocol coverage; schedule tests run fully offline with the scripted adapter.

### Test suites

1. **CronSchedule**
   - Parse valid/invalid 5-field expressions, lists/ranges/steps, Sunday 0/7, out-of-range values, malformed steps.
   - Next-run calculations with fixed clock across minute/hour/day/month/year boundaries, leap day, DST spring-forward/fall-back, timezone differences, impossible dates returning no result.
   - One-time future/past validation.

2. **ScheduleStore**
   - Real SQLite CRUD, reopen persistence, revision increments, pause/resume/complete state, baseline verified vs unavailable, run status transitions, message-id linking, overlap detection, clear-all.

3. **Schedule tools through real AgentLoop + scripted model**
   - Foreground tool dispatch for create/list/update/pause/cancel/record-observation.
   - Validation errors: bad cron, past runAt, bad timezone, missing required fields, missing API key.
   - Create persists row and invokes scheduler; update increments revision and replaces wakeup; pause/cancel cancel wakeups; history clear cancels all.
   - `schedule_record_observation` works only in scheduled-run context, once per run, updates verified baseline, unavailable never overwrites verified.
   - Background registry excludes management tools; foreground schemas include them.

4. **Background executor with real ScheduleStore/ChatStore/AgentLoop + scripted model**
   - Monitor first run without baseline records baseline and sends a short message.
   - Monitor unchanged run calls observation tool, replies `NO_REPLY`, saves no chat message/notification, updates observation.
   - Monitor verified change / matching condition sends a chat message, links run message id, notifies when gate allows.
   - Report run saves every non-empty answer; empty report becomes failure.
   - One-time schedule completes disabled; recurring schedules next occurrence after completion.
   - Failure from scripted model/tool saves one short failure message and continues future schedule.
   - Cancellation posts nothing.
   - Same-schedule overlap is skipped; stale revision worker cannot overwrite newer schedule; due/disabled/stale work exits cleanly.
   - Manage tools absent from background tool request; prompts include mode, baseline, NO_REPLY/report instructions, time/zone.

5. **WorkManager scheduler/worker**
   - Robolectric + `WorkManagerTestInitHelper`: enqueue produces correct input data/initial delay/tag; pause/cancel/clear cancel work; worker runs real executor and enqueues next; network constraint present.
   - Work request input parsing and worker result behavior tested.

6. **Notifications**
   - Robolectric notification manager: channel created, posted notification has title/body/chat extra, hidden when app foreground on bound chat, allowed when background/other chat, permission-denied path still saves chat message, tap intent targets chat id; quiet/failure/cancel gating.

7. **System prompt and existing regressions**
   - Dynamic date/time/timezone injected; personal-assistant identity; concise/human phrasing and schedule guidance present; wrap-up notice updated.
   - Existing full test suite continues to pass; update any tests expecting old hardcoded system prompt.
