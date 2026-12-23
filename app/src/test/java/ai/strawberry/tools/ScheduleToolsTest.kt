package ai.strawberry.tools

import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.RunInfo
import ai.strawberry.agent.ScheduleRunContext
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.net.ChatMessage
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.schedule.Observation
import ai.strawberry.schedule.ObservationStatus
import ai.strawberry.schedule.RunStatus
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.schedule.ScheduleStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleToolsTest {

    private lateinit var store: ScheduleStore
    private lateinit var scheduler: FakeScheduleScheduler
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, ZoneOffset.UTC)
    private val chatId = 7L
    private var createdCount = 0

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry_schedules.db")
        store = ScheduleStore(app)
        scheduler = FakeScheduleScheduler()
        createdCount = 0
    }

    private fun managementTools(hasKey: Boolean = true): List<Tool> = listOf(
        ScheduleCreateTool(store, scheduler, { hasKey }, clock, { ZoneOffset.UTC }, { createdCount++ }),
        ScheduleListTool(store),
        ScheduleUpdateTool(store, scheduler, clock, { ZoneOffset.UTC }),
        SchedulePauseTool(store, scheduler, clock),
        ScheduleCancelTool(store, scheduler),
    )

    private fun info(run: ScheduleRunContext? = null, forChatId: Long = chatId): RunInfo =
        RunInfo(chatId = forChatId, modelId = "model-a", scheduleRun = run, clock = clock)

    private fun call(
        name: String,
        args: JSONObject,
        info: RunInfo = info(),
        registryTools: List<Tool> = managementTools(),
        includeRecordTool: Boolean = true,
    ): JSONObject {
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(name, args),
            ScriptedModel.Step.Answer("done"),
        )
        val registry = ToolRegistry(
            registryTools + if (includeRecordTool) listOf(ScheduleRecordObservationTool(store, clock)) else emptyList(),
        )
        val loop = AgentLoop(model, registry, systemPrompt = "test prompt", runInfo = { info })
        runBlocking { loop.run("model-a", ChatMessage("user", "go"), emptyList()) {} }
        val toolMessage = model.requests.last().messages.last()
        assertEquals("tool", toolMessage.role)
        return JSONObject(toolMessage.content)
    }

    private fun createArgs() = JSONObject()
        .put("title", "Uni updates")
        .put("prompt", "Check the portal for new quizzes.")
        .put("kind", "recurring")
        .put("cron", "0 9 * * *")
        .put("timeZone", "Europe/Berlin")
        .put("mode", "monitor")
        .put(
            "baselineObservation",
            JSONObject()
                .put("status", "verified")
                .put("sourceUrl", "https://uni.example")
                .put("value", "q1")
                .put("summary", "Quiz 1"),
        )

    @Test
    fun `foreground tool schemas contain the five management tools but not record observation`() {
        val model = ScriptedModel(ScriptedModel.Step.Answer("done"))
        val loop = AgentLoop(model, ToolRegistry(managementTools()), systemPrompt = "p", runInfo = { info() })
        runBlocking { loop.run("model-a", ChatMessage("user", "hi"), emptyList()) {} }

        val names = (0 until model.requests[0].tools.length()).map {
            model.requests[0].tools.getJSONObject(it).getJSONObject("function").getString("name")
        }.toSet()
        assertEquals(
            setOf("schedule_create", "schedule_list", "schedule_update", "schedule_pause", "schedule_cancel"),
            names,
        )
    }

    @Test
    fun `create persists and calls scheduler replace`() {
        val result = call("schedule_create", createArgs())

        assertFalse(result.has("error"))
        val id = result.getLong("id")
        assertEquals("Uni updates", result.getString("title"))
        assertEquals("recurring", result.getString("kind"))
        assertEquals("monitor", result.getString("mode"))
        assertEquals(chatId, result.getLong("chatId"))
        assertEquals(1, result.getInt("revision"))
        assertTrue(result.getBoolean("enabled"))

        val saved = store.get(id)!!
        assertEquals(chatId, saved.chatId)
        assertEquals("model-a", saved.modelId)
        assertEquals("0 9 * * *", saved.cron)
        assertEquals(Instant.parse("2026-12-24T08:00:00Z").toEpochMilli(), saved.nextRunAt)
        assertEquals("q1", saved.baseline!!.value)
        assertEquals(fixedInstant.toEpochMilli(), saved.baseline!!.checkedAt)
        assertEquals(listOf(saved), scheduler.replaced)
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(1, createdCount)
    }

    @Test
    fun `create validation failures leave store and scheduler empty`() {
        val badCron = call("schedule_create", createArgs().put("cron", "61 * * * *"))
        assertTrue(badCron.has("error"))
        assertTrue(badCron.getString("error").contains("cron", ignoreCase = true))

        val noKey = call(
            "schedule_create",
            createArgs(),
            registryTools = managementTools(hasKey = false),
        )
        assertTrue(noKey.has("error"))
        assertTrue(noKey.getString("error").contains("API key", ignoreCase = true))

        val pastOnce = call(
            "schedule_create",
            createArgs()
                .put("kind", "once")
                .put("runAt", "2020-01-01T00:00:00Z"),
        )
        assertTrue(pastOnce.has("error"))
        assertTrue(pastOnce.getString("error").contains("future", ignoreCase = true))

        val group = call(
            "schedule_create",
            createArgs(),
            info = info().copy(isGroupThread = true),
        )
        assertTrue(group.has("error"))
        assertTrue(group.getString("error").contains("direct chat", ignoreCase = true))

        val badBaseline = call(
            "schedule_create",
            createArgs().put(
                "baselineObservation",
                JSONObject()
                    .put("status", "verified")
                    .put("sourceUrl", "ftp://bad.example")
                    .put("value", "q1")
                    .put("summary", "Quiz"),
            ),
        )
        assertTrue(badBaseline.has("error"))
        assertTrue(badBaseline.getString("error").contains("url", ignoreCase = true))

        assertTrue(store.list().isEmpty())
        assertTrue(scheduler.replaced.isEmpty())
        assertTrue(scheduler.cancelled.isEmpty())
        assertEquals(0, createdCount)
    }

    @Test
    fun `list returns schedule fields and last run status`() {
        val s = store.create(
            chatId, "Digest", "Send digest", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 1000L, null, now = 100L,
        )

        val first = call("schedule_list", JSONObject()).getJSONArray("schedules").getJSONObject(0)
        assertEquals(s.id, first.getLong("id"))
        assertEquals(chatId, first.getLong("chatId"))
        assertEquals("Digest", first.getString("title"))
        assertEquals("Send digest", first.getString("prompt"))
        assertEquals("report", first.getString("mode"))
        assertTrue(first.isNull("lastRunStatus"))

        val run = store.startRun(s.id, 1, 1000L, now = 200L)
        store.finishRun(run.id, RunStatus.SUCCEEDED, now = 300L)
        val second = call("schedule_list", JSONObject()).getJSONArray("schedules").getJSONObject(0)
        assertEquals("SUCCEEDED", second.getString("lastRunStatus"))
    }

    @Test
    fun `update changes cron and revision, calls cancel then replace`() {
        val s = store.create(
            chatId, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "Europe/Berlin", ScheduleMode.REPORT, "model-a", 1234L, null, now = 100L,
        )
        scheduler.cancelled.clear()
        scheduler.replaced.clear()

        val result = call(
            "schedule_update",
            JSONObject().put("id", s.id).put("cron", "0 10 * * *"),
        )

        assertFalse(result.has("error"))
        assertEquals(2, result.getInt("revision"))
        assertEquals("0 10 * * *", result.getString("cron"))
        val updated = store.get(s.id)!!
        assertEquals(2, updated.revision)
        assertEquals("0 10 * * *", updated.cron)
        assertEquals(Instant.parse("2026-12-24T09:00:00Z").toEpochMilli(), updated.nextRunAt)
        assertEquals(listOf(s.id), scheduler.cancelled)
        assertEquals(listOf(updated), scheduler.replaced)

        scheduler.cancelled.clear()
        scheduler.replaced.clear()
        val disabledResult = call(
            "schedule_update",
            JSONObject().put("id", s.id).put("enabled", false),
        )
        assertFalse(disabledResult.has("error"))
        val disabled = store.get(s.id)!!
        assertFalse(disabled.enabled)
        assertNull(disabled.nextRunAt)
        assertEquals(3, disabled.revision)
        assertEquals(fixedInstant.toEpochMilli(), disabled.updatedAt)
        assertEquals(listOf(s.id), scheduler.cancelled)
        assertTrue(scheduler.replaced.isEmpty())
    }

    @Test
    fun `update rejects enabling completed one-time without new runAt`() {
        val runAt = fixedInstant.plusSeconds(3600).toEpochMilli()
        val once = store.create(
            chatId, "Remind", "Remind me", ScheduleKind.ONCE, null, runAt,
            "UTC", ScheduleMode.REPORT, "model-a", runAt, null, now = 100L,
        )
        store.advanceSchedule(
            once.id, once.revision, null, enabled = false,
            completedAt = fixedInstant.toEpochMilli(), now = fixedInstant.toEpochMilli(),
        )
        scheduler.cancelled.clear()
        scheduler.replaced.clear()

        val result = call("schedule_update", JSONObject().put("id", once.id).put("enabled", true))
        assertTrue(result.has("error"))
        assertTrue(result.getString("error").contains("runAt", ignoreCase = true))
        val saved = store.get(once.id)!!
        assertFalse(saved.enabled)
        assertEquals(1, saved.revision)
        assertTrue(scheduler.cancelled.isEmpty())
        assertTrue(scheduler.replaced.isEmpty())
    }

    @Test
    fun `pause clears next run and cancel deletes row`() {
        val s = store.create(
            chatId, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 5000L, null, now = 100L,
        )
        scheduler.cancelled.clear()
        scheduler.replaced.clear()

        val paused = call("schedule_pause", JSONObject().put("id", s.id))
        assertFalse(paused.has("error"))
        assertFalse(paused.getBoolean("enabled"))
        assertTrue(paused.isNull("nextRunAt"))
        assertEquals(2, paused.getInt("revision"))
        val saved = store.get(s.id)!!
        assertFalse(saved.enabled)
        assertNull(saved.nextRunAt)
        assertEquals(2, saved.revision)
        assertEquals(fixedInstant.toEpochMilli(), saved.updatedAt)
        assertEquals(listOf(s.id), scheduler.cancelled)
        assertTrue(scheduler.replaced.isEmpty())

        val cancelled = call("schedule_cancel", JSONObject().put("id", s.id))
        assertFalse(cancelled.has("error"))
        assertEquals(s.id, cancelled.getLong("cancelled"))
        assertNull(store.get(s.id))
        assertEquals(listOf(s.id, s.id), scheduler.cancelled)
    }

    @Test
    fun `management tools are scoped to the active chat`() {
        val mine = store.create(
            chatId, "Mine", "Check mine", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 5000L, null, now = 100L,
        )
        val other = store.create(
            chatId + 1, "Other", "Check other", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 5000L, null, now = 100L,
        )

        val listed = call("schedule_list", JSONObject()).getJSONArray("schedules")
        assertEquals(1, listed.length())
        assertEquals(mine.id, listed.getJSONObject(0).getLong("id"))

        val otherListed = call("schedule_list", JSONObject(), info(forChatId = chatId + 1))
            .getJSONArray("schedules")
        assertEquals(1, otherListed.length())
        assertEquals(other.id, otherListed.getJSONObject(0).getLong("id"))

        val update = call("schedule_update", JSONObject().put("id", other.id).put("title", "Hijacked"))
        assertTrue(update.has("error"))
        val pause = call("schedule_pause", JSONObject().put("id", other.id))
        assertTrue(pause.has("error"))
        val cancel = call("schedule_cancel", JSONObject().put("id", other.id))
        assertTrue(cancel.has("error"))

        val saved = store.get(other.id)!!
        assertEquals("Other", saved.title)
        assertTrue(saved.enabled)
        assertEquals(1, saved.revision)
    }

    @Test
    fun `create scheduler failure rolls back schedule and returns tool error`() {
        scheduler.onReplace = { throw IllegalStateException("scheduler unavailable") }

        val result = call("schedule_create", createArgs())

        assertTrue(result.has("error"))
        assertTrue(result.getString("error").contains("scheduler unavailable"))
        assertTrue(store.list().isEmpty())
        assertEquals(0, createdCount)
    }

    @Test
    fun `update scheduler failure rolls back schedule and returns tool error`() {
        val s = store.create(
            chatId, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 1234L, null, now = 100L,
        )
        scheduler.onReplace = { candidate ->
            if (candidate.revision == 2) throw IllegalStateException("scheduler unavailable")
        }

        val result = call("schedule_update", JSONObject().put("id", s.id).put("cron", "0 10 * * *"))

        assertTrue(result.has("error"))
        assertTrue(result.getString("error").contains("scheduler unavailable"))
        assertEquals(s, store.get(s.id))
    }

    @Test
    fun `pause and cancel scheduler failures leave storage untouched`() {
        val s = store.create(
            chatId, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.REPORT, "model-a", 5000L, null, now = 100L,
        )
        scheduler.onCancel = { throw IllegalStateException("scheduler unavailable") }

        val paused = call("schedule_pause", JSONObject().put("id", s.id))
        assertTrue(paused.has("error"))
        assertTrue(paused.getString("error").contains("scheduler unavailable"))
        assertEquals(s, store.get(s.id))

        val cancelled = call("schedule_cancel", JSONObject().put("id", s.id))
        assertTrue(cancelled.has("error"))
        assertTrue(cancelled.getString("error").contains("scheduler unavailable"))
        assertEquals(s, store.get(s.id))
    }

    @Test
    fun `record observation only in running scheduled run once and baseline rules`() {
        val baseline = Observation(
            ObservationStatus.VERIFIED, "https://uni.example", "q1", "Quiz 1", checkedAt = 100L,
        )
        val s = store.create(
            chatId, "Uni", "Check uni", ScheduleKind.RECURRING, "0 9 * * *", null,
            "UTC", ScheduleMode.MONITOR, "model-a", 5000L, baseline, now = 100L,
        )
        val run = store.startRun(s.id, s.revision, 5000L, now = 200L)
        val runInfo = info(ScheduleRunContext(s.id, run.id))
        val registry = listOf(ScheduleRecordObservationTool(store, clock))

        val verifiedArgs = JSONObject()
            .put("status", "verified")
            .put("sourceUrl", "https://uni.example")
            .put("value", "q2")
            .put("summary", "Quiz 2")
        val recorded = call(
            "schedule_record_observation",
            verifiedArgs,
            runInfo,
            registryTools = registry,
            includeRecordTool = false,
        )
        assertFalse(recorded.has("error"))
        assertTrue(recorded.getBoolean("recorded"))
        assertEquals("verified", recorded.getString("status"))
        assertEquals("q2", recorded.getString("value"))
        assertEquals("q2", store.get(s.id)!!.baseline!!.value)
        assertEquals("q2", store.getRun(run.id)!!.observation!!.value)
        assertEquals(fixedInstant.toEpochMilli(), store.getRun(run.id)!!.observation!!.checkedAt)

        val second = call(
            "schedule_record_observation",
            verifiedArgs,
            runInfo,
            registryTools = registry,
            includeRecordTool = false,
        )
        assertTrue(second.has("error"))
        assertEquals("q2", store.get(s.id)!!.baseline!!.value)

        val outside = call(
            "schedule_record_observation",
            verifiedArgs,
            info(null),
            registryTools = registry,
            includeRecordTool = false,
        )
        assertTrue(outside.has("error"))
        assertTrue(outside.getString("error").contains("scheduled run", ignoreCase = true))

        store.finishRun(run.id, RunStatus.SUCCEEDED, now = 300L)
        val run2 = store.startRun(s.id, s.revision, 6000L, now = 400L)
        val unavailableArgs = JSONObject()
            .put("status", "unavailable")
            .put("sourceUrl", "https://uni.example")
            .put("summary", "Portal down")
            .put("value", JSONObject.NULL)
        val unavailable = call(
            "schedule_record_observation",
            unavailableArgs,
            info(ScheduleRunContext(s.id, run2.id)),
            registryTools = registry,
            includeRecordTool = false,
        )
        assertFalse(unavailable.has("error"))
        assertTrue(unavailable.getBoolean("recorded"))
        assertTrue(unavailable.isNull("value"))
        assertEquals(ObservationStatus.UNAVAILABLE, store.getRun(run2.id)!!.observation!!.status)
        assertEquals("q2", store.get(s.id)!!.baseline!!.value)
        assertEquals(ObservationStatus.VERIFIED, store.get(s.id)!!.baseline!!.status)

        store.finishRun(run2.id, RunStatus.SUCCEEDED, now = 500L)
        val finishedRun = call(
            "schedule_record_observation",
            verifiedArgs,
            info(ScheduleRunContext(s.id, run2.id)),
            registryTools = registry,
            includeRecordTool = false,
        )
        assertTrue(finishedRun.has("error"))
    }
}
