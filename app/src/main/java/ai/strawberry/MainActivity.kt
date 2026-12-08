package ai.strawberry

import ai.strawberry.agent.AgentLoop
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.assist.AssistCoordinator
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.ModelCatalog
import ai.strawberry.search.DdgSearcher
import ai.strawberry.settings.KeystoreKeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.ChatStore
import ai.strawberry.tools.FindOnPageTool
import ai.strawberry.tools.InteractTool
import ai.strawberry.tools.VisitTool
import ai.strawberry.tools.WebSearchTool
import ai.strawberry.ui.AgentRunner
import ai.strawberry.ui.AssistScreen
import ai.strawberry.ui.AssistSessionImpl
import ai.strawberry.ui.ChatScreen
import ai.strawberry.ui.ChatViewModel
import ai.strawberry.ui.ChatsViewModel
import ai.strawberry.ui.FeedItem
import ai.strawberry.ui.HomeScreen
import ai.strawberry.ui.SettingsScreen
import ai.strawberry.ui.SettingsViewModel
import ai.strawberry.ui.theme.StrawberryTheme
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** Top-level destinations; plain state navigation, no navigation library. */
enum class Screen { Home, Chat, Assist, Settings }

/**
 * Single-activity Compose shell with the shared object graph.
 *
 * Portrait-locked in the manifest for v1: rotation would rebuild this graph and drop a live run.
 */
class MainActivity : ComponentActivity() {

    private var screen by mutableStateOf(Screen.Home)

    /** Non-null while the user is browsing a page manually (login / check) over the current screen. */
    private var browserUrl by mutableStateOf<String?>(null)

    /** False when the agent opened the tab; the engine is already driving that page. */
    private var browserLoad by mutableStateOf(true)

    /** Activity scope: the run and its feed survive navigation between screens. */
    private lateinit var chatViewModel: ChatViewModel
    private lateinit var chatsViewModel: ChatsViewModel
    private lateinit var settingsViewModel: SettingsViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val store = ChatStore(applicationContext)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val secure = SecurePrefs(prefs, KeystoreKeyProvider())
        val engine = AndroidWebViewEngine(this)
        val coordinator = AssistCoordinator(engine)
        val http = OkHttpClient()
        val fast = FastFetcher(http)
        val searcher = DdgSearcher(http)

        chatViewModel = ChatViewModel(
            store = store,
            newRunner = { gateway ->
                // Fresh loop and cache per send: the cache is run state, never session state.
                val cache = PageCache()
                val fetch = FetchEngine(fast, engine, ChallengeDetector(), cache, gateway)
                val registry = ToolRegistry(
                    listOf(WebSearchTool(searcher), VisitTool(fetch), FindOnPageTool(), InteractTool(engine)),
                )
                val client = GoApiClient(GO_ENDPOINT, secure.apiKey().orEmpty(), sessionID(prefs))
                val loop = AgentLoop(client, registry, cache = cache)
                AgentRunner { model, turn, history, emit -> loop.run(model, turn, history, emit) }
            },
            assist = AssistSessionImpl(engine, coordinator),
            defaultModel = {
                prefs.getString("default_model", null) ?: ModelCatalog.DEFAULT_MODEL
            },
        )
        chatsViewModel = ChatsViewModel(store, lifecycleScope, prefs)
        settingsViewModel = SettingsViewModel(prefs, secure, store, lifecycleScope, applicationContext)

        // Live model list: every model the key can use, with FALLBACK while unknown or offline.
        lifecycleScope.launch {
            val key = secure.apiKey().orEmpty()
            if (key.isBlank()) return@launch
            runCatching { GoApiClient(GO_ENDPOINT, key, sessionID(prefs)).listModels() }
                .onSuccess { ModelCatalog.update(it) }
        }

        setContent {
            StrawberryTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val chatState by chatViewModel.state.collectAsState()
                    val assistRequest = chatState.assistRequest

                    // The agent waiting on a human check opens the assist screen by itself.
                    LaunchedEffect(assistRequest) {
                        if (assistRequest != null) screen = Screen.Assist
                    }
                    // The agent driving the shared browser opens the tab over whatever is showing.
                    LaunchedEffect(chatState.interactUrl) {
                        chatState.interactUrl?.let {
                            browserLoad = false
                            browserUrl = it
                        }
                    }
                    // A resolved assist request returns the human to the waiting chat.
                    LaunchedEffect(assistRequest, screen) {
                        if (screen == Screen.Assist && assistRequest == null) screen = Screen.Chat
                    }

                    when (screen) {
                        Screen.Home -> HomeScreen(
                            vm = chatsViewModel,
                            onNewChat = {
                                chatViewModel.newChat()
                                screen = Screen.Chat
                            },
                            onOpenChat = { id ->
                                chatViewModel.open(id)
                                screen = Screen.Chat
                            },
                            onSettings = { screen = Screen.Settings },
                        )
                        Screen.Chat -> ChatScreen(
                            vm = chatViewModel,
                            onBack = { screen = Screen.Home },
                            onNewChat = { chatViewModel.newChat() },
                            onAssist = { screen = Screen.Assist },
                            onOpenUrl = {
                                browserLoad = true
                                browserUrl = it
                            },
                            onOpenBrowser = {
                                browserLoad = true
                                browserUrl = lastVisitedUrl(chatState.feed) ?: ""
                            },
                        )
                        Screen.Assist -> AssistScreen(
                            engine = engine,
                            onStop = {
                                chatViewModel.stop()
                                screen = Screen.Chat
                            },
                            onBack = { screen = Screen.Chat },
                            url = assistRequest?.url.orEmpty(),
                            // Retry the existing visible load; the coordinator owns detection.
                            onContinue = { coordinator.onAssistTapped() },
                        )
                        Screen.Settings -> SettingsScreen(
                            vm = settingsViewModel,
                            onBack = { screen = Screen.Home },
                        )
                    }

                    // Manual in-app browser over the current screen: the run keeps going behind
                    // it, and the shared cookie jar carries any login to every later fetch.
                    browserUrl?.let { url ->
                        AssistScreen(
                            engine = engine,
                            onStop = {},
                            onBack = { browserUrl = null },
                            url = url,
                            manual = true,
                            loadOnOpen = browserLoad,
                        )
                    }
                }
            }
        }
    }

    /** Stable per-install session id; the zen gateway routes by it and 400s without it. */
    private fun sessionID(prefs: SharedPreferences): String {
        prefs.getString("opencode_session", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("opencode_session", id).apply()
        return id
    }

    /** The browser tab opens on the newest page the agent touched, or blank for a fresh tab. */
    private fun lastVisitedUrl(feed: List<FeedItem>): String? =
        feed.filterIsInstance<FeedItem.Visiting>().lastOrNull()?.url
            ?: feed.filterIsInstance<FeedItem.Interacting>().lastOrNull()?.url

    private companion object {
        const val PREFS = "strawberry"
        const val GO_ENDPOINT = "https://opencode.ai/zen/go/v1/chat/completions"
    }
}
