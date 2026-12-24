package ai.strawberry.schedule

import ai.strawberry.AppPrefs
import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.AskUserTool
import ai.strawberry.agent.ContextBudget
import ai.strawberry.agent.BackgroundCheckpoint
import ai.strawberry.agent.ChainCheckpoint
import ai.strawberry.agent.ChainCheckpointCodec
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.LoopParkSignal
import ai.strawberry.agent.LoopResume
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.PolicyGate
import ai.strawberry.agent.RememberTool
import ai.strawberry.agent.RunInfo
import ai.strawberry.agent.ScheduleRunContext
import ai.strawberry.agent.SystemPrompt
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.agent.TranscriptRenderer
import ai.strawberry.approval.BackgroundResumeResult
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.WebViewCookieJar
import ai.strawberry.memory.LearningNoteExtractor
import ai.strawberry.memory.MemoryPrompt
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.ModelCatalog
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
import android.content.Context
import android.content.SharedPreferences
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray

internal const val GO_API_ENDPOINT = "https://opencode.ai/zen/go/v1/chat/completions"

/** Builds a fresh hidden browser + agent loop for each scheduled background run. */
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
    private val agentStore: AgentStore? = null,
    private val chatStore: ChatStore? = null,
    private val approvalStore: ApprovalStore? = null,
    private val approvalTtlMillis: () -> Long = {
        ai.strawberry.agent.TurnChainRunner.DEFAULT_APPROVAL_TTL_MS
    },
    private val onApprovalCreated: ((Approval) -> Unit)? = null,
    private val memoryStore: MemoryStore? = null,
) : BackgroundAgentFactory {

    private val appContext = context.applicationContext
    private val resolvedMemoryStore: MemoryStore? =
        memoryStore ?: chatStore?.let { MemoryStore(it) }
    private val extractLearnings: Boolean = memoryStore != null

    override fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent {
        val apiKey = secure.apiKey().orEmpty()
        if (apiKey.isBlank()) throw IllegalStateException("No API key is saved.")

        val engine = webEngineFactory()
        val cache = PageCache()
        val registry = buildRegistry(schedule, cache, engine, resolvedMemoryStore)
        val client = modelFactory(apiKey, AppPrefs.sessionId(prefs))
        val owner = chatStore?.threadOwnerAgentId(schedule.chatId)
            ?: runCatching { agentStore?.strawberry()?.id }.getOrNull()
            ?: runCatching { chatStore?.strawberryAgentId() }.getOrNull()
        val agent = owner?.let { agentStore?.get(it) }
        val modelId = agent?.modelId?.takeIf { it.isNotBlank() }
            ?: schedule.modelId.ifBlank { AppPrefs.defaultModel(prefs) }
        val team = agent?.let { current -> agentStore?.directory(current.id) }.orEmpty()
        val now = clock.instant().atZone(zone)
        // Scheduled background runs still use the legacy single-prompt loop, so delegation and
        // spawning stay disabled in the prompt. Scheduled-agent spawning is deferred to Phase 6's
        // background runtime rework (docs/superpowers/plans/2026-12-23-strawberry-multi-agent-phase-6-schedules-and-calendar.md),
        // which moves background runs onto the turn-chain runtime.
        val basePrompt = if (agent != null) {
            SystemPrompt.forAgent(agent, team, now, delegationAvailable = false)
        } else {
            SystemPrompt.text(now)
        }
        val prompt = withMemory(basePrompt, agent, resolvedMemoryStore, modelId)
        val loop = AgentLoop(
            client = client,
            registry = registry,
            cache = cache,
            systemPrompt = prompt,
            runInfo = {
                runInfo(
                    schedule = schedule,
                    scheduleRunId = run.id,
                    agentId = agent?.id ?: owner,
                    agentName = agent?.name.orEmpty(),
                    modelId = modelId,
                )
            },
        )

        return object : BackgroundAgent {
            private var closed = false

            override suspend fun run(prompt: String): String = try {
                val answer = loop.run(modelId, ChatMessage("user", prompt), emptyList()) { }
                recordLearning(agent, schedule.chatId, prompt, answer, client, modelId)
                answer
            } catch (signal: LoopParkSignal) {
                val approval = parkSignal(
                    schedule = schedule,
                    scheduleRunId = run.id,
                    signal = signal,
                    prompt = prompt,
                    fallbackAgentId = owner,
                )
                throw BackgroundRunParkedException(approval.id)
            }

            override fun close() {
                if (closed) return
                closed = true
                closeEngine(engine)
            }
        }
    }

    /**
     * Resumes a scheduled run's parked agent loop with the user's decision, parking again if
     * another approval is required before the final answer.
     */
    suspend fun resumeParked(
        approval: Approval,
        checkpoint: ChainCheckpoint,
        resume: LoopResume,
        emit: (LoopEvent) -> Unit,
    ): BackgroundResumeResult {
        val background = checkpoint.background
            ?: return BackgroundResumeResult.Failed("the scheduled checkpoint was incomplete")
        val schedule = scheduleStore.get(background.scheduleId)
            ?: return BackgroundResumeResult.Failed("the schedule no longer exists")
        val snapshot = checkpoint.frames.lastOrNull()
            ?: return BackgroundResumeResult.Failed("the parked run was incomplete")
        val apiKey = secure.apiKey().orEmpty()
        if (apiKey.isBlank()) {
            return BackgroundResumeResult.Failed("no API key is saved", "No API key is saved.")
        }
        val engine = webEngineFactory()
        try {
            val cache = PageCache().also { it.restore(snapshot.cachePages) }
            val registry = buildRegistry(schedule, cache, engine, resolvedMemoryStore)
            val client = modelFactory(apiKey, AppPrefs.sessionId(prefs))
            val agentId = snapshot.agentId ?: checkpoint.targetIds.firstOrNull() ?: approval.requestingAgentId
            val agent = agentStore?.get(agentId)
            val modelId = snapshot.model.ifBlank {
                agent?.modelId?.takeIf { it.isNotBlank() } ?: schedule.modelId
            }
            val loop = AgentLoop(
                client = client,
                registry = registry,
                cache = cache,
                systemPrompt = snapshot.system.content,
                runInfo = {
                    runInfo(
                        schedule = schedule,
                        scheduleRunId = background.scheduleRunId,
                        agentId = agentId,
                        agentName = agent?.name.orEmpty(),
                        modelId = modelId,
                    )
                },
                providedToolSchemas = JSONArray(snapshot.baseToolsJson),
            )
            val newMessages = newMessages(
                threadId = schedule.chatId,
                agentId = agentId,
                watermark = checkpoint.watermarkMessageId,
            )
            return try {
                val answer = loop.resume(modelId, snapshot, resume, emit, newMessages)
                recordLearning(
                    agent = agent,
                    threadId = schedule.chatId,
                    userText = checkpoint.prompt.ifBlank { snapshot.turn.content },
                    answer = answer,
                    client = client,
                    modelId = modelId,
                )
                BackgroundResumeResult.Answer(answer)
            } catch (signal: LoopParkSignal) {
                val next = parkSignal(
                    schedule = schedule,
                    scheduleRunId = background.scheduleRunId,
                    signal = signal,
                    prompt = checkpoint.prompt,
                    fallbackAgentId = agentId,
                )
                BackgroundResumeResult.Parked(next.id)
            }
        } finally {
            closeEngine(engine)
        }
    }

    private fun buildRegistry(
        schedule: Schedule,
        cache: PageCache,
        engine: AndroidWebViewEngine,
        memoryStore: MemoryStore?,
    ): ToolRegistry {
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
        // SpawnAgentTool is intentionally omitted alongside the disabled delegation prompt until
        // Phase 6 moves scheduled runs onto the turn-chain runtime and their helper starts can be
        // tracked like foreground spawns.
        val tools: List<Tool> = buildList {
            add(WebSearchTool(searcher))
            add(VisitTool(fetch))
            add(FindOnPageTool())
            add(InteractTool(engine))
            add(ScheduleRecordObservationTool(scheduleStore, clock))
            add(AskUserTool())
            if (memoryStore != null) add(RememberTool(memoryStore, clock))
        }
        return ToolRegistry(PolicyGate.wrap(tools))
    }

    private fun runInfo(
        schedule: Schedule,
        scheduleRunId: Long,
        agentId: Long?,
        agentName: String,
        modelId: String,
    ): RunInfo = RunInfo(
        chatId = schedule.chatId,
        modelId = modelId,
        scheduleRun = ScheduleRunContext(schedule.id, scheduleRunId),
        clock = clock,
        agentId = agentId,
        threadId = schedule.chatId,
        agentName = agentName,
        hasGrant = { capability ->
            agentId != null && agentStore?.hasGrant(agentId, capability.key) == true
        },
    )

    private fun newMessages(
        threadId: Long,
        agentId: Long,
        watermark: Long?,
    ): List<ChatMessage> {
        if (watermark == null || chatStore == null) return emptyList()
        val names = agentStore?.list()?.associate { it.id to it.name }.orEmpty()
        return chatStore.messageRows(threadId)
            .filter { it.id > watermark }
            .mapNotNull { row -> TranscriptRenderer.toChatMessage(agentId, names, row.message) }
    }

    private fun parkSignal(
        schedule: Schedule,
        scheduleRunId: Long,
        signal: LoopParkSignal,
        prompt: String,
        fallbackAgentId: Long?,
    ): Approval {
        val store = approvalStore
            ?: error("ApprovalStore is required to park a background approval")
        val deepest = signal.frames.lastOrNull()
            ?: error("parked background chain has no frames")
        val requestingAgentId = deepest.agentId ?: fallbackAgentId
            ?: error("parked background frame has no agent")
        val pendingCall = deepest.pendingCalls.firstOrNull()
        val request = signal.request
        val now = clock.millis()
        val checkpoint = ChainCheckpoint(
            threadId = schedule.chatId,
            targetIds = listOf(requestingAgentId),
            targetIndex = 0,
            answers = emptyList(),
            turnCounter = 1,
            visitedSignatures = emptySet(),
            prompt = prompt,
            promptMessageId = null,
            attachmentPath = null,
            attachmentMime = null,
            rootImages = emptyList(),
            frames = signal.frames,
            background = BackgroundCheckpoint(
                scheduleId = schedule.id,
                scheduleRunId = scheduleRunId,
                revision = schedule.revision,
                mode = schedule.mode.name.lowercase(),
            ),
        )
        val approval = store.createPending(
            threadId = schedule.chatId,
            requestingAgentId = requestingAgentId,
            kind = request.kind,
            capability = request.capability?.key,
            toolName = pendingCall?.name,
            toolCallId = pendingCall?.id,
            question = request.question,
            options = request.options,
            expiresAt = now + approvalTtlMillis().coerceAtLeast(0L),
            now = now,
            payload = request.payload,
            checkpointPayload = { messageId ->
                ChainCheckpointCodec.encode(checkpoint.copy(watermarkMessageId = messageId))
            },
        )
        onApprovalCreated?.invoke(approval)
        return approval
    }

    private fun withMemory(
        basePrompt: String,
        agent: ai.strawberry.store.Agent?,
        memoryStore: MemoryStore?,
        modelId: String,
    ): String {
        if (memoryStore == null || agent == null) return basePrompt
        val memory = MemoryPrompt.format(
            shared = memoryStore.sharedEntries().map { it.text },
            own = memoryStore.agentEntries(agent.id).map { it.text },
            maxTokens = ContextBudget.memoryTokenLimit(
                ContextBudget.usableWindow(ModelCatalog.contextWindow(modelId)),
            ),
        )
        return if (memory.isBlank()) basePrompt else "${basePrompt.trimEnd()}\n\n$memory"
    }

    private suspend fun recordLearning(
        agent: ai.strawberry.store.Agent?,
        threadId: Long,
        userText: String,
        answer: String,
        client: ChatModel,
        modelId: String,
    ) {
        if (!extractLearnings) return
        val store = agent ?: return
        val memories = memoryStore ?: return
        val extractor = LearningNoteExtractor(
            client = client,
            modelId = { modelId },
            memoryStore = memories,
            clock = { clock.millis() },
        )
        val transcript = "User: ${userText.trim()}\n${store.name}: ${answer.trim()}"
        try {
            extractor.extractAndStore(store, threadId, transcript)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Learning extraction is best-effort and never fails a scheduled run.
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
