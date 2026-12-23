package ai.strawberry

import ai.strawberry.agent.Tool
import ai.strawberry.net.ChatModel
import ai.strawberry.net.GoApiClient
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.schedule.GO_API_ENDPOINT
import ai.strawberry.schedule.ProductionBackgroundAgentFactory
import ai.strawberry.schedule.ScheduledRunExecutor
import ai.strawberry.schedule.ScheduleScheduler
import ai.strawberry.schedule.ScheduleStore
import ai.strawberry.schedule.ScheduleWorker
import ai.strawberry.schedule.WorkManagerScheduleScheduler
import ai.strawberry.settings.KeyProvider
import ai.strawberry.settings.KeystoreKeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.tools.ScheduleCancelTool
import ai.strawberry.tools.ScheduleCreateTool
import ai.strawberry.tools.ScheduleListTool
import ai.strawberry.tools.SchedulePauseTool
import ai.strawberry.tools.ScheduleUpdateTool
import android.content.Context
import android.content.SharedPreferences
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import java.time.Clock
import java.time.ZoneId

/** Shared app graph: stores, prefs, scheduler, notifications, tools, and background worker wiring. */
class AppContainer(
    context: Context,
    clock: Clock = Clock.systemDefaultZone(),
    zone: ZoneId = ZoneId.systemDefault(),
    keyProvider: KeyProvider = KeystoreKeyProvider(),
    private val schedulerOverride: ScheduleScheduler? = null,
    private val modelFactory: ((String, String) -> ChatModel)? = null,
) {
    val appContext: Context = context.applicationContext
    val prefs: SharedPreferences =
        appContext.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE)
    val secure: SecurePrefs = SecurePrefs(prefs, keyProvider)
    val chatStore: ChatStore = ChatStore(appContext)
    val agentStore: AgentStore = AgentStore(appContext)
    val scheduleStore: ScheduleStore = ScheduleStore(appContext)
    val chatEvents: ChatEvents = ChatEvents()
    val presence: AppPresence = AppPresence()
    val notifier: ScheduleNotifier = ScheduleNotifier(appContext, presence)
    val clock: Clock = clock
    val zone: ZoneId = zone

    init {
        scheduleStore.recoverInterruptedRuns(clock.millis())
    }

    // Deferred so constructing the application graph in unit tests does not require
    // WorkManager to be initialized before a test scheduler override is supplied.
    val scheduler: ScheduleScheduler by lazy {
        schedulerOverride ?: WorkManagerScheduleScheduler(appContext, clock = this.clock)
    }

    val scheduledRunExecutor: ScheduledRunExecutor by lazy {
        ScheduledRunExecutor(
            chatStore = chatStore,
            scheduleStore = scheduleStore,
            scheduler = scheduler,
            notifier = notifier,
            chatEvents = chatEvents,
            agentFactory = ProductionBackgroundAgentFactory(
                context = appContext,
                prefs = prefs,
                secure = secure,
                scheduleStore = scheduleStore,
                clock = this.clock,
                zone = zone,
                modelFactory = modelFactory ?: { key, session ->
                    GoApiClient(GO_API_ENDPOINT, key, session)
                },
                agentStore = agentStore,
                chatStore = chatStore,
            ),
            clock = this.clock,
        )
    }

    fun foregroundScheduleTools(onScheduleCreated: () -> Unit = {}): List<Tool> = listOf(
        ScheduleCreateTool(
            store = scheduleStore,
            scheduler = scheduler,
            hasApiKey = { secure.apiKey() != null },
            clock = clock,
            defaultZone = { zone },
            onScheduleCreated = onScheduleCreated,
        ),
        ScheduleListTool(scheduleStore),
        ScheduleUpdateTool(scheduleStore, scheduler, clock, { zone }),
        SchedulePauseTool(scheduleStore, scheduler, clock),
        ScheduleCancelTool(scheduleStore, scheduler),
    )

    fun clearSchedules() {
        scheduler.cancelAll()
        scheduleStore.clearAll()
        notifier.cancelAll()
    }

    val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters,
        ): ListenableWorker? {
            if (workerClassName == ScheduleWorker::class.java.name) {
                return ScheduleWorker(appContext, workerParameters, scheduledRunExecutor)
            }
            return null
        }
    }
}
