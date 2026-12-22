# Strawberry Scheduled Agent Checks Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the agent create, manage, and run scheduled background checks that deliver ordinary assistant messages and notifications into the chat where they were created.

**Architecture:** Agent tools persist schedules/runs in SQLite and enqueue one WorkManager request per next occurrence. A `ScheduleWorker` delegates to `ScheduledRunExecutor`, which runs the existing `AgentLoop` with a fresh headless browser stack, saves the reply into the bound chat, posts a gated notification, and enqueues the next run. Production uses `GoApiClient`; tests use a Grapes-style scripted `ChatModel` adapter.

**Tech Stack:** Kotlin, Android SDK 24–36, Compose (existing, unchanged), SQLite, WorkManager, `java.time` via core-library desugaring, JUnit/Robolectric, MockWebServer only for existing HTTP boundary tests.

**Spec:** `docs/superpowers/specs/2026-12-23-strawberry-scheduled-agent-checks-design.md`

## Global Constraints

- Keep the existing Berry & Cream theme, navigation, and chat UI; no schedule management screen or chat bubbles in this phase.
- Use Kotlin; do not introduce Rust/native code.
- Background execution is WorkManager only (`NetworkType.CONNECTED`), with no exact-alarm or foreground-service dependency.
- Tests must run offline without a real agent, real model, or external network. Use the scripted `ChatModel` adapter; only existing `GoApiClientTest`/`FullRunTest` keep local MockWebServer boundary tests.
- System prompt must use the exact text from the spec, including the personal-assistant identity, current date/time/timezone, human/concise guidance, and `NO_REPLY`/report rules.
- Clearing chat history must also clear all schedules and cancel pending schedule work; update the confirmation copy.
- Never leak passwords/API keys/internal stack traces into chat; no credential vault in this phase.
- Each task ends with its tests passing and a commit. Use `./gradlew :app:testDebugUnitTest --console=plain` for targeted tests by adding `--tests '*ClassName*'`.

## Review Focus

- Invalid/impossible cron expressions, leap years, and DST transitions must never hang or return a stale/incorrect next run.
- Cancellation/update races must not let an old worker overwrite a newer revision, post a failure after pause/cancel, or leave orphaned wakeups.
- Monitor runs must not turn `unavailable` into a change, must not overwrite a verified baseline with `unavailable`, and must suppress only `NO_REPLY` (report mode always delivers).
- Background browser/notification lifecycle: hidden WebViews must be destroyed, missing notification permission must not break chat saving, and notification taps must open the right chat (including cold start).
- Clearing history while work is pending must remove schedules and cancel every pending/running schedule job without stale chat-list state.

---

### Task 1: Build setup + cron engine

**Files:**
- Modify: `gradle/libs.versions.toml`
- Modify: `app/build.gradle.kts`
- Create: `app/src/main/java/ai/strawberry/schedule/CronSchedule.kt`
- Test: `app/src/test/java/ai/strawberry/schedule/CronScheduleTest.kt`

**Interfaces:**
- Produces:
  - `class CronSchedule { val expression: String; fun nextAfter(after: Instant, zone: ZoneId): Instant?; companion object { fun parse(expression: String): CronSchedule } }`
  - `parse` accepts standard 5-field cron (`minute hour day-of-month month day-of-week`) with `*`, lists, ranges, steps, Sunday `0`/`7`; throws `IllegalArgumentException` on malformed/out-of-range input. `nextAfter` returns strictly after `after`, timezone/DST aware, or `null` when no occurrence exists within a sane search horizon.
- Consumes: none.

- [ ] **Step 1: Add dependencies/build configuration**

Add to `gradle/libs.versions.toml`:

```toml
work = "2.10.1"
desugarJdkLibs = "2.1.5"

androidx-work-runtime = { module = "androidx.work:work-runtime-ktx", version.ref = "work" }
androidx-work-testing = { module = "androidx.work:work-testing", version.ref = "work" }
desugar-jdk-libs = { module = "com.android.tools:desugar_jdk_libs", version.ref = "desugarJdkLibs" }
```

In `app/build.gradle.kts`, enable `isCoreLibraryDesugaringEnabled = true` inside `compileOptions`, add `implementation(libs.androidx.work.runtime)`, `coreLibraryDesugaring(libs.desugar.jdk.libs)`, and `testImplementation(libs.androidx.work.testing)`.

- [ ] **Step 2: Write failing cron tests**

Create `CronScheduleTest.kt` with at least these cases (assertions shown):

```kotlin
@Test fun `parses lists ranges steps and sunday as zero or seven`() {
    assertEquals(
        Instant.parse("2026-12-23T09:15:00Z"),
        CronSchedule.parse("15 9 * * *").nextAfter(Instant.parse("2026-12-23T09:00:00Z"), ZoneOffset.UTC),
    )
    assertEquals(
        Instant.parse("2026-12-23T09:00:00Z"),
        CronSchedule.parse("0 9 * * 1,3,5").nextAfter(Instant.parse("2026-12-22T10:00:00Z"), ZoneOffset.UTC),
    )
    val sunday = CronSchedule.parse("0 9 * * 7").nextAfter(Instant.parse("2026-12-23T00:00:00Z"), ZoneOffset.UTC)
    assertEquals(Instant.parse("2026-12-27T09:00:00Z"), sunday)
    val every15 = CronSchedule.parse("*/15 * * * *").nextAfter(Instant.parse("2026-12-23T09:07:00Z"), ZoneOffset.UTC)
    assertEquals(Instant.parse("2026-12-23T09:15:00Z"), every15)
}

@Test fun `returns null for impossible dates and never loops`() {
    assertNull(CronSchedule.parse("0 0 30 2 *").nextAfter(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC))
    assertNull(CronSchedule.parse("0 0 31 2 *").nextAfter(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC))
}

@Test fun `handles DST gaps and folds correctly`() {
    val ny = ZoneId.of("America/New_York")
    val spring = CronSchedule.parse("30 2 * * *")
        .nextAfter(Instant.parse("2026-03-08T05:00:00Z"), ny) // 00:00 EST
    assertEquals(Instant.parse("2026-03-08T07:30:00Z"), spring) // 03:30 EDT (2:30 doesn't exist)
    val fall = CronSchedule.parse("30 1 * * *")
        .nextAfter(Instant.parse("2026-11-01T05:15:00Z"), ny) // after 01:30 EDT
    assertEquals(Instant.parse("2026-11-02T06:30:00Z"), fall) // next day 01:30 EST
}

@Test fun `rejects malformed expressions`() {
    for (bad in listOf("", "0 9 * *", "60 9 * * *", "0 24 * * *", "*/0 * * * *", "0 9 32 * *", "a b c d e")) {
        assertThrows(IllegalArgumentException::class.java) { CronSchedule.parse(bad) }
    }
}
```

- [ ] **Step 3: Run tests to verify they fail**

Run: `./gradlew :app:testDebugUnitTest --tests '*CronScheduleTest' --console=plain`
Expected: FAIL because `CronSchedule` does not exist / dependency config incomplete.

- [ ] **Step 4: Implement `CronSchedule`**

Implement field parsing to bit sets, standard cron day-of-month/day-of-week semantics (if both restricted, match either), and a bounded year-by-year search using `ZonedDateTime`/`LocalDateTime.atZone(zone)` so nonexistent wall times resolve forward and ambiguous times resolve deterministically once per local date. Cap search at 8 years; return `null` if no match.

- [ ] **Step 5: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*CronScheduleTest' --console=plain`
Expected: PASS.

```bash
git add gradle/libs.versions.toml app/build.gradle.kts app/src/main/java/ai/strawberry/schedule/CronSchedule.kt app/src/test/java/ai/strawberry/schedule/CronScheduleTest.kt
git commit -m "feat: add timezone-aware cron schedule engine"
```

---

### Task 2: Model adapter seam, dynamic system prompt, run metadata

**Files:**
- Modify: `app/src/main/java/ai/strawberry/net/ChatModels.kt` or create `net/ChatModel.kt`
- Modify: `app/src/main/java/ai/strawberry/net/GoApiClient.kt`
- Modify: `app/src/main/java/ai/strawberry/agent/SystemPrompt.kt`
- Modify: `app/src/main/java/ai/strawberry/agent/Tool.kt`
- Modify: `app/src/main/java/ai/strawberry/agent/AgentLoop.kt`
- Modify: `app/src/test/java/ai/strawberry/agent/AgentLoopTest.kt`
- Create: `app/src/test/java/ai/strawberry/agent/ScriptedModel.kt`
- Test: `app/src/test/java/ai/strawberry/agent/SystemPromptTest.kt`

**Interfaces:**
- Produces:
  - `interface ChatModel { suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult }`
  - `GoApiClient : ChatModel` (existing `streamChat` becomes `override`).
  - `data class ScheduleRunContext(val scheduleId: Long, val runId: Long)`
  - `data class RunInfo(val chatId: Long? = null, val modelId: String? = null, val scheduleRun: ScheduleRunContext? = null, val clock: Clock = Clock.systemDefaultZone())`
  - `class RunContext(val cache: PageCache, val emit: (ActivityEvent) -> Unit, val info: RunInfo = RunInfo())`
  - `object SystemPrompt { fun text(now: ZonedDateTime): String; const val wrapUpNotice: String }` using the exact spec text with `{dateTime}` formatted `yyyy-MM-dd HH:mm EEEE` and `{timeZone}` as `now.zone.id`.
  - `AgentLoop(client: ChatModel, registry: ToolRegistry, maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS, cache: PageCache = PageCache(), systemPrompt: String = SystemPrompt.text(ZonedDateTime.now()), runInfo: (String) -> RunInfo = { RunInfo() })`
  - Test helper `class ScriptedModel(vararg steps: Step) : ChatModel` with `sealed class Step { data class Answer(val text: String); data class Tool(val name: String, val args: JSONObject, val id: String = "call_1"); data class Fail(val error: Throwable) }`, `val requests: MutableList<ChatRequest>`, `fun enqueue(step: Step)`; records request before producing result; emits `TextDelta` for answers; fails the test with `AssertionError` when the script runs out.
- Consumes: existing `GoApiClient`, `AgentLoop`, `SystemPrompt`.

- [ ] **Step 1: Write failing tests**

Update `AgentLoopTest` to pass a fixed system prompt and assert the exact system message:

```kotlin
val fixedNow = ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]")
val prompt = SystemPrompt.text(fixedNow)
// construct AgentLoop(..., systemPrompt = prompt)
assertEquals(ChatMessage("system", prompt), sent[0])
```

Create `SystemPromptTest`:

```kotlin
@Test fun `prompt is personal assistant with fixed time and human tone guidance`() {
    val text = SystemPrompt.text(ZonedDateTime.parse("2026-12-23T09:30:00+01:00[Europe/Berlin]"))
    assertTrue(text.startsWith("You are Strawberry, a personal assistant that lives on the user's phone."))
    assertTrue(text.contains("Current local date and time: 2026-12-23 09:30 Wednesday"))
    assertTrue(text.contains("User's time zone: Europe/Berlin"))
    assertTrue(text.contains("Write like a thoughtful person texting"))
    assertTrue(text.contains("reply exactly NO_REPLY"))
    assertFalse(text.contains("capable browsing and research"))
    assertEquals("You've reached the tool limit. Stop browsing and give the best concise answer you can from what you already have, with source URLs.", SystemPrompt.wrapUpNotice)
}
```

Also add a ScriptedModel test in `AgentLoopTest` that scripts `Step.Tool("visit", ...)` then `Step.Answer("done")` and verifies the real `AgentLoop` executes a fake tool and sees the tool result in the second request.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*SystemPromptTest' --tests '*AgentLoopTest' --console=plain`
Expected: FAIL (old prompt/signatures).

- [ ] **Step 3: Implement the seam and prompt**

Add `ChatModel`, make `GoApiClient` implement it, replace `AgentLoop.client` type with `ChatModel`, use `systemPrompt` when building the system message, build `RunContext(cache, { emit(it) }, runInfo(model))`, and add `RunInfo`/`ScheduleRunContext`. Replace `SystemPrompt.text` with the spec's full text and the exact new wrap-up notice. Update all tests that referenced `SystemPrompt.text` directly.

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*SystemPromptTest' --tests '*AgentLoopTest' --tests '*FullRunTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/net app/src/main/java/ai/strawberry/agent app/src/test/java/ai/strawberry/agent
git commit -m "feat: add scripted model seam and personal assistant prompt"
```

---

### Task 3: Schedule models and SQLite store

**Files:**
- Create: `app/src/main/java/ai/strawberry/schedule/ScheduleModels.kt`
- Create: `app/src/main/java/ai/strawberry/schedule/ScheduleStore.kt`
- Test: `app/src/test/java/ai/strawberry/schedule/ScheduleStoreTest.kt`

**Interfaces:**
- Produces in `ScheduleModels.kt`:
  - `enum class ScheduleKind { ONCE, RECURRING }`
  - `enum class ScheduleMode { REPORT, MONITOR }`
  - `enum class RunStatus { RUNNING, SUCCEEDED, FAILED, SKIPPED, CANCELLED }`
  - `enum class ObservationStatus { VERIFIED, UNAVAILABLE }`
  - `data class Observation(val status: ObservationStatus, val sourceUrl: String, val value: String?, val summary: String, val checkedAt: Long)`
  - `data class Schedule(val id: Long, val chatId: Long, val title: String, val prompt: String, val kind: ScheduleKind, val cron: String?, val runAt: Long?, val timeZone: String, val mode: ScheduleMode, val modelId: String, val enabled: Boolean, val revision: Int, val nextRunAt: Long?, val createdAt: Long, val updatedAt: Long, val completedAt: Long? = null, val baseline: Observation? = null)`
  - `data class ScheduleRun(val id: Long, val scheduleId: Long, val revision: Int, val scheduledFor: Long, val startedAt: Long, val finishedAt: Long? = null, val status: RunStatus, val error: String? = null, val messageId: Long? = null, val observation: Observation? = null)`
  - `data class ScheduleWorkerInput(val scheduleId: Long, val revision: Int, val scheduledFor: Long)` with `fun toData(): Data` and companion `fun fromData(data: Data): ScheduleWorkerInput?`? Keep WorkManager `Data` parsing in `ScheduleWorker` to keep model pure; define constants `KEY_SCHEDULE_ID`, `KEY_REVISION`, `KEY_SCHEDULED_FOR` in `ScheduleWorker` later. Here keep `ScheduleWorkerInput` plain.
- Produces in `ScheduleStore`:
  - `class ScheduleStore(context: Context) : SQLiteOpenHelper` (DB `"strawberry_schedules.db"`, version 1)
  - Methods:
    - `fun create(chatId: Long, title: String, prompt: String, kind: ScheduleKind, cron: String?, runAt: Long?, timeZone: String, mode: ScheduleMode, modelId: String, nextRunAt: Long?, baseline: Observation?, now: Long): Schedule`
    - `fun get(id: Long): Schedule?`
    - `fun list(): List<Schedule>`
    - `fun update(schedule: Schedule): Schedule`
    - `fun advanceSchedule(id: Long, revision: Int, nextRunAt: Long?, enabled: Boolean, completedAt: Long?, now: Long): Schedule?`
    - `fun delete(id: Long)`
    - `fun clearAll()`
    - `fun startRun(scheduleId: Long, revision: Int, scheduledFor: Long, now: Long): ScheduleRun`
    - `fun recordSkippedRun(scheduleId: Long, revision: Int, scheduledFor: Long, now: Long): ScheduleRun`
    - `fun recordObservation(runId: Long, scheduleId: Long, observation: Observation, now: Long): Boolean`
    - `fun finishRun(runId: Long, status: RunStatus, error: String? = null, messageId: Long? = null, now: Long): ScheduleRun`
    - `fun getRun(id: Long): ScheduleRun?`
    - `fun runs(scheduleId: Long): List<ScheduleRun>`
    - `fun latestRun(scheduleId: Long): ScheduleRun?`
    - `fun activeRun(scheduleId: Long): ScheduleRun?` (status `RUNNING`)
- Consumes: none.

- [ ] **Step 1: Write failing store tests**

Create `ScheduleStoreTest` (`@RunWith(RobolectricTestRunner::class) @Config(sdk=[35])`): delete database in `@Before`, then:

```kotlin
@Test fun `create round trips baseline and persists across reopen`() {
    val store = ScheduleStore(app)
    val baseline = Observation(ObservationStatus.VERIFIED, "https://u.example", "q1", "Quiz 1", now = 100)
    val s = store.create(1, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
        "Europe/Berlin", ScheduleMode.MONITOR, "model-a", 200, baseline, now = 100)
    assertEquals(s, ScheduleStore(app).get(s.id))
    assertEquals(ObservationStatus.VERIFIED, ScheduleStore(app).get(s.id)!!.baseline!!.status)
}

@Test fun `unavailable never overwrites verified baseline and observations are one per run`() {
    // create schedule with verified baseline, startRun -> run
    // recordObservation verified updates run + schedule baseline
    // second recordObservation same run returns false
    // new run record unavailable: run observation unavailable, schedule baseline stays verified
}

@Test fun `advanceSchedule is revision guarded and skip runs are recorded`() {
    // advanceSchedule wrong revision returns null; right revision updates next/enabled/completed at
    // recordSkippedRun returns status SKIPPED and finishedAt set
    // activeRun returns null after finishRun SUCCEEDED
}

@Test fun `clearAll removes schedules and runs`() { /* assert get null, runs empty, list empty */ }
```

Include a real `ChatStore`-linked message id assertion in a finishRun test (`messageId = 42L` round-trips).

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduleStoreTest' --console=plain`
Expected: FAIL (classes missing).

- [ ] **Step 3: Implement models and `ScheduleStore`**

Create tables from the spec (`schedules` with `revision`, baseline columns; `schedule_runs` with observation columns). Store enum names lowercase (`once`, `report`, `running`, etc.). `recordObservation` must be transactional: return false if run missing, not `RUNNING`, or already has an observation; otherwise update the run observation fields and, only when `VERIFIED`, update the schedule baseline columns. `finishRun` sets `finishedAt = now`, status, error, messageId (without erasing observation). Use `adapter`/`ContentValues` carefully and preserve nullable `value`/`checkedAt`.

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduleStoreTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/schedule/ScheduleModels.kt app/src/main/java/ai/strawberry/schedule/ScheduleStore.kt app/src/test/java/ai/strawberry/schedule/ScheduleStoreTest.kt
git commit -m "feat: persist schedules runs and monitor baselines"
```

---

### Task 4: Schedule tools and validation

**Files:**
- Create: `app/src/main/java/ai/strawberry/schedule/ScheduleScheduler.kt`
- Create: `app/src/main/java/ai/strawberry/schedule/ScheduleRules.kt`
- Create: `app/src/main/java/ai/strawberry/tools/ScheduleTools.kt`
- Test: `app/src/test/java/ai/strawberry/schedule/ScheduleRulesTest.kt`
- Test: `app/src/test/java/ai/strawberry/tools/ScheduleToolsTest.kt`
- Test support: `app/src/test/java/ai/strawberry/schedule/FakeScheduleScheduler.kt`

**Interfaces:**
- Produces:
  - `interface ScheduleScheduler { fun replace(schedule: Schedule); fun enqueueNext(schedule: Schedule); fun cancel(scheduleId: Long); fun cancelAll() }`
  - `object ScheduleRules` with:
    - `fun parseUrl(value: String): String?` (http/https with host, normalized unchanged)
    - `fun parseObservationJson(json: JSONObject?): Observation?` (throws `IllegalArgumentException` on invalid; status must be `verified`, value/sourceUrl/summary nonblank, checkedAt filled by caller)
    - `fun requireNextRun(kind: ScheduleKind, cron: String?, runAt: Long?, timeZone: String, now: Long): Long?`
    - `fun zone(id: String): ZoneId`
  - Tools:
    - `class ScheduleCreateTool(private val store: ScheduleStore, private val scheduler: ScheduleScheduler, private val hasApiKey: () -> Boolean, private val clock: Clock = Clock.systemDefaultZone(), private val defaultZone: () -> ZoneId = { ZoneId.systemDefault() }, private val onScheduleCreated: () -> Unit = {}) : Tool`
    - `class ScheduleListTool(private val store: ScheduleStore) : Tool` (each item includes schedule fields plus `lastRunStatus` from `store.latestRun(id)?.status?.name`)
    - `class ScheduleUpdateTool(private val store: ScheduleStore, private val scheduler: ScheduleScheduler, private val clock: Clock = Clock.systemDefaultZone(), private val defaultZone: () -> ZoneId = { ZoneId.systemDefault() }) : Tool`
    - `class SchedulePauseTool(private val store: ScheduleStore, private val scheduler: ScheduleScheduler, private val clock: Clock = Clock.systemDefaultZone()) : Tool`
    - `class ScheduleCancelTool(private val store: ScheduleStore, private val scheduler: ScheduleScheduler) : Tool`
    - `class ScheduleRecordObservationTool(private val store: ScheduleStore, private val clock: Clock = Clock.systemDefaultZone()) : Tool`
  - Tool names exactly: `schedule_create`, `schedule_list`, `schedule_update`, `schedule_pause`, `schedule_cancel`, `schedule_record_observation`.
  - Create args: `title`, `prompt`, `kind` (`once`/`recurring`), optional `cron`, `runAt` (ISO-8601 with offset via `OffsetDateTime.parse`), `timeZone` (default device zone), `mode` (`report` default/`monitor`), `baselineObservation` (`{status:"verified",sourceUrl,value,summary}`). Requires nonblank title/prompt, valid type/timing, valid timezone, future `runAt` for once, and `hasApiKey() == true`. Create increments none (revision starts 1), calls `scheduler.replace(created)`, then `onScheduleCreated()`, returns JSON with the schedule fields.
  - Update args: `id` plus optional `title`, `prompt`, `kind`, `cron`, `runAt`, `timeZone`, `mode`, `baselineObservation`, `enabled`. Always increments `revision`; recomputes next run from now when enabled; rejects enabling completed one-time without new future `runAt`; disabled update has `nextRunAt=null`; calls `scheduler.cancel(id)` then `scheduler.replace(updated)` if enabled, otherwise only cancel. Returns updated schedule JSON.
  - Pause args `id`: sets `enabled=false`, `nextRunAt=null`, increments revision, `updatedAt=now`, calls `scheduler.cancel(id)`. Returns schedule JSON.
  - Cancel args `id`: deletes row and calls `scheduler.cancel(id)`. Returns `{ "cancelled": id }`.
  - Record observation args: `status` (`verified`/`unavailable`), `sourceUrl`, `summary`, `value` (required nonblank for verified, null/absent for unavailable). Requires `ctx.info.scheduleRun != null`; requires run exists, is `RUNNING`, and has no observation yet; stores with `checkedAt = clock.millis()` via `recordObservation`; returns `{recorded:true, status, sourceUrl, value, summary}`.
  - All validation failures return `ToolResult.error(...)`; no partial writes and no scheduler calls on failed validation.
- Consumes: Task 1 `CronSchedule`, Task 2 `RunInfo`/`RunContext`, Task 3 `ScheduleStore`/models.

- [ ] **Step 1: Write failing tests**

`ScheduleRulesTest` covers invalid Cron, invalid/past runAt, timezone/DST next run, URL validation, baseline parsing, and `requireNextRun`.

`FakeScheduleScheduler`:

```kotlin
class FakeScheduleScheduler : ScheduleScheduler {
    val replaced = mutableListOf<Schedule>()
    val enqueuedNext = mutableListOf<Schedule>()
    val cancelled = mutableListOf<Long>()
    var cancelAllCount = 0
    override fun replace(schedule: Schedule) { replaced += schedule }
    override fun enqueueNext(schedule: Schedule) { enqueuedNext += schedule }
    override fun cancel(scheduleId: Long) { cancelled += scheduleId }
    override fun cancelAll() { cancelAllCount++ }
}
```

`ScheduleToolsTest` uses real `ScheduleStore` + real `AgentLoop` + `ScriptedModel` (no network) with `runInfo = { RunInfo(chatId = chatId, modelId = "model-a", clock = fixedClock) }` and registry with tools. Script the model to call a tool then answer; assert JSON results, actual store rows, scheduler calls, and model `requests[0].tools` contains all five foreground schedule tools. Include tests:
- create persists and calls `scheduler.replace`; bad cron/missing api key/past once/bad url return errors and leave store empty + scheduler empty; onScheduleCreated called once only on success.
- list returns created schedule fields including `chatId` and `lastRunStatus`.
- update changes cron/revision and calls cancel+replace; disabled update cancels; enabling completed once without runAt errors.
- pause clears nextRun/cancels; cancel deletes/cancels.
- record observation works in scheduled run context, fails outside context, fails without schedule run, second attempt same run fails, verified updates baseline, unavailable keeps verified baseline.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduleRulesTest' --tests '*ScheduleToolsTest' --console=plain`
Expected: FAIL (classes missing).

- [ ] **Step 3: Implement rules and tools**

Implement argument parsing from `JSONObject` with `has`/`isNull` checks so omitted fields preserve update values. For create/update compute next run with `ScheduleRules.requireNextRun`; convert `nextRunAt` epoch millis through `Instant.ofEpochMilli`, `ZoneId.of(timeZone)`, `CronSchedule.nextAfter`. Ensure `ScheduleRecordObservationTool` parses `JSONObject.NULL` as unavailable null. Add `fun existingScheduleJson(schedule: Schedule): JSONObject` shared inside `ScheduleTools.kt` for consistent fields (`id,chatId,title,prompt,kind,cron,runAt,timeZone,mode,modelId,enabled,revision,nextRunAt,completedAt,baseline`).

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduleRulesTest' --tests '*ScheduleToolsTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/schedule/ScheduleScheduler.kt app/src/main/java/ai/strawberry/schedule/ScheduleRules.kt app/src/main/java/ai/strawberry/tools/ScheduleTools.kt app/src/test/java/ai/strawberry/schedule app/src/test/java/ai/strawberry/tools/ScheduleToolsTest.kt
git commit -m "feat: add agent schedule tools"
```

---

### Task 5: Background prompt, chat events, presence, and notifications

**Files:**
- Create: `app/src/main/java/ai/strawberry/schedule/BackgroundPrompt.kt`
- Create: `app/src/main/java/ai/strawberry/store/ChatEvents.kt`
- Create: `app/src/main/java/ai/strawberry/notify/AppPresence.kt`
- Create: `app/src/main/java/ai/strawberry/notify/ScheduleNotifier.kt`
- Test: `app/src/test/java/ai/strawberry/schedule/BackgroundPromptTest.kt`
- Test: `app/src/test/java/ai/strawberry/notify/ScheduleNotifierTest.kt`
- Modify: `app/src/main/AndroidManifest.xml` (add `POST_NOTIFICATIONS`; `singleTop`; Application class is added in Task 8)

**Interfaces:**
- Produces:
  - `object BackgroundPrompt { fun build(schedule: Schedule): String }`
  - `class ChatEvents { val changed: SharedFlow<Long>; fun notifyChanged(chatId: Long) }`
  - `class AppPresence { fun setForeground(value: Boolean); fun setActiveChat(chatId: Long?); fun shouldNotify(chatId: Long): Boolean }`
  - `class ScheduleNotifier(private val context: Context, private val presence: AppPresence) { fun notify(chatId: Long, title: String, body: String, id: Int); companion object { const val EXTRA_CHAT_ID = "ai.strawberry.CHAT_ID"; const val CHANNEL_ID = "scheduled_updates" } }`
  - `notify` creates channel `scheduled_updates` (“Scheduled updates”), checks permission on API 33+ (`POST_NOTIFICATIONS`), returns silently if denied or `!presence.shouldNotify(chatId)`, builds a notification with title/body and `PendingIntent` targeting `MainActivity` with `EXTRA_CHAT_ID` and `FLAG_ACTIVITY_SINGLE_TOP or FLAG_ACTIVITY_CLEAR_TOP`, using `android.R.drawable.ic_dialog_info` as small icon for now.
- Consumes: Task 3 `Schedule`/`Observation`.

- [ ] **Step 1: Write failing tests**

`BackgroundPromptTest` asserts:
```kotlin
assertTrue(prompt.contains("Scheduled task: University updates"))
assertTrue(prompt.contains("Check the portal for new quizzes."))
assertTrue(prompt.contains("monitor"))
assertTrue(prompt.contains("reply exactly NO_REPLY"))
assertTrue(prompt.contains("Your sister's quiz is on Friday."))
// report prompt contains "report" and "always send the requested update"
// no-baseline prompt contains "none yet"/no baseline wording and still includes sign-in/CAPTCHA note
```
`ScheduleNotifierTest` Robolectric `@Config(sdk=[35])`:
- grant notifications (`ShadowApplication`/`shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)`), create `AppPresence`, call notify; assert channel exists, posted notification title/body/extras, and contentIntent's saved intent has `EXTRA_CHAT_ID`.
- with presence foreground + active chat equal -> no notification; foreground other chat -> notification.
- deny permission -> no crash, no notification.
- quiet/normal notifier tests are executor-level in later tasks.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*BackgroundPromptTest' --tests '*ScheduleNotifierTest' --console=plain`
Expected: FAIL.

- [ ] **Step 3: Implement prompt/events/presence/notifier and manifest permission**

`BackgroundPrompt.build` uses the exact spec rules: schedule title/prompt, mode line, previous baseline (source URL/value/summary or none yet), final message rules (`NO_REPLY` only in monitor, report always sends), no recursive scheduling, sign-in/CAPTCHA short explanation. `ChatEvents` uses `MutableSharedFlow<Long>(extraBufferCapacity = 32)` and `tryEmit`. `AppPresence` stores `@Volatile` fields; `shouldNotify(chatId) = !(foreground && activeChat == chatId)`. Add `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />` and `android:launchMode="singleTop"` to MainActivity in manifest.

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*BackgroundPromptTest' --tests '*ScheduleNotifierTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/schedule/BackgroundPrompt.kt app/src/main/java/ai/strawberry/store/ChatEvents.kt app/src/main/java/ai/strawberry/notify app/src/main/AndroidManifest.xml app/src/test/java/ai/strawberry/schedule/BackgroundPromptTest.kt app/src/test/java/ai/strawberry/notify
git commit -m "feat: add schedule prompt notifications and presence gate"
```

---

### Task 6: Stored background execution workflow

**Files:**
- Create: `app/src/main/java/ai/strawberry/schedule/BackgroundAgent.kt`
- Create: `app/src/main/java/ai/strawberry/schedule/ScheduledRunExecutor.kt`
- Modify: `app/src/main/java/ai/strawberry/store/ChatStore.kt` (`saveMessage` returns `Long`)
- Test: `app/src/test/java/ai/strawberry/schedule/ScheduledRunExecutorTest.kt`
- Modify: `app/src/test/java/ai/strawberry/store/ChatStoreTest.kt` (assert inserted id is non-zero/sequential)

**Interfaces:**
- Produces:
  - `interface BackgroundAgent { suspend fun run(prompt: String): String; fun close() {} }`
  - `fun interface BackgroundAgentFactory { fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent }`
  - `class ScheduledRunExecutor(private val chatStore: ChatStore, private val scheduleStore: ScheduleStore, private val scheduler: ScheduleScheduler, private val notifier: ScheduleNotifier, private val chatEvents: ChatEvents, private val agentFactory: BackgroundAgentFactory, private val clock: Clock = Clock.systemDefaultZone()) { suspend fun execute(input: ScheduleWorkerInput) }`
  - `ChatStore.saveMessage(...): Long` returns inserted row id.
- Consumes: Tasks 2–5 plus `ChatStore`, `ScheduleStore`, `ScheduleScheduler`, `BackgroundPrompt`, `ScheduleNotifier`, `ChatEvents`.

- [ ] **Step 1: Write failing tests**

`ScheduledRunExecutorTest` grants `POST_NOTIFICATIONS` in `@Before` and uses real `ScheduleStore`, real `ChatStore`, real `ScheduleNotifier`/`AppPresence` (Robolectric app), `ChatEvents`, `FakeScheduleScheduler`, fixed clock, and a `RecordingAgentFactory` whose `BackgroundAgent` records prompt/close and returns scripted text or throws. Test cases/assertions:
- stale/disabled/missing/revision-mismatch input: no run inserted, factory not called, no chat/notification.
- overlap (`startRun` existing active): executing due input inserts `SKIPPED` run, factory not called, `scheduler.enqueueNext` called for next run.
- report success: assistant message saved in bound chat, run `SUCCEEDED`, `messageId == saved id`, `chatEvents.changed` emits chat id, notification posted when presence allows, recurring schedule `nextRunAt` advanced and `scheduler.enqueueNext` called, agent closed.
- monitor `NO_REPLY` (trim/case-insensitive): no message saved, no notification, no chat event, run succeeded, agent closed, next run scheduled.
- failure (agent throws `IOException("offline")`): one assistant message with schedule title + plain reason, run `FAILED`, linked messageId, notification posted, next run scheduled, agent closed.
- cancellation (`CancellationException`): rethrown, run `CANCELLED`, no chat message/notification, no next schedule, agent closed.
- revision changed during run (update store row to revision+1 before agent returns): no message/notification, run `CANCELLED`, next schedule untouched, agent closed.
- one-time success: schedule becomes disabled/completedAt set/nextRun null; no `enqueueNext`.
- notification permission denied: report run still saves the assistant message and links the run, but no notification is posted.
- missing agent factory failure (factory throws `IllegalStateException("No API key is saved.")`) produces failure message and next run.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduledRunExecutorTest' --console=plain`
Expected: FAIL.

- [ ] **Step 3: Implement executor and ChatStore return id**

Executor flow exactly per spec:
1. Load schedule; verify exists/enabled/revision/due (`nextRunAt` null or `scheduledFor` stale -> no-op). If `activeRun(scheduleId) != null`: `recordSkippedRun`, advance next, `scheduler.enqueueNext`, return.
2. Insert `startRun` (now = clock.millis()).
3. If schedule is `MONITOR` and `latestRun` baseline? use `schedule.baseline`; call `agentFactory.create(schedule, run, schedule.baseline)` inside try. If factory throws handled as failure (no agent to close).
4. `BackgroundPrompt.build(schedule)` -> `agent.run(prompt)`; close agent in `finally`.
5. On result: re-read schedule; if missing/revision changed -> finish `CANCELLED` (no message/notification/next). If monitor and answer.trim().equals("NO_REPLY", ignoreCase = true) -> finish `SUCCEEDED`, schedule next, return. If answer blank -> failure path. Else `chatStore.saveMessage(schedule.chatId, "assistant", answer)` -> `messageId`; finish `SUCCEEDED(messageId)`, emit chat event, notify with messageId.toInt(); advance+enqueue next.
6. Failure path: save `I couldn't run "${schedule.title}" because ...` plain reason (`IOException` -> "the network request failed"; `IllegalStateException` message if nonblank; otherwise "something went wrong"); link messageId; finish `FAILED`; emit/notify; advance+enqueue next.
7. Cancellation: `CancellationException` -> withContext(NonCancellable) finish `CANCELLED`; rethrow; no chat/notification/next.
8. `advanceNext(schedule, now)`: reload latest; if revision changed/missing return; recurring compute `CronSchedule.parse(schedule.cron!!).nextAfter(Instant.ofEpochMilli(now), ZoneId.of(schedule.timeZone))` -> `nextRunAt`; `advanceSchedule(id, revision, next, enabled=true, completedAt=null, now)`; then `scheduler.enqueueNext(updated)` if next != null. One-time -> `advanceSchedule(id, revision, null, enabled=false, completedAt=now, now)`.
Ensure `ChatStore.saveMessage` returns `long` from `insertOrThrow`; update tests/callers compile.

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduledRunExecutorTest' --tests '*ChatStoreTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/schedule/BackgroundAgent.kt app/src/main/java/ai/strawberry/schedule/ScheduledRunExecutor.kt app/src/main/java/ai/strawberry/store/ChatStore.kt app/src/test/java/ai/strawberry/schedule/ScheduledRunExecutorTest.kt app/src/test/java/ai/strawberry/store/ChatStoreTest.kt
git commit -m "feat: execute scheduled runs and deliver chat messages"
```

---

### Task 7: Production background agent factory + end-to-end monitor flow

**Files:**
- Modify: `app/src/main/java/ai/strawberry/browse/AndroidWebViewEngine.kt` (add `suspend fun close()` destroying the WebView on main thread)
- Create: `app/src/main/java/ai/strawberry/schedule/ProductionBackgroundAgentFactory.kt`
- Test: `app/src/test/java/ai/strawberry/schedule/ScheduledRunMonitorTest.kt`

**Interfaces:**
- Produces:
  - `AndroidWebViewEngine.close()` — `withContext(Dispatchers.Main)` + `mutex.withLock` destroying `current` if present and setting it null; safe if never created.
  - `class ProductionBackgroundAgentFactory(context: Context, private val prefs: SharedPreferences, private val secure: SecurePrefs, private val scheduleStore: ScheduleStore, private val clock: Clock = Clock.systemDefaultZone(), private val zone: ZoneId = ZoneId.systemDefault(), private val modelFactory: (String, String) -> ChatModel = { apiKey, sessionId -> GoApiClient(GO_API_ENDPOINT, apiKey, sessionId) }, private val webEngineFactory: () -> AndroidWebViewEngine = { AndroidWebViewEngine(context.applicationContext) }) : BackgroundAgentFactory`
  - Define `internal const val GO_API_ENDPOINT = "https://opencode.ai/zen/go/v1/chat/completions"` in `ProductionBackgroundAgentFactory.kt`; Task 8's `AppContainer` and MainActivity reuse it.
  - Factory creates hidden browser stack: `PageCache`, `FastFetcher(OkHttpClient().newBuilder().cookieJar(WebViewCookieJar()).build())`, `DdgSearcher(OkHttpClient())`, `FetchEngine(..., engine, ChallengeDetector(), cache, AssistGateway { false })`; registry contains `WebSearchTool`, `VisitTool`, `FindOnPageTool`, `InteractTool`, `ScheduleRecordObservationTool(scheduleStore, clock)` and no schedule management tools; `SystemPrompt.text(clock.instant().atZone(zone))`; `RunInfo(chatId=schedule.chatId, modelId=modelId, scheduleRun=ScheduleRunContext(schedule.id, run.id), clock=clock)`.
- Consumes: Tasks 1–6; `SecurePrefs`, `AppPrefs.defaultModel`, `AppPrefs.sessionId`, `FastFetcher`, `DdgSearcher`, `FetchEngine`, `AndroidWebViewEngine`, `WebViewCookieJar`.

- [ ] **Step 1: Write failing monitor integration tests**

`ScheduledRunMonitorTest` uses real `ScheduleStore`, real `ChatStore`, real `ScheduledRunExecutor`, real `ProductionBackgroundAgentFactory` with `ScriptedModel`, fixed clock/UTC, fake scheduler, real notifier with permission granted. ScriptedModel requests are inspected. Cases:
- First monitor run without baseline: Step.Tool `schedule_record_observation` verified `{sourceUrl:"https://uni.example", value:"quiz-1", summary:"Quiz 1"}` then Step.Answer `"Baseline saved."`; configure schedule via store with no baseline; assert request system prompt contains `"personal assistant"` and time, user prompt contains prompt + mode + no baseline; tool schema names include `schedule_record_observation`, `visit`, etc. and **exclude** `schedule_create/update/pause/cancel`; store baseline updated; chat message saved; notification posted.
- Unchanged monitor run: baseline `quiz-1`; script tool verified `quiz-1` then Answer `" NO_REPLY "`; assert no new chat message, no notification, run succeeded, schedule baseline remains `quiz-1`, next run scheduled.
- Changed monitor run: baseline `quiz-1`; script tool verified `quiz-2` then Answer `"The quiz moved to Friday."`; assert message saved, notification posted, baseline value now `quiz-2`.
- Unavailable run: baseline `quiz-1`; script tool unavailable `{sourceUrl, value:null, summary:"Portal down"}` then Answer `"NO_REPLY"`; assert baseline still verified value `quiz-1`, run observation unavailable, no chat message.
- Report mode: script Answer `"Daily digest."`; assert saved and notification posted. Also report mode returning `"NO_REPLY"` is still saved (suppression only monitor).
- Missing API key: `secure` has no key; executor failure message mentions no API key and next run is scheduled.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduledRunMonitorTest' --console=plain`
Expected: FAIL.

- [ ] **Step 3: Implement factory and engine close**

Build the background loop as specified. Resolve model id `schedule.modelId.ifBlank { AppPrefs.defaultModel(prefs) }`; API key `secure.apiKey().orEmpty()`; if blank throw `IllegalStateException("No API key is saved.")` so executor turns it into a chat failure. Use `agent.run(prompt)` calling `loop.run(modelId, ChatMessage("user", prompt), emptyList()) { }`; `close()` calls `runBlocking { withContext(NonCancellable) { engine.close() } }` or return non-suspending close via a `runBlocking(Dispatchers.Main.immediate)`; ensure destroy happens even if WebView was never created. Do not leak the synthetic prompt into chat.

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*ScheduledRunMonitorTest' --tests '*ScheduledRunExecutorTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/browse/AndroidWebViewEngine.kt app/src/main/java/ai/strawberry/schedule/ProductionBackgroundAgentFactory.kt app/src/test/java/ai/strawberry/schedule/ScheduledRunMonitorTest.kt
git commit -m "feat: run scheduled monitor checks through real agent tools"
```

---

### Task 8: WorkManager scheduler, worker, app container

**Files:**
- Create: `app/src/main/java/ai/strawberry/schedule/WorkManagerScheduleScheduler.kt`
- Create: `app/src/main/java/ai/strawberry/schedule/ScheduleWorker.kt`
- Create: `app/src/main/java/ai/strawberry/StrawberryApp.kt`
- Create: `app/src/main/java/ai/strawberry/AppContainer.kt`
- Modify: `app/src/main/AndroidManifest.xml` (add `android:name=".StrawberryApp"`)
- Test: `app/src/test/java/ai/strawberry/schedule/WorkManagerScheduleSchedulerTest.kt`
- Test: `app/src/test/java/ai/strawberry/schedule/ScheduleWorkerTest.kt`

**Interfaces:**
- Produces:
  - `class WorkManagerScheduleScheduler(private val context: Context, private val workManager: WorkManager = WorkManager.getInstance(context.applicationContext)) : ScheduleScheduler`
    - `replace(schedule)`: `cancelAllWorkByTag("schedule-${id}")`, then if `nextRunAt != null` enqueue unique work name `strawberry-schedule-${id}-${schedule.revision}-${nextRunAt}` with `ExistingWorkPolicy.KEEP`, tag `schedule-${id}` and `strawberry-schedule`, input `scheduleId`, `revision`, `scheduledFor = nextRunAt`, initial delay `max(0, nextRunAt - clock.millis())`, constraint `NetworkType.CONNECTED`, using `ScheduleWorker`.
    - `enqueueNext(schedule)`: enqueue next occurrence without cancelling current work (same unique name/input/constraint).
    - `cancel(scheduleId)`: `cancelAllWorkByTag("schedule-$scheduleId")`.
    - `cancelAll()`: `cancelAllWorkByTag("strawberry-schedule")`.
    - Constructor clock parameter `private val clock: Clock = Clock.systemUTC()` for tests.
  - `class ScheduleWorker(appContext: Context, params: WorkerParameters, private val executor: ScheduledRunExecutor) : CoroutineWorker(appContext, params)` reads input keys `scheduleId`, `revision`, `scheduledFor`, calls `executor.execute(ScheduleWorkerInput(...))`, returns `Result.success()`; invalid/missing input returns `Result.success()` without side effects; `CancellationException` rethrown.
  - `class StrawberryApp : Application(), Configuration.Provider` with `lateinit var container: AppContainer`; `onCreate` creates `AppContainer(this)`; `workManagerConfiguration` uses `container.workerFactory`.
  - `class AppContainer(context: Context, private val clock: Clock = Clock.systemDefaultZone(), private val zone: ZoneId = ZoneId.systemDefault(), keyProvider: KeyProvider = KeystoreKeyProvider(), private val schedulerOverride: ScheduleScheduler? = null, modelFactory: ((String, String) -> ChatModel)? = null)` with fields:
    - `appContext`, `prefs`, `secure`, `chatStore`, `scheduleStore`, `chatEvents`, `presence`, `notifier`, `scheduler`, `clock`, `zone`
    - `scheduledRunExecutor = ScheduledRunExecutor(chatStore, scheduleStore, scheduler, notifier, chatEvents, ProductionBackgroundAgentFactory(appContext, prefs, secure, scheduleStore, clock, zone, modelFactory ?: { key, session -> GoApiClient(GO_API_ENDPOINT, key, session) }), clock)`
    - `fun foregroundScheduleTools(onScheduleCreated: () -> Unit = {}): List<Tool>` returns create/list/update/pause/cancel tools wired to `scheduleStore`, `scheduler`, `{ secure.apiKey() != null }`, `clock`, `{ zone }`, and callback.
    - `fun clearSchedules() { scheduleStore.clearAll(); scheduler.cancelAll() }`
    - `val workerFactory: WorkerFactory` creating `ScheduleWorker(appContext, params, scheduledRunExecutor)` for `ScheduleWorker::class.java.name`.
- Consumes: all prior tasks.

- [ ] **Step 1: Write failing tests**

`WorkManagerScheduleSchedulerTest` (`WorkManagerTestInitHelper.initializeTestWorkManager(app)` in `@Before` with test `Configuration`):
- `replace` with nextRun 10s ahead: WorkManager unique work exists with tag `schedule-7`, input scheduleId/revision/scheduledFor, initial delay ~10s, connected network constraint.
- `replace` second time for same id cancels/replaces old work (old work gone/new input matches revision).
- `enqueueNext` leaves current running/pending work intact (or enqueues second unique work with next occurrence) and creates next unique work.
- `cancel(7)` removes work tagged schedule-7; `cancelAll()` removes global tag work.

`ScheduleWorkerTest` uses `TestListenableWorkerBuilder`/Robolectric with a `StrawberryApp` test `AppContainer` constructed with fake scheduler/keyProvider/scripted model; verify:
- worker with valid input runs executor through `AppContainer` and saves reply/next wakeup (or use `workerFactory` direct creation + `doWork`).
- missing/invalid input returns success without changing stores.
- `ScheduleWorker` cancellation rethrows/returns proper result.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*WorkManagerScheduleSchedulerTest' --tests '*ScheduleWorkerTest' --console=plain`
Expected: FAIL.

- [ ] **Step 3: Implement scheduler, worker, app, container**

Implement as above. `AppContainer` should avoid WorkManager initialization surprises in unit tests by allowing `schedulerOverride`; `StrawberryApp` manifest entry. Reuse `GO_API_ENDPOINT` from `ProductionBackgroundAgentFactory.kt`. Ensure tags and input data keys are constants in `ScheduleWorker` companion. WorkerFactory only handles `ScheduleWorker`; returns null for others.

- [ ] **Step 4: Run tests and commit**

Run: `./gradlew :app:testDebugUnitTest --tests '*WorkManagerScheduleSchedulerTest' --tests '*ScheduleWorkerTest' --console=plain`
Expected: PASS.

```bash
git add app/src/main/java/ai/strawberry/schedule/WorkManagerScheduleScheduler.kt app/src/main/java/ai/strawberry/schedule/ScheduleWorker.kt app/src/main/java/ai/strawberry/StrawberryApp.kt app/src/main/java/ai/strawberry/AppContainer.kt app/src/main/AndroidManifest.xml app/src/test/java/ai/strawberry/schedule/WorkManagerScheduleSchedulerTest.kt app/src/test/java/ai/strawberry/schedule/ScheduleWorkerTest.kt
git commit -m "feat: wire WorkManager scheduling and background worker"
```

---

### Task 9: Foreground wiring, notification deep link, live chat refresh, and full verification

**Files:**
- Modify: `app/src/main/java/ai/strawberry/MainActivity.kt`
- Modify: `app/src/main/java/ai/strawberry/ui/ChatViewModel.kt`
- Modify: `app/src/main/java/ai/strawberry/ui/SettingsScreen.kt`
- Modify: `app/src/main/java/ai/strawberry/AppPrefs.kt` (notification-asked flag)
- Modify: `app/src/test/java/ai/strawberry/AppFlowTest.kt` (initialize WorkManager in test rule if required after AppContainer)
- Modify: `app/src/test/java/ai/strawberry/ui/SettingsScreenTest.kt` (dialog mentions scheduled checks)
- Test: `app/src/test/java/ai/strawberry/ui/ChatViewModelTest.kt` (`refreshFromStore`)
- Test: `app/src/test/java/ai/strawberry/AppContainerTest.kt`
- Test: `app/src/test/java/ai/strawberry/MainActivityDeepLinkTest.kt`

**Interfaces:**
- Produces:
  - `ChatViewModel.refreshFromStore(chatId: Long)` refreshes `transcript` from store when open chat matches; leaves state otherwise.
  - `AppPrefs.NOTIFICATION_ASKED`, `AppPrefs.notificationPermissionAsked(prefs)`, `AppPrefs.setNotificationPermissionAsked(prefs)`.
  - MainActivity uses `(applicationContext as StrawberryApp).container`; registers `registerForActivityResult(ActivityResultContracts.RequestPermission())`; requests POST_NOTIFICATIONS once when `foregroundScheduleTools` fires `onScheduleCreated`; wires `runInfo = { model -> RunInfo(chatId = chatViewModel.state.value.chatId, modelId = model, clock = container.clock) }`; presence updates (`onStart` foreground true, `onStop` false; Compose `LaunchedEffect(screen, chatState.chatId)` sets active chat when screen Chat); collects `container.chatEvents.changed` to refresh `ChatsViewModel` and call `chatViewModel.refreshFromStore(chatId)`; notification tap intent `ScheduleNotifier.EXTRA_CHAT_ID` opens that chat in `onCreate`/`onNewIntent`; `SettingsViewModel` clear callback calls `chatViewModel.clearHistory(); container.clearSchedules()`.
  - Settings clear dialog copy: `"This removes every conversation and scheduled check stored on this device. This can't be undone."`
- Consumes: Tasks 1–8.

- [ ] **Step 1: Write failing tests**

- `ChatViewModelTest`: open chat, insert background assistant message directly into `ChatStore`, call `refreshFromStore(chatId)`, assert transcript contains it; call with a different chat id leaves transcript unchanged.
- `SettingsScreenTest`: update clear-history test to assert dialog includes `"scheduled check"`.
- `AppContainerTest`: construct `AppContainer` with fake `ScheduleScheduler`, fake `KeyProvider`, no-op model factory; insert a schedule, call `clearSchedules()`, assert schedule store empty and `FakeScheduleScheduler.cancelAllCount == 1`; assert `foregroundScheduleTools()` names are the five management tools (not record-observation).
- `MainActivityDeepLinkTest` (Robolectric): seed a chat in `ChatStore`; launch `MainActivity` with intent extra `ScheduleNotifier.EXTRA_CHAT_ID`; assert the activity opens that chat (`chatViewModel.state.value.chatId == seededChatId`). Also test `onNewIntent` path if feasible with ActivityController.
- `AppFlowTest`: add WorkManager test initialization if the new Application/AppContainer requires it so existing whole-app navigation tests remain green.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew :app:testDebugUnitTest --tests '*ChatViewModelTest' --tests '*SettingsScreenTest' --tests '*AppContainerTest' --tests '*MainActivityDeepLinkTest' --tests '*AppFlowTest' --console=plain`
Expected: FAIL (new wiring/methods missing).

- [ ] **Step 3: Implement foreground wiring and copy**

Refactor MainActivity to use `AppContainer` for stores/secure/prefs/scheduler/schedule tools; keep existing visible browser engine and assist flow behavior unchanged. In the `AgentRunner` closure, append `container.foregroundScheduleTools(onScheduleCreated = { requestNotificationPermissionIfNeeded() })` to the tool list and pass dynamic `systemPrompt`/`runInfo` to `AgentLoop`. Add `refreshFromStore`; add chat-event collection; add presence and deep-link handling; update Settings clear callback and dialog text; add `AppPrefs` flag helpers. Ensure MainActivity still builds `GoApiClient` for foreground model with `AppPrefs.sessionId(prefs)` and secure key.

- [ ] **Step 4: Run targeted tests, full suite, and build**

Run:
```bash
./gradlew :app:testDebugUnitTest --tests '*ChatViewModelTest' --tests '*SettingsScreenTest' --tests '*AppContainerTest' --tests '*MainActivityDeepLinkTest' --tests '*AppFlowTest' --console=plain
./gradlew :app:testDebugUnitTest --console=plain
./gradlew :app:assembleDebug --console=plain
```
Expected: all tests pass (existing 220 tests plus new schedule tests), debug APK builds.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/ai/strawberry/MainActivity.kt app/src/main/java/ai/strawberry/ui/ChatViewModel.kt app/src/main/java/ai/strawberry/ui/SettingsScreen.kt app/src/main/java/ai/strawberry/AppPrefs.kt app/src/test/java/ai/strawberry
git commit -m "feat: wire scheduled checks into the app"
```
