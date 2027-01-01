package ai.strawberry

import ai.strawberry.agent.Tool
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.ApprovalCleanupWorker
import ai.strawberry.approval.ApprovalContinuationWorker
import ai.strawberry.approval.ApprovalManager
import ai.strawberry.approval.ApprovalWorkScheduler
import ai.strawberry.approval.WorkManagerApprovalWorkScheduler
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.WebViewCookieJar
import ai.strawberry.calendar.AndroidCalendarGateway
import ai.strawberry.calendar.AndroidCalendarPermissions
import ai.strawberry.calendar.CalendarGateway
import ai.strawberry.memory.LearningNoteExtractor
import ai.strawberry.memory.MemorySweepScheduler
import ai.strawberry.memory.MemorySweepWorker
import ai.strawberry.memory.MemorySweeper
import ai.strawberry.memory.WorkManagerMemorySweepScheduler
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
import ai.strawberry.search.DdgSearcher
import ai.strawberry.settings.KeyProvider
import ai.strawberry.settings.KeystoreKeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.store.MemoryStore
import ai.strawberry.store.VaultStore
import ai.strawberry.tools.FindOnPageTool
import ai.strawberry.tools.BrowserTool
import ai.strawberry.tools.ScheduleCancelTool
import ai.strawberry.tools.ScheduleCreateTool
import ai.strawberry.tools.ScheduleListTool
import ai.strawberry.tools.SchedulePauseTool
import ai.strawberry.tools.ScheduleUpdateTool
import ai.strawberry.tools.VisitTool
import ai.strawberry.tools.WebSearchTool
import ai.strawberry.tools.calendarTools
import android.content.Context
import android.content.SharedPreferences
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Shared app graph: stores, prefs, scheduler, notifications, tools, and background worker wiring. */
class AppContainer(
    context: Context,
    clock: Clock = Clock.systemDefaultZone(),
    zone: ZoneId = ZoneId.systemDefault(),
    keyProvider: KeyProvider = KeystoreKeyProvider(),
    vaultKeyProvider: KeyProvider = KeystoreKeyProvider("strawberry_vault"),
    private val schedulerOverride: ScheduleScheduler? = null,
    private val approvalWorkSchedulerOverride: ApprovalWorkScheduler? = null,
    private val modelFactory: ((String, String) -> ChatModel)? = null,
    private val memorySweepSchedulerOverride: MemorySweepScheduler? = null,
    private val calendarGatewayOverride: CalendarGateway? = null,
) {
    val appContext: Context = context.applicationContext
    val prefs: SharedPreferences =
        appContext.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE)
    val secure: SecurePrefs = SecurePrefs(prefs, keyProvider)
    val vaultStore: VaultStore = VaultStore(
        appContext.getSharedPreferences("vault", Context.MODE_PRIVATE),
        vaultKeyProvider,
    )
    val chatStore: ChatStore = ChatStore(appContext)
    val agentStore: AgentStore = AgentStore(appContext)
    val approvalStore: ApprovalStore = ApprovalStore(appContext)
    val scheduleStore: ScheduleStore = ScheduleStore(appContext)
    val memoryStore: MemoryStore = MemoryStore(appContext)
    val calendarPermissions: AndroidCalendarPermissions = AndroidCalendarPermissions(appContext)
    val calendarGateway: CalendarGateway =
        calendarGatewayOverride ?: AndroidCalendarGateway(appContext, calendarPermissions)
    val chatEvents: ChatEvents = ChatEvents()
    val presence: AppPresence = AppPresence()
    val notifier: ScheduleNotifier = ScheduleNotifier(appContext, presence, agentStore)
    val clock: Clock = clock
    val zone: ZoneId = zone

    // Deferred so constructing the application graph in unit tests does not require
    // WorkManager to be initialized before a test scheduler override is supplied.
    val scheduler: ScheduleScheduler by lazy {
        schedulerOverride ?: WorkManagerScheduleScheduler(appContext, clock = this.clock)
    }

    val approvalWorkScheduler: ApprovalWorkScheduler by lazy {
        approvalWorkSchedulerOverride ?: WorkManagerApprovalWorkScheduler(appContext)
    }

    val memorySweepScheduler: MemorySweepScheduler by lazy {
        memorySweepSchedulerOverride ?: WorkManagerMemorySweepScheduler(appContext)
    }

    val memorySweeper: MemorySweeper by lazy {
        MemorySweeper(
            memories = memoryStore,
            agents = agentStore,
            modelProvider = {
                val key = secure.apiKey().orEmpty()
                if (key.isBlank()) null else createChatModel(key, AppPrefs.sessionId(prefs))
            },
            defaultModel = { AppPrefs.defaultModel(prefs) },
            now = { clock.millis() },
        )
    }

    val backgroundAgentFactory: ProductionBackgroundAgentFactory by lazy {
        ProductionBackgroundAgentFactory(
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
            approvalStore = approvalStore,
            approvalTtlMillis = { AppPrefs.approvalTtlMillis(prefs) },
            onApprovalCreated = { approval -> approvalManager.onApprovalCreated(approval) },
            memoryStore = memoryStore,
            calendarGateway = calendarGateway,
        )
    }

    val scheduledRunExecutor: ScheduledRunExecutor by lazy {
        ScheduledRunExecutor(
            chatStore = chatStore,
            scheduleStore = scheduleStore,
            scheduler = scheduler,
            notifier = notifier,
            chatEvents = chatEvents,
            agentFactory = backgroundAgentFactory,
            clock = this.clock,
        )
    }

    val approvalManager: ApprovalManager by lazy {
        ApprovalManager(
            approvals = approvalStore,
            agents = agentStore,
            chatStore = chatStore,
            scheduleStore = scheduleStore,
            notifier = notifier,
            presence = presence,
            chatEvents = chatEvents,
            scheduler = approvalWorkScheduler,
            clock = this.clock,
            backgroundResume = { approval, checkpoint, resume, emit ->
                backgroundAgentFactory.resumeParked(approval, checkpoint, resume, emit)
            },
            localResume = { approvalId, emit -> resumeForegroundLocally(approvalId, emit) },
        )
    }

    init {
        chatStore.onBeforeThreadDelete = { threadId ->
            approvalManager.prepareThreadDeleteCleanup(threadId)
        }
        chatStore.onBeforeAgentDelete = { agentId ->
            runCatching { approvalManager.cancelForAgent(agentId, "agent deleted") }
        }
        chatStore.onThreadDeleted = { threadId -> chatEvents.notifyChanged(threadId) }
        val startupNow = clock.millis()
        scheduleStore.recoverInterruptedRuns(startupNow)
        runCatching { approvalManager.recoverInterruptedResumes(startupNow) }
        runCatching { approvalManager.expireOverdue(startupNow) }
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
        ScheduleUpdateTool(
            scheduleStore,
            scheduler,
            clock,
            { zone },
            onScheduleStopped = { scheduleId ->
                approvalManager.cancelForSchedule(scheduleId, "schedule changed")
            },
        ),
        SchedulePauseTool(
            scheduleStore,
            scheduler,
            clock,
            onScheduleStopped = { scheduleId ->
                approvalManager.cancelForSchedule(scheduleId, "schedule paused")
            },
        ),
        ScheduleCancelTool(
            scheduleStore,
            scheduler,
            onScheduleStopped = { scheduleId ->
                approvalManager.cancelForSchedule(scheduleId, "schedule cancelled")
            },
        ),
    )

    fun foregroundCalendarTools(): List<Tool> =
        calendarTools(calendarGateway, clock, zone)

    fun createChatModel(apiKey: String, sessionId: String): ChatModel =
        modelFactory?.invoke(apiKey, sessionId) ?: GoApiClient(GO_API_ENDPOINT, apiKey, sessionId)

    fun learningNoteExtractor(
        client: ChatModel,
        defaultModel: () -> String,
    ): LearningNoteExtractor = LearningNoteExtractor(
        client = client,
        modelId = defaultModel,
        memoryStore = memoryStore,
        clock = { clock.millis() },
    )

    /** Builds a self-contained runner for resuming a parked foreground chain in a worker. */
    internal suspend fun resumeForegroundLocally(
        approvalId: Long,
        emit: (ai.strawberry.agent.LoopEvent) -> Unit,
    ): ai.strawberry.agent.TurnChainResult {
        val engine = AndroidWebViewEngine(appContext)
        return try {
            val gateway = object : AssistGateway {
                override suspend fun request(url: String): Boolean = false
            }
            val key = secure.apiKey().orEmpty()
            val client = createChatModel(key, AppPrefs.sessionId(prefs))
            val http = OkHttpClient()
            val pageHttp = http.newBuilder().cookieJar(WebViewCookieJar()).build()
            val fast = FastFetcher(pageHttp)
            val searcher = DdgSearcher(http)
            val runner = TurnChainRunner(
                store = chatStore,
                agents = agentStore,
                client = client,
                defaultModel = { AppPrefs.defaultModel(prefs) },
                toolFactory = { _, _, cache ->
                    val fetch = FetchEngine(fast, engine, ChallengeDetector(), cache, gateway)
                    listOf(
                        WebSearchTool(searcher),
                        VisitTool(fetch),
                        FindOnPageTool(),
                        BrowserTool(engine, visible = true),
                    ) + foregroundScheduleTools() + foregroundCalendarTools()
                },
                approvalStore = approvalStore,
                approvalTtlMillis = { AppPrefs.approvalTtlMillis(prefs) },
                onApprovalCreated = { approval -> approvalManager.onApprovalCreated(approval) },
                clock = clock,
                zone = zone,
                memoryStore = memoryStore,
                learningExtractor = learningNoteExtractor(client) { AppPrefs.defaultModel(prefs) },
            )
            runner.resumeApproval(approvalId, emit)
        } finally {
            runCatching {
                runBlocking(Dispatchers.Main.immediate) {
                    withContext(NonCancellable) { engine.close() }
                }
            }
        }
    }

    fun scheduleApprovalCleanup() {
        runCatching { approvalWorkScheduler.scheduleCleanup() }
    }

    fun scheduleMemorySweep() {
        runCatching { memorySweepScheduler.schedule() }
    }

    fun clearSchedules() {
        scheduler.cancelAll()
        scheduleStore.clearAll()
        notifier.cancelAll()
    }

    /**
     * Removes a non-supervisor agent: cancels its schedule wakeups and pending approvals,
     * then lets the store remove threads, grants, memory, notes, and the agent row.
     */
    fun deleteAgent(agentId: Long): Boolean {
        val agent = agentStore.get(agentId) ?: return false
        if (agent.isSupervisor) return false
        scheduleStore.list()
            .filter { it.agentId == agentId }
            .forEach { schedule ->
                runCatching { approvalManager.cancelForSchedule(schedule.id, "agent deleted") }
                runCatching { scheduler.cancel(schedule.id) }
                scheduleStore.delete(schedule.id)
            }
        val deleted = chatStore.deleteAgent(agentId)
        if (deleted) {
            runCatching { chatEvents.notifyChanged(chatStore.strawberryAgentId()) }
        }
        return deleted
    }

    val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters,
        ): ListenableWorker? {
            return when (workerClassName) {
                ScheduleWorker::class.java.name ->
                    ScheduleWorker(appContext, workerParameters, scheduledRunExecutor)
                ApprovalContinuationWorker::class.java.name ->
                    ApprovalContinuationWorker(appContext, workerParameters, approvalManager)
                ApprovalCleanupWorker::class.java.name ->
                    ApprovalCleanupWorker(appContext, workerParameters, approvalManager)
                MemorySweepWorker::class.java.name ->
                    MemorySweepWorker(appContext, workerParameters, memorySweeper)
                else -> null
            }
        }
    }
}
