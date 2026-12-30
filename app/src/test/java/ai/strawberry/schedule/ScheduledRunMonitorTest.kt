package ai.strawberry.schedule

import ai.strawberry.AppPrefs
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.memory.MemoryPrompt
import ai.strawberry.net.ChatModel
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.store.MemoryScope
import ai.strawberry.store.MemoryStore
import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduledRunMonitorTest {

    private lateinit var app: Application
    private lateinit var prefs: SharedPreferences
    private lateinit var secure: SecurePrefs
    private lateinit var store: ScheduleStore
    private lateinit var chatStore: ChatStore
    private lateinit var scheduler: FakeScheduleScheduler
    private lateinit var presence: AppPresence
    private lateinit var notifier: ScheduleNotifier
    private lateinit var events: ChatEvents
    private lateinit var manager: NotificationManager
    private var chatId = 0L

    private val utc = ZoneId.of("UTC")
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private var currentInstant: Instant = fixedInstant
    private val clock: Clock = object : Clock() {
        override fun getZone(): ZoneId = utc
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = currentInstant
    }
    private val due = fixedInstant.toEpochMilli()
    private val expectedNext = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry_schedules.db")
        app.deleteDatabase("strawberry.db")
        prefs = app.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        secure = SecurePrefs(prefs, FakeKeyProvider())
        store = ScheduleStore(app)
        chatStore = ChatStore(app)
        scheduler = FakeScheduleScheduler()
        presence = AppPresence()
        notifier = ScheduleNotifier(app, presence, AgentStore(app))
        events = ChatEvents()
        manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        chatId = chatStore.newChat()
    }

    private fun saveKey() {
        secure.saveApiKey("sk-test-key")
    }

    private fun makeSchedule(
        mode: ScheduleMode,
        baseline: Observation? = null,
        prompt: String = "Check the university portal for new quizzes.",
    ): Schedule = store.create(
        chatId = chatId,
        title = "University updates",
        prompt = prompt,
        kind = ScheduleKind.RECURRING,
        cron = "0 9 * * *",
        runAt = null,
        timeZone = "UTC",
        mode = mode,
        modelId = "model-a",
        nextRunAt = due,
        baseline = baseline,
        now = 100L,
    )

    private fun executor(model: ChatModel): ScheduledRunExecutor {
        val factory = ProductionBackgroundAgentFactory(
            context = app,
            prefs = prefs,
            secure = secure,
            scheduleStore = store,
            clock = clock,
            zone = utc,
            modelFactory = { _, _ -> model },
        )
        return ScheduledRunExecutor(
            chatStore = chatStore,
            scheduleStore = store,
            scheduler = scheduler,
            notifier = notifier,
            chatEvents = events,
            agentFactory = factory,
            clock = clock,
        )
    }

    private fun run(input: ScheduleWorkerInput, model: ChatModel) {
        runBlocking { executor(model).execute(input) }
    }

    private fun toolNames(request: Int, model: ScriptedModel): Set<String> =
        (0 until model.requests[request].tools.length()).map {
            model.requests[request].tools.getJSONObject(it).getJSONObject("function").getString("name")
        }.toSet()

    private fun observationCall(args: JSONObject) = ScriptedModel.Step.Tool(
        "schedule_record_observation",
        args,
        id = "call_1",
    )

    @Test
    fun `first monitor run without baseline records baseline and sends message`() {
        saveKey()
        val schedule = makeSchedule(ScheduleMode.MONITOR)
        val model = ScriptedModel(
            observationCall(
                JSONObject()
                    .put("status", "verified")
                    .put("sourceUrl", "https://uni.example")
                    .put("value", "quiz-1")
                    .put("summary", "Quiz 1"),
            ),
            ScriptedModel.Step.Answer("Baseline saved."),
        )

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        val request = model.requests[0]
        assertEquals("model-a", request.model)
        val system = request.messages[0].content
        assertTrue(system.contains("personal assistant"))
        assertTrue(system.contains("Current local date and time: 2026-12-23 09:30 Wednesday"))
        assertTrue(system.contains("User's time zone: UTC"))
        val user = request.messages[1].content
        assertTrue(user.contains("Check the university portal for new quizzes."))
        assertTrue(user.contains("monitor"))
        assertTrue(user.contains("none yet"))
        val names = toolNames(0, model)
        assertTrue(names.containsAll(setOf("schedule_record_observation", "visit", "web_search", "find_on_page", "interact")))
        assertFalse(names.any { it in setOf("schedule_create", "schedule_update", "schedule_pause", "schedule_cancel") })

        assertEquals("quiz-1", store.get(schedule.id)!!.baseline!!.value)
        val firstRun = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, firstRun.status)
        assertEquals(ObservationStatus.VERIFIED, firstRun.observation!!.status)
        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("Baseline saved.", messages[0].content)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
    }

    @Test
    fun `unchanged monitor run replies NO_REPLY and stays quiet`() {
        saveKey()
        val baseline = Observation(ObservationStatus.VERIFIED, "https://uni.example", "quiz-1", "Quiz 1", 100L)
        val schedule = makeSchedule(ScheduleMode.MONITOR, baseline)
        val model = ScriptedModel(
            observationCall(
                JSONObject()
                    .put("status", "verified")
                    .put("sourceUrl", "https://uni.example")
                    .put("value", "quiz-1")
                    .put("summary", "Quiz 1"),
            ),
            ScriptedModel.Step.Answer(" NO_REPLY "),
        )

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertEquals(RunStatus.SUCCEEDED, store.latestRun(schedule.id)!!.status)
        assertEquals("quiz-1", store.get(schedule.id)!!.baseline!!.value)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
    }

    @Test
    fun `changed monitor run saves message notifies and updates baseline`() {
        saveKey()
        val baseline = Observation(ObservationStatus.VERIFIED, "https://uni.example", "quiz-1", "Quiz 1", 100L)
        val schedule = makeSchedule(ScheduleMode.MONITOR, baseline)
        val model = ScriptedModel(
            observationCall(
                JSONObject()
                    .put("status", "verified")
                    .put("sourceUrl", "https://uni.example")
                    .put("value", "quiz-2")
                    .put("summary", "Quiz 2"),
            ),
            ScriptedModel.Step.Answer("The quiz moved to Friday."),
        )

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("The quiz moved to Friday.", messages[0].content)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals("quiz-2", store.get(schedule.id)!!.baseline!!.value)
    }

    @Test
    fun `unavailable monitor run keeps verified baseline and stays quiet`() {
        saveKey()
        val baseline = Observation(ObservationStatus.VERIFIED, "https://uni.example", "quiz-1", "Quiz 1", 100L)
        val schedule = makeSchedule(ScheduleMode.MONITOR, baseline)
        val model = ScriptedModel(
            observationCall(
                JSONObject()
                    .put("status", "unavailable")
                    .put("sourceUrl", "https://uni.example")
                    .put("value", JSONObject.NULL)
                    .put("summary", "Portal down"),
            ),
            ScriptedModel.Step.Answer("NO_REPLY"),
        )

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        val saved = store.get(schedule.id)!!
        val savedBaseline = saved.baseline!!
        assertEquals(ObservationStatus.VERIFIED, savedBaseline.status)
        assertEquals("quiz-1", savedBaseline.value)
        val run = store.latestRun(schedule.id)!!
        assertEquals(ObservationStatus.UNAVAILABLE, run.observation!!.status)
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun `report run keeps progress bubbles saved before later failure`() {
        saveKey()
        val schedule = makeSchedule(ScheduleMode.REPORT)
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "send_message",
                JSONObject().put("text", "checking first"),
                id = "m1",
            ),
            ScriptedModel.Step.Fail(java.io.IOException("offline")),
        )

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        val messages = chatStore.messages(chatId)
        assertEquals(2, messages.size)
        assertEquals("checking first", messages[0].content)
        assertTrue(messages[1].content.contains("I couldn't run \"University updates\""))
        assertEquals(RunStatus.FAILED, store.latestRun(schedule.id)!!.status)
    }

    @Test
    fun `report run saves every answer including NO_REPLY`() {
        saveKey()
        val schedule = makeSchedule(ScheduleMode.REPORT)
        val model = ScriptedModel(ScriptedModel.Step.Answer("Daily digest."))

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("Daily digest.", messages[0].content)
        assertEquals(1, shadowOf(manager).allNotifications.size)

        val second = store.get(schedule.id)!!
        val secondRunAt = second.nextRunAt!!
        currentInstant = Instant.ofEpochMilli(secondRunAt)
        val model2 = ScriptedModel(ScriptedModel.Step.Answer("NO_REPLY"))
        run(ScheduleWorkerInput(second.id, second.revision, secondRunAt), model2)

        val all = chatStore.messages(chatId)
        assertEquals(2, all.size)
        assertEquals("NO_REPLY", all[1].content)
        assertEquals(2, shadowOf(manager).allNotifications.size)
    }

    @Test
    fun `production factory uses owner agent prompt and model and attributes reply`() {
        saveKey()
        val agents = AgentStore(app)
        val calendar = agents.create(
            name = "Calendar",
            description = "Manages events.",
            instructions = "Track events and report changes.",
            modelId = "owner-model",
        )
        val thread = chatStore.mainThread(calendar.id)
        val schedule = store.create(
            chatId = thread.id,
            title = "Calendar updates",
            prompt = "Check my calendar for changes.",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "schedule-model",
            nextRunAt = due,
            baseline = null,
            now = 100L,
        )
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("Owner update."),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
        )
        val factory = ProductionBackgroundAgentFactory(
            context = app,
            prefs = prefs,
            secure = secure,
            scheduleStore = store,
            clock = clock,
            zone = utc,
            modelFactory = { _, _ -> model },
            agentStore = agents,
            chatStore = chatStore,
        )
        val executor = ScheduledRunExecutor(
            chatStore = chatStore,
            scheduleStore = store,
            scheduler = scheduler,
            notifier = notifier,
            chatEvents = events,
            agentFactory = factory,
            clock = clock,
        )

        runBlocking { executor.execute(ScheduleWorkerInput(schedule.id, schedule.revision, due)) }

        val request = model.requests.first()
        assertEquals("owner-model", request.model)
        val system = request.messages.first().content
        assertTrue(system.contains("You are Calendar"))
        assertTrue(system.contains("Track events and report changes."))
        assertTrue(system.contains("Strawberry"))
        assertTrue(system.contains("delegate tool"))
        assertTrue(system.contains("spawn_agent"))
        val names = toolNames(0, model)
        assertTrue(names.contains("delegate"))
        assertTrue(names.contains("spawn_agent"))
        assertTrue(names.contains("calendar_list"))
        assertTrue(names.contains("calendar_events"))
        val messages = chatStore.messages(thread.id)
        assertEquals(1, messages.size)
        assertEquals("Owner update.", messages[0].content)
        assertEquals(calendar.id, messages[0].senderAgentId)
    }

    @Test
    fun `chat store fallback enables memory injection and learning notes`() {
        saveKey()
        val agents = AgentStore(app)
        val memoryStore = MemoryStore(chatStore)
        val calendar = agents.create("Calendar", "Manages events.", "Track exams.")
        memoryStore.remember(MemoryScope.SHARED, null, "Favorite color is red.", now = 1)
        val thread = chatStore.mainThread(calendar.id)
        val schedule = store.create(
            chatId = thread.id,
            title = "Calendar updates",
            prompt = "Check my calendar for exam changes.",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = due,
            baseline = null,
            now = 100L,
        )
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("Exam moved to Friday."),
            ScriptedModel.Step.Answer("""{"notes":["Exam moved to Friday."]}"""),
        )
        val factory = ProductionBackgroundAgentFactory(
            context = app,
            prefs = prefs,
            secure = secure,
            scheduleStore = store,
            clock = clock,
            zone = utc,
            modelFactory = { _, _ -> model },
            agentStore = agents,
            chatStore = chatStore,
        )
        val executor = ScheduledRunExecutor(
            chatStore = chatStore,
            scheduleStore = store,
            scheduler = scheduler,
            notifier = notifier,
            chatEvents = events,
            agentFactory = factory,
            clock = clock,
        )

        runBlocking { executor.execute(ScheduleWorkerInput(schedule.id, schedule.revision, due)) }

        assertEquals(2, model.requests.size)
        val agentRequest = model.requests[0]
        assertTrue(agentRequest.messages.first().content.contains("Favorite color is red."))
        assertTrue(toolNames(0, model).contains("remember"))
        val notes = memoryStore.pendingNotes()
        assertEquals(listOf("Exam moved to Friday."), notes.map { it.text })
        assertEquals(calendar.id, notes.single().agentId)
        assertEquals(thread.id, notes.single().threadId)
    }

    @Test
    fun `ownerless scheduled run receives shared memory`() {
        saveKey()
        val memoryStore = MemoryStore(app)
        memoryStore.remember(MemoryScope.SHARED, null, "Favorite color is red.", now = 1)
        val schedule = makeSchedule(ScheduleMode.REPORT)
        val model = ScriptedModel(ScriptedModel.Step.Answer("No owner update."))
        val factory = ProductionBackgroundAgentFactory(
            context = app,
            prefs = prefs,
            secure = secure,
            scheduleStore = store,
            clock = clock,
            zone = utc,
            modelFactory = { _, _ -> model },
            memoryStore = memoryStore,
        )
        val executor = ScheduledRunExecutor(
            chatStore = chatStore,
            scheduleStore = store,
            scheduler = scheduler,
            notifier = notifier,
            chatEvents = events,
            agentFactory = factory,
            clock = clock,
        )

        runBlocking { executor.execute(ScheduleWorkerInput(schedule.id, schedule.revision, due)) }

        val system = model.requests.first().messages.first().content
        assertTrue(system.contains(MemoryPrompt.SHARED_TITLE))
        assertTrue(system.contains("Favorite color is red."))
        assertFalse(system.contains(MemoryPrompt.OWN_TITLE))
    }

    @Test
    fun `missing api key fails with chat message and schedules next`() {
        val schedule = makeSchedule(ScheduleMode.REPORT)
        val model = ScriptedModel(ScriptedModel.Step.Answer("unused"))

        run(ScheduleWorkerInput(schedule.id, schedule.revision, due), model)

        assertTrue(model.requests.isEmpty())
        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertTrue(messages[0].content.contains("No API key is saved", ignoreCase = true))
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.FAILED, run.status)
        assertEquals(1L, run.messageId)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
    }
}
