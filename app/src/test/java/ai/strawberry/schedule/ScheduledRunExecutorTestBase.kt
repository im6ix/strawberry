package ai.strawberry.schedule

import ai.strawberry.agent.SentMessage
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class RecordingAgent(
    private val action: suspend (String) -> String,
) : BackgroundAgent {
    val prompts = mutableListOf<String>()
    var closed = false
    override suspend fun run(prompt: String): List<SentMessage> {
        prompts += prompt
        return listOf(SentMessage(0L, action(prompt)))
    }
    override fun close() {
        closed = true
    }
}

internal class RecordingFactory(
    private val make: (Schedule, ScheduleRun, Observation?) -> BackgroundAgent,
) : BackgroundAgentFactory {
    val calls = mutableListOf<Triple<Schedule, ScheduleRun, Observation?>>()
    override fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent {
        calls += Triple(schedule, run, baseline)
        return make(schedule, run, baseline)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
abstract class ScheduledRunExecutorTestBase {

protected lateinit var app: Application
protected lateinit var store: ScheduleStore
protected lateinit var chatStore: ChatStore
protected lateinit var scheduler: FakeScheduleScheduler
protected lateinit var presence: AppPresence
protected lateinit var notifier: ScheduleNotifier
protected lateinit var events: ChatEvents
protected lateinit var manager: NotificationManager
protected var chatId = 0L

protected val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
protected val clock: Clock = Clock.fixed(fixedInstant, ZoneOffset.UTC)
protected val expectedNext = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()


@Before
fun setUp() {
    app = RuntimeEnvironment.getApplication()
    app.deleteDatabase("strawberry_schedules.db")
    app.deleteDatabase("strawberry.db")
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

protected fun due(): Long = fixedInstant.toEpochMilli()

protected fun makeSchedule(
    kind: ScheduleKind = ScheduleKind.RECURRING,
    mode: ScheduleMode = ScheduleMode.REPORT,
    cron: String? = if (kind == ScheduleKind.RECURRING) "0 9 * * *" else null,
    runAt: Long? = if (kind == ScheduleKind.ONCE) due() else null,
    nextRunAt: Long? = due(),
    baseline: Observation? = null,
    enabled: Boolean = true,
    revision: Int = 1,
): Schedule {
    val created = store.create(
        chatId,
        "Uni updates",
        "Check the university portal.",
        kind,
        cron,
        runAt,
        "UTC",
        mode,
        "model-a",
        nextRunAt,
        baseline,
        now = 100L,
    )
    val adjusted = created.copy(enabled = enabled, revision = revision)
    if (adjusted != created) store.update(adjusted)
    return adjusted
}

protected fun input(
    schedule: Schedule,
    scheduledFor: Long = schedule.nextRunAt!!,
    revision: Int = schedule.revision,
) = ScheduleWorkerInput(schedule.id, revision, scheduledFor)

protected fun executor(
    factory: BackgroundAgentFactory,
    chat: ChatStore = chatStore,
    notificationService: ScheduleNotifier = notifier,
) = ScheduledRunExecutor(
    chatStore = chat,
    scheduleStore = store,
    scheduler = scheduler,
    notifier = notificationService,
    chatEvents = events,
    agentFactory = factory,
    clock = clock,
)

protected fun executeAndCollect(
    input: ScheduleWorkerInput,
    executor: ScheduledRunExecutor,
): List<Long> {
    val seen = mutableListOf<Long>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val collector = scope.launch { events.changed.collect { seen += it } }
    try {
        runBlocking { executor.execute(input) }
    } finally {
        collector.cancel()
        scope.cancel()
    }
    return seen
}

protected fun notifications(): List<Notification> = shadowOf(manager).allNotifications
}
