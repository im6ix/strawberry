package ai.strawberry.schedule

import ai.strawberry.AppPrefs
import ai.strawberry.agent.BackgroundRunInfo
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.LoopResume
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.Tool
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.BackgroundResumeResult
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.WebViewCookieJar
import ai.strawberry.calendar.AndroidCalendarGateway
import ai.strawberry.calendar.CalendarGateway
import ai.strawberry.memory.LearningNoteExtractor
import ai.strawberry.net.ChatModel
import ai.strawberry.net.GoApiClient
import ai.strawberry.search.DdgSearcher
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.MemoryStore
import ai.strawberry.tools.FindOnPageTool
import ai.strawberry.tools.InteractTool
import ai.strawberry.tools.ScheduleRecordObservationTool
import ai.strawberry.tools.VisitTool
import ai.strawberry.tools.WebSearchTool
import ai.strawberry.tools.calendarTools
import android.content.Context
import android.content.SharedPreferences
import java.time.Clock
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

internal const val GO_API_ENDPOINT = "https://opencode.ai/zen/go/v1/chat/completions"

/**
 * Builds fresh background agent instances that execute through the same [TurnChainRunner]
 * runtime as foreground chats: owning agent prompt, memory, model, tools, delegation,
 * approvals, checkpoints and limits all apply.
 */
class ProductionBackgroundAgentFactory(
    context: Context,
    private val prefs: SharedPreferences,
    private val secure: SecurePrefs,
    private val scheduleStore: ScheduleStore,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val modelFactory: (String, String) -> ChatModel = { apiKey, sessionId ->
        GoApiClient(GO_API_ENDPOINT, apiKey, sessionId)
    },
    private val webEngineFactory: () -> AndroidWebViewEngine = {
        AndroidWebViewEngine(context.applicationContext)
    },
    agentStore: AgentStore? = null,
    chatStore: ChatStore? = null,
    approvalStore: ApprovalStore? = null,
    private val approvalTtlMillis: () -> Long = {
        TurnChainRunner.DEFAULT_APPROVAL_TTL_MS
    },
    private val onApprovalCreated: ((Approval) -> Unit)? = null,
    memoryStore: MemoryStore? = null,
    calendarGateway: CalendarGateway? = null,
    private val scheduleToolFactory: (() -> List<Tool>)? = null,
) : BackgroundAgentFactory {

    private val appContext = context.applicationContext
    private val resolvedAgentStore: AgentStore = agentStore ?: AgentStore(appContext)
    private val resolvedChatStore: ChatStore = chatStore ?: ChatStore(appContext)
    private val resolvedApprovalStore: ApprovalStore = approvalStore ?: ApprovalStore(appContext)
    private val resolvedMemoryStore: MemoryStore = memoryStore ?: MemoryStore(resolvedChatStore)
    private val resolvedCalendarGateway: CalendarGateway =
        calendarGateway ?: AndroidCalendarGateway(appContext)

    override fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent {
        val apiKey = secure.apiKey().orEmpty()
        if (apiKey.isBlank()) throw IllegalStateException("No API key is saved.")

        val engine = webEngineFactory()
        val client = modelFactory(apiKey, AppPrefs.sessionId(prefs))
        val ownerId = resolvedOwnerId(schedule)
        val fallbackModel = schedule.modelId.ifBlank { AppPrefs.defaultModel(prefs) }
        val background = BackgroundRunInfo(
            scheduleId = schedule.id,
            scheduleRunId = run.id,
            revision = schedule.revision,
            mode = schedule.mode.name.lowercase(),
            threadId = schedule.threadId,
            ownerAgentId = ownerId,
        )
        val runner = buildRunner(
            client = client,
            engine = engine,
            background = background,
            fallbackModel = fallbackModel,
        )

        return object : BackgroundAgent {
            private var closed = false

            override suspend fun run(prompt: String): String {
                val result = runner.runBackground(prompt) { }
                if (result.parked) {
                    val approvalId = result.approvalId
                        ?: error("parked background run has no approval")
                    throw BackgroundRunParkedException(approvalId)
                }
                if (result.stoppedAtLimit) {
                    throw IllegalStateException("the agent turn limit was reached")
                }
                return result.answers.lastOrNull()?.content.orEmpty()
            }

            override fun close() {
                if (closed) return
                closed = true
                closeEngine(engine)
            }
        }
    }

    /**
     * Resumes a scheduled run's parked turn chain with the user's decision, parking again if
     * another approval is required before the final answer.
     */
    suspend fun resumeParked(
        approval: Approval,
        checkpoint: ai.strawberry.agent.ChainCheckpoint,
        resume: LoopResume,
        emit: (LoopEvent) -> Unit,
    ): BackgroundResumeResult {
        val background = checkpoint.background
            ?: return BackgroundResumeResult.Failed("the scheduled checkpoint was incomplete")
        val schedule = scheduleStore.get(background.scheduleId)
            ?: return BackgroundResumeResult.Failed("the schedule no longer exists")
        val apiKey = secure.apiKey().orEmpty()
        if (apiKey.isBlank()) {
            return BackgroundResumeResult.Failed("no API key is saved", "No API key is saved.")
        }
        val engine = webEngineFactory()
        try {
            val client = modelFactory(apiKey, AppPrefs.sessionId(prefs))
            val fallbackModel = schedule.modelId.ifBlank { AppPrefs.defaultModel(prefs) }
            val runner = buildRunner(
                client = client,
                engine = engine,
                background = BackgroundRunInfo(
                    scheduleId = schedule.id,
                    scheduleRunId = background.scheduleRunId,
                    revision = background.revision,
                    mode = background.mode,
                    threadId = schedule.threadId,
                    ownerAgentId = resolvedOwnerId(schedule),
                ),
                fallbackModel = fallbackModel,
            )
            val result = runner.resumeBackground(approval, checkpoint, resume, emit)
            if (result.parked) {
                val approvalId = result.approvalId
                    ?: return BackgroundResumeResult.Failed("the parked run has no approval")
                return BackgroundResumeResult.Parked(approvalId)
            }
            if (result.stoppedAtLimit) {
                return BackgroundResumeResult.Failed("the agent turn limit was reached", null)
            }
            return BackgroundResumeResult.Answer(result.answers.lastOrNull()?.content.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } finally {
            closeEngine(engine)
        }
    }

    private fun resolvedOwnerId(schedule: Schedule): Long {
        if (schedule.agentId > 0L) return schedule.agentId
        return resolvedChatStore.threadOwnerAgentId(schedule.threadId)
            ?: resolvedAgentStore.strawberry().id
    }

    private fun buildRunner(
        client: ChatModel,
        engine: AndroidWebViewEngine,
        background: BackgroundRunInfo?,
        fallbackModel: String,
    ): TurnChainRunner {
        val modelDefault: () -> String = {
            fallbackModel.ifBlank { AppPrefs.defaultModel(prefs) }
        }
        return TurnChainRunner(
            store = resolvedChatStore,
            agents = resolvedAgentStore,
            client = client,
            defaultModel = modelDefault,
            toolFactory = { _, _, cache -> buildTools(engine, cache) },
            clock = clock,
            zone = zone,
            approvalStore = resolvedApprovalStore,
            approvalTtlMillis = approvalTtlMillis,
            onApprovalCreated = onApprovalCreated,
            memoryStore = resolvedMemoryStore,
            learningExtractor = LearningNoteExtractor(
                client = client,
                modelId = modelDefault,
                memoryStore = resolvedMemoryStore,
                clock = { clock.millis() },
            ),
            background = background,
            spawnStarter = { agent, thread, task ->
                val childModel = agent.modelId?.takeIf { it.isNotBlank() }
                    ?: modelDefault()
                val childRunner = TurnChainRunner(
                    store = resolvedChatStore,
                    agents = resolvedAgentStore,
                    client = client,
                    defaultModel = { childModel },
                    toolFactory = { _, _, cache -> buildTools(engine, cache) },
                    clock = clock,
                    zone = zone,
                    approvalStore = resolvedApprovalStore,
                    approvalTtlMillis = approvalTtlMillis,
                    onApprovalCreated = onApprovalCreated,
                    memoryStore = resolvedMemoryStore,
                    learningExtractor = LearningNoteExtractor(
                        client = client,
                        modelId = { childModel },
                        memoryStore = resolvedMemoryStore,
                        clock = { clock.millis() },
                    ),
                )
                childRunner.run(thread.id, task, saveUserMessage = false)
                Unit
            },
        )
    }

    private fun buildTools(engine: AndroidWebViewEngine, cache: PageCache): List<Tool> {
        val pageHttp = OkHttpClient().newBuilder().cookieJar(WebViewCookieJar()).build()
        val fast = FastFetcher(pageHttp)
        val searcher = DdgSearcher(OkHttpClient())
        val fetch = FetchEngine(
            fast,
            engine,
            ChallengeDetector(),
            cache,
            object : AssistGateway {
                override suspend fun request(url: String): Boolean = false
            },
        )
        return buildList {
            add(WebSearchTool(searcher))
            add(VisitTool(fetch))
            add(FindOnPageTool())
            add(InteractTool(engine))
            add(ScheduleRecordObservationTool(scheduleStore, clock))
            addAll(calendarTools(resolvedCalendarGateway, clock, zone))
            scheduleToolFactory?.invoke()?.let { addAll(it) }
        }
    }

    private fun closeEngine(engine: AndroidWebViewEngine) {
        runCatching {
            runBlocking(Dispatchers.Main.immediate) {
                withContext(NonCancellable) { engine.close() }
            }
        }
    }
}
