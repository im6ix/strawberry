package ai.strawberry.schedule

import ai.strawberry.AppPrefs
import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunInfo
import ai.strawberry.agent.ScheduleRunContext
import ai.strawberry.agent.SystemPrompt
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.WebViewCookieJar
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.GoApiClient
import ai.strawberry.search.DdgSearcher
import ai.strawberry.settings.SecurePrefs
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
) : BackgroundAgentFactory {

    private val appContext = context.applicationContext

    override fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent {
        val modelId = schedule.modelId.ifBlank { AppPrefs.defaultModel(prefs) }
        val apiKey = secure.apiKey().orEmpty()
        if (apiKey.isBlank()) throw IllegalStateException("No API key is saved.")

        val engine = webEngineFactory()
        val cache = PageCache()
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
        val registry = ToolRegistry(
            listOf(
                WebSearchTool(searcher),
                VisitTool(fetch),
                FindOnPageTool(),
                InteractTool(engine),
                ScheduleRecordObservationTool(scheduleStore, clock),
            ),
        )
        val client = modelFactory(apiKey, AppPrefs.sessionId(prefs))
        val loop = AgentLoop(
            client = client,
            registry = registry,
            cache = cache,
            systemPrompt = SystemPrompt.text(clock.instant().atZone(zone)),
            runInfo = {
                RunInfo(
                    chatId = schedule.chatId,
                    modelId = modelId,
                    scheduleRun = ScheduleRunContext(schedule.id, run.id),
                    clock = clock,
                )
            },
        )

        return object : BackgroundAgent {
            private var closed = false

            override suspend fun run(prompt: String): String =
                loop.run(modelId, ChatMessage("user", prompt), emptyList()) { }

            override fun close() {
                if (closed) return
                closed = true
                runBlocking(Dispatchers.Main.immediate) { withContext(NonCancellable) { engine.close() } }
            }
        }
    }
}
