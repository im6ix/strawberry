package ai.strawberry.schedule

import ai.strawberry.agent.PageCache
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.RunInfo
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import ai.strawberry.tools.ScheduleCancelTool
import ai.strawberry.tools.ScheduleCreateTool
import ai.strawberry.tools.ScheduleListTool
import ai.strawberry.tools.SchedulePauseTool
import ai.strawberry.tools.ScheduleUpdateTool
import android.app.Application
import android.database.sqlite.SQLiteDatabase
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
class ScheduleOwnershipTest {

    private lateinit var app: Application
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, ZoneOffset.UTC)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        app.deleteDatabase("strawberry_schedules.db")
    }

    @Test
    fun `v1 schedule database migrates rows to Strawberry and keeps the target thread`() {
        val chatStore = ChatStore(app)
        val agents = AgentStore(app)
        val strawberry = agents.strawberry()
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val calendarThread = chatStore.mainThread(calendar.id)
        val oldChatId = chatStore.newChat()

        val dbFile = app.getDatabasePath("strawberry_schedules.db")
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.execSQL(
            "CREATE TABLE schedules (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, title TEXT NOT NULL, " +
                "prompt TEXT NOT NULL, kind TEXT NOT NULL, cron TEXT, run_at INTEGER, " +
                "time_zone TEXT NOT NULL, mode TEXT NOT NULL, model_id TEXT NOT NULL, " +
                "enabled INTEGER NOT NULL, revision INTEGER NOT NULL, next_run_at INTEGER, " +
                "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, completed_at INTEGER, " +
                "baseline_source_url TEXT, baseline_value TEXT, baseline_summary TEXT, " +
                "baseline_checked_at INTEGER)",
        )
        db.execSQL(
            "CREATE TABLE schedule_runs (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, schedule_id INTEGER NOT NULL, revision INTEGER NOT NULL, " +
                "scheduled_for INTEGER NOT NULL, started_at INTEGER NOT NULL, finished_at INTEGER, " +
                "status TEXT NOT NULL, error TEXT, message_id INTEGER, observation_status TEXT, " +
                "observation_source_url TEXT, observation_value TEXT, observation_summary TEXT, " +
                "observation_checked_at INTEGER)",
        )
        val insert = "INSERT INTO schedules (chat_id, title, prompt, kind, cron, run_at, time_zone, " +
            "mode, model_id, enabled, revision, next_run_at, created_at, updated_at, completed_at, " +
            "baseline_source_url, baseline_value, baseline_summary, baseline_checked_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        fun addRow(chatId: Long, title: String) {
            db.execSQL(
                insert,
                arrayOf<Any?>(
                    chatId, title, "Check uni", "recurring", "0 9 * * *", null, "UTC",
                    "report", "model-a", 1, 1, 1000L, 100L, 100L, null,
                    null, null, null, null,
                ),
            )
        }
        // One migrated legacy chat thread and one pre-existing agent thread both become
        // Strawberry-owned while retaining their own target thread ids.
        addRow(oldChatId, "Legacy chat schedule")
        addRow(calendarThread.id, "Agent-thread legacy schedule")
        db.version = 1
        db.close()

        val store = ScheduleStore(app)
        val rows = store.list().associateBy { it.title }

        val legacy = rows.getValue("Legacy chat schedule")
        assertEquals(strawberry.id, legacy.agentId)
        assertEquals(oldChatId, legacy.threadId)
        assertEquals(oldChatId, legacy.chatId)

        val agentThreadRow = rows.getValue("Agent-thread legacy schedule")
        assertEquals(strawberry.id, agentThreadRow.agentId)
        assertEquals(calendarThread.id, agentThreadRow.threadId)
        assertEquals(calendarThread.id, agentThreadRow.chatId)
    }

    @Test
    fun `new schedules store explicit owner and target and infer owner from existing thread`() {
        val chatStore = ChatStore(app)
        val agents = AgentStore(app)
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val main = chatStore.mainThread(calendar.id)
        val store = ScheduleStore(app)

        val explicit = store.create(
            chatId = main.id,
            title = "Explicit",
            prompt = "Check exams",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
            agentId = calendar.id,
            threadId = main.id,
        )
        assertEquals(calendar.id, explicit.agentId)
        assertEquals(main.id, explicit.threadId)

        val inferred = store.create(
            chatId = main.id,
            title = "Inferred",
            prompt = "Check exams",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
        )
        assertEquals(calendar.id, inferred.agentId)
        assertEquals(main.id, inferred.threadId)

        val reopened = ScheduleStore(app).get(explicit.id)!!
        assertEquals(calendar.id, reopened.agentId)
        assertEquals(main.id, reopened.threadId)
    }

    @Test
    fun `schedule tools scope to owner agent and create targets the current thread`() = runBlocking {
        val chatStore = ChatStore(app)
        val agents = AgentStore(app)
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val university = agents.create("University", "Checks portal.", "Watch quizzes.")
        val calendarExtra = chatStore.newThread(calendar.id)
        val universityMain = chatStore.mainThread(university.id)
        val store = ScheduleStore(app)
        val scheduler = FakeScheduleScheduler()
        val create = ScheduleCreateTool(
            store = store,
            scheduler = scheduler,
            hasApiKey = { true },
            clock = clock,
            defaultZone = { ZoneOffset.UTC },
        )
        val list = ScheduleListTool(store)
        val update = ScheduleUpdateTool(store, scheduler, clock, { ZoneOffset.UTC })
        val pause = SchedulePauseTool(store, scheduler, clock)
        val cancel = ScheduleCancelTool(store, scheduler)

        fun ctx(agentId: Long, threadId: Long) = RunContext(
            PageCache(),
            {},
            RunInfo(
                chatId = threadId,
                threadId = threadId,
                agentId = agentId,
                agentName = if (agentId == calendar.id) "Calendar" else "University",
                modelId = "model-a",
                clock = clock,
            ),
        )

        val args = JSONObject()
            .put("title", "Exam check")
            .put("prompt", "Check exam dates.")
            .put("kind", "recurring")
            .put("cron", "0 9 * * *")
            .put("timeZone", "UTC")
        val created = create.execute(args, ctx(calendar.id, calendarExtra.id))
        assertTrue(created.ok)
        val id = created.json.getLong("id")
        val saved = store.get(id)!!
        assertEquals(calendar.id, saved.agentId)
        assertEquals(calendarExtra.id, saved.threadId)
        assertEquals(calendarExtra.id, saved.chatId)
        assertEquals(calendarExtra.id, created.json.getLong("threadId"))
        assertEquals(calendar.id, created.json.getLong("agentId"))

        val calendarList = list.execute(JSONObject(), ctx(calendar.id, calendarExtra.id))
        assertEquals(1, calendarList.json.getJSONArray("schedules").length())
        val universityList = list.execute(JSONObject(), ctx(university.id, universityMain.id))
        assertEquals(0, universityList.json.getJSONArray("schedules").length())

        val hijackUpdate = update.execute(JSONObject().put("id", id).put("title", "Hijacked"), ctx(university.id, universityMain.id))
        assertFalse(hijackUpdate.ok)
        val hijackPause = pause.execute(JSONObject().put("id", id), ctx(university.id, universityMain.id))
        assertFalse(hijackPause.ok)
        val hijackCancel = cancel.execute(JSONObject().put("id", id), ctx(university.id, universityMain.id))
        assertFalse(hijackCancel.ok)
        assertEquals(id, store.get(id)!!.id)
        assertTrue(store.get(id)!!.enabled)

        val ownUpdate = update.execute(JSONObject().put("id", id).put("title", "Exam check v2"), ctx(calendar.id, calendarExtra.id))
        assertTrue(ownUpdate.ok)
        assertEquals("Exam check v2", store.get(id)!!.title)

        val ownPause = pause.execute(JSONObject().put("id", id), ctx(calendar.id, calendarExtra.id))
        assertTrue(ownPause.ok)
        val ownCancel = cancel.execute(JSONObject().put("id", id), ctx(calendar.id, calendarExtra.id))
        assertTrue(ownCancel.ok)
        assertNull(store.get(id))
    }

    @Test
    fun `agent schedule creation parks on schedule_manage then resumes into a schedule targeting the current thread`() = runBlocking {
        val chatStore = ChatStore(app)
        val agents = AgentStore(app)
        val approvals = ApprovalStore(app)
        val store = ScheduleStore(app)
        val scheduler = FakeScheduleScheduler()
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        val extra = chatStore.newThread(calendar.id)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "schedule_create",
                JSONObject()
                    .put("title", "Exam check")
                    .put("prompt", "Check exam dates.")
                    .put("kind", "recurring")
                    .put("cron", "0 9 * * *")
                    .put("timeZone", "UTC"),
                id = "call_schedule",
            ),
            ScriptedModel.Step.Answer("Scheduled."),
        )
        val runner = TurnChainRunner(
            store = chatStore,
            agents = agents,
            client = model,
            defaultModel = { "model-a" },
            toolFactory = { _, _, _ ->
                listOf(
                    ScheduleCreateTool(
                        store = store,
                        scheduler = scheduler,
                        hasApiKey = { true },
                        clock = clock,
                        defaultZone = { ZoneOffset.UTC },
                    ),
                )
            },
            approvalStore = approvals,
            clock = clock,
            zone = ZoneOffset.UTC,
        )

        val parked = runner.run(extra.id, "set up a daily check")
        assertTrue(parked.parked)
        val approval = approvals.get(parked.approvalId!!)!!
        assertEquals("schedule_manage", approval.capability)
        assertEquals(
            listOf("Allow once", "Always allow for Calendar", Approval.OPTION_CANCEL),
            approval.options,
        )
        assertTrue(store.list().isEmpty())

        approvals.answer(approval.id, "Allow once", clock.millis())
        val resumed = runner.resumeApproval(approval.id)

        assertEquals("Scheduled.", resumed.answers.single().content)
        val saved = store.list().single()
        assertEquals(calendar.id, saved.agentId)
        assertEquals(extra.id, saved.threadId)
        assertEquals(listOf(saved), scheduler.replaced)
    }

    @Test
    fun `reminder created in a secondary Strawberry thread targets that thread`() = runBlocking {
        val chatStore = ChatStore(app)
        val agents = AgentStore(app)
        val strawberry = agents.strawberry()
        val main = chatStore.mainThread(strawberry.id)
        val extra = chatStore.newThread(strawberry.id)
        val store = ScheduleStore(app)
        val create = ScheduleCreateTool(
            store = store,
            scheduler = FakeScheduleScheduler(),
            hasApiKey = { true },
            clock = clock,
            defaultZone = { ZoneOffset.UTC },
        )
        val ctx = RunContext(
            PageCache(),
            {},
            RunInfo(
                chatId = extra.id,
                threadId = extra.id,
                agentId = strawberry.id,
                agentName = "Strawberry",
                modelId = "model-a",
                clock = clock,
            ),
        )

        val result = create.execute(
            JSONObject()
                .put("title", "Study reminder")
                .put("prompt", "Remind me to study.")
                .put("kind", "once")
                .put("runAt", "2026-12-23T10:30:00Z")
                .put("timeZone", "UTC"),
            ctx,
        )

        assertTrue(result.json.toString(), result.ok)
        val saved = store.get(result.json.getLong("id"))!!
        assertEquals(strawberry.id, saved.agentId)
        assertEquals(extra.id, saved.threadId)
        assertEquals(extra.id, saved.chatId)
        assertEquals(extra.id, result.json.getLong("threadId"))
        assertTrue(chatStore.messages(main.id).isEmpty())
    }
}
