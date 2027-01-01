package ai.strawberry

import ai.strawberry.agent.AgentDeriver
import ai.strawberry.agent.GroupRouter
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.assist.AssistCoordinator
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.WebViewCookieJar
import ai.strawberry.calendar.CalendarPermissionRequester
import ai.strawberry.net.GoApiClient
import ai.strawberry.net.ModelCatalog
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.schedule.GO_API_ENDPOINT
import ai.strawberry.search.DdgSearcher
import ai.strawberry.tools.FindOnPageTool
import ai.strawberry.tools.BrowserTool
import ai.strawberry.tools.VisitTool
import ai.strawberry.tools.WebSearchTool
import ai.strawberry.ui.agents.AgentProfileScreen
import ai.strawberry.ui.agents.AgentProfileViewModel
import ai.strawberry.ui.agents.GroupManagementScreen
import ai.strawberry.ui.agents.GroupManagementViewModel
import ai.strawberry.ui.assist.AssistScreen
import ai.strawberry.ui.assist.AssistSessionImpl
import ai.strawberry.ui.chat.ChatScreen
import ai.strawberry.ui.chat.ChatViewModel
import ai.strawberry.ui.chat.FeedItem
import ai.strawberry.ui.chat.spawnStarterFor
import ai.strawberry.ui.home.ChatsViewModel
import ai.strawberry.ui.home.HomeScreen
import ai.strawberry.ui.memory.MemoryScreen
import ai.strawberry.ui.memory.MemoryViewModel
import ai.strawberry.ui.settings.SettingsScreen
import ai.strawberry.ui.settings.SettingsViewModel
import ai.strawberry.ui.theme.StrawberryTheme
import ai.strawberry.ui.theme.isDark
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Top-level destinations; plain state navigation, no navigation library. */
enum class Screen { Home, Chat, Assist, Settings, Memory, AgentProfile, GroupManagement }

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

    private lateinit var container: AppContainer
    private lateinit var engine: AndroidWebViewEngine

    /** Activity scope: the run and its feed survive navigation between screens. */
    private lateinit var chatViewModel: ChatViewModel
    private lateinit var chatsViewModel: ChatsViewModel
    private lateinit var settingsViewModel: SettingsViewModel
    private lateinit var memoryViewModel: MemoryViewModel

    private var selectedAgentId by mutableStateOf<Long?>(null)
    private var selectedGroupId by mutableStateOf<Long?>(null)
    private var profileReturnScreen by mutableStateOf(Screen.Home)
    private var groupReturnScreen by mutableStateOf(Screen.Home)
    private var agentProfileViewModel: AgentProfileViewModel? = null
    private var groupManagementViewModel: GroupManagementViewModel? = null

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Chat saving works even when notifications are denied. */ }

    private var calendarPermissionContinuation: CancellableContinuation<Map<String, Boolean>>? = null
    private val calendarPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val continuation = calendarPermissionContinuation
        calendarPermissionContinuation = null
        if (continuation != null && continuation.isActive) continuation.resume(result)
    }

    override fun onDestroy() {
        val continuation = calendarPermissionContinuation
        calendarPermissionContinuation = null
        if (continuation != null && continuation.isActive) continuation.resume(emptyMap())
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        container = (applicationContext as StrawberryApp).container
        container.calendarPermissions.requester = object : CalendarPermissionRequester {
            override suspend fun request(permissions: List<String>): Boolean =
                withContext(Dispatchers.Main.immediate) {
                    val result = suspendCancellableCoroutine<Map<String, Boolean>> { cont ->
                        calendarPermissionContinuation?.takeIf { it.isActive }?.resume(emptyMap())
                        calendarPermissionContinuation = cont
                        cont.invokeOnCancellation {
                            if (calendarPermissionContinuation === cont) {
                                calendarPermissionContinuation = null
                            }
                        }
                        try {
                            calendarPermission.launch(permissions.toTypedArray())
                        } catch (_: Exception) {
                            if (calendarPermissionContinuation === cont) {
                                calendarPermissionContinuation = null
                            }
                            if (cont.isActive) cont.resume(emptyMap())
                        }
                    }
                    permissions.all { result[it] == true }
                }
        }
        val prefs = container.prefs
        val secure = container.secure
        val store = container.chatStore
        val engine = AndroidWebViewEngine(this).also { this.engine = it }
        val coordinator = AssistCoordinator(engine)
        val http = OkHttpClient()
        // Fast page fetches share the WebView cookie jar so a browser login authenticates the
        // agent's re-check; DDG search keeps the plain client and carries no site cookies.
        val pageHttp = http.newBuilder().cookieJar(WebViewCookieJar()).build()
        val fast = FastFetcher(pageHttp)
        val searcher = DdgSearcher(http)

        val defaultModel: () -> String = { AppPrefs.defaultModel(prefs) }

        fun createTurnChain(gateway: AssistGateway): TurnChainRunner {
            val client = GoApiClient(GO_API_ENDPOINT, secure.apiKey().orEmpty(), AppPrefs.sessionId(prefs))
            return TurnChainRunner(
                store = store,
                agents = container.agentStore,
                client = client,
                defaultModel = defaultModel,
                toolFactory = { _, _, cache ->
                    val fetch = FetchEngine(fast, engine, ChallengeDetector(), cache, gateway)
                    listOf(
                        WebSearchTool(searcher),
                        VisitTool(fetch),
                        FindOnPageTool(),
                        BrowserTool(engine, visible = true),
                    ) + container.foregroundScheduleTools(
                        onScheduleCreated = { requestNotificationPermissionIfNeeded() },
                    ) + container.foregroundCalendarTools()
                },
                router = GroupRouter(client, defaultModel),
                clock = container.clock,
                zone = container.zone,
                compactionScope = lifecycleScope,
                approvalStore = container.approvalStore,
                approvalTtlMillis = { AppPrefs.approvalTtlMillis(prefs) },
                onApprovalCreated = { approval ->
                    container.approvalManager.onApprovalCreated(approval)
                },
                spawnStarter = spawnStarterFor(
                    chatEvents = container.chatEvents,
                    startSpawnedRun = chatViewModel::startSpawnedRun,
                ),
                memoryStore = container.memoryStore,
                learningExtractor = container.learningNoteExtractor(client, defaultModel),
            )
        }

        chatViewModel = ChatViewModel(
            store = store,
            assist = AssistSessionImpl(engine, coordinator),
            defaultModel = defaultModel,
            agents = container.agentStore,
            newTurnChain = { gateway -> createTurnChain(gateway) },
            deriveAgent = { request ->
                val key = secure.apiKey().orEmpty()
                val client = if (key.isNotBlank()) {
                    GoApiClient(GO_API_ENDPOINT, key, AppPrefs.sessionId(prefs))
                } else {
                    null
                }
                AgentDeriver(client, defaultModel).derive(request)
            },
            approvalStore = container.approvalStore,
            approvalManager = container.approvalManager,
        )
        // Live model list: every model the key can use, with its metadata from /models.
        // Re-run when a key is saved so the first-run key entry populates the picker immediately.
        val refreshModels: () -> Unit = {
            val key = secure.apiKey().orEmpty()
            if (key.isNotBlank()) {
                lifecycleScope.launch {
                    runCatching { GoApiClient(GO_API_ENDPOINT, key, AppPrefs.sessionId(prefs)).listModels() }
                        .onSuccess { ModelCatalog.update(it) }
                }
            }
        }
        refreshModels()

        chatsViewModel = ChatsViewModel(store, lifecycleScope, prefs, container.agentStore)
        memoryViewModel = MemoryViewModel(container.memoryStore, container.agentStore, lifecycleScope)
        settingsViewModel = SettingsViewModel(
            prefs = prefs,
            secure = secure,
            store = store,
            scope = lifecycleScope,
            context = applicationContext,
            onApiKeySaved = refreshModels,
            onHistoryCleared = {
                container.clearSchedules()
                chatViewModel.clearLocalHistoryBeforeStoreClear()
            },
        )
        lifecycleScope.launch {
            container.chatEvents.changed.collect { chatId ->
                chatsViewModel.refresh()
                chatViewModel.refreshFromStore(chatId)
            }
        }
        val hadChatIntent = intent?.hasExtra(ScheduleNotifier.EXTRA_CHAT_ID) == true
        val openedFromIntent = openChatFromIntent(intent)
        val hasVisibleHistory = container.chatStore.summaries().any { it.title.isNotBlank() }
        if (!openedFromIntent && !hadChatIntent && !hasVisibleHistory &&
            chatViewModel.state.value.chatId == null
        ) {
            // Fresh launch (or after clearing history): Strawberry's main thread is the default chat.
            chatViewModel.open(container.chatStore.mainThread(container.agentStore.strawberry().id).id)
            screen = Screen.Chat
        }

        setContent {
            val themeMode by settingsViewModel.themeMode.collectAsState()
            val darkTheme = themeMode.isDark(isSystemInDarkTheme())
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            StrawberryTheme(mode = themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val chatState by chatViewModel.state.collectAsState()
                    val assistRequest = chatState.assistRequest

                    LaunchedEffect(screen, chatState.chatId) {
                        container.presence.setActiveChat(
                            if (screen == Screen.Chat) chatState.chatId else null,
                        )
                    }
                    // The agent waiting on a human check opens the assist screen by itself and
                    // replaces any manual/agent browser overlay sharing the same WebView.
                    LaunchedEffect(assistRequest) {
                        if (assistRequest != null) {
                            browserUrl = null
                            screen = Screen.Assist
                        }
                    }
                    // The agent driving the shared browser opens the tab over whatever is showing.
                    LaunchedEffect(chatState.interactUrl) {
                        val url = chatState.interactUrl
                        if (url != null && chatState.assistRequest == null) {
                            browserLoad = false
                            browserUrl = url
                        } else if (url == null && !browserLoad) {
                            browserUrl = null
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
                                chatViewModel.startNewAgent()
                                screen = Screen.Chat
                            },
                            onOpenChat = { id ->
                                chatViewModel.open(id)
                                screen = Screen.Chat
                            },
                            onSettings = { screen = Screen.Settings },
                            onOpenGroup = { id ->
                                chatViewModel.open(id)
                                screen = Screen.Chat
                            },
                            onOpenAgent = { id -> openAgentProfile(id, Screen.Home) },
                            onManageGroup = { id -> openGroupManagement(id, Screen.Home) },
                        )
                        Screen.Chat -> ChatScreen(
                            vm = chatViewModel,
                            onBack = { screen = Screen.Home },
                            onNewChat = { chatViewModel.newDirectThreadForCurrentAgent() },
                            onAssist = { screen = Screen.Assist },
                            onOpenUrl = {
                                browserLoad = true
                                browserUrl = it
                            },
                            onOpenBrowser = {
                                browserLoad = true
                                browserUrl = lastVisitedUrl(chatState.feed) ?: ""
                            },
                            onManage = {
                                val current = chatState
                                if (current.isGroup) {
                                    current.chatId?.let { openGroupManagement(it, Screen.Chat) }
                                } else {
                                    current.agentId?.let { openAgentProfile(it, Screen.Chat) }
                                }
                            },
                        )
                        Screen.Assist -> if (browserUrl == null) {
                            AssistScreen(
                                engine = engine,
                                onStop = {
                                    chatViewModel.stop()
                                    screen = Screen.Chat
                                },
                                onBack = { screen = Screen.Chat },
                                url = assistRequest?.url.orEmpty(),
                                // The human says they finished: resume the waiting run now.
                                onContinue = { chatViewModel.continueAfterHuman() },
                            )
                        } else {
                            // A manual overlay owns the single shared WebView for this frame.
                            Box(Modifier.fillMaxSize())
                        }
                        Screen.Settings -> SettingsScreen(
                            vm = settingsViewModel,
                            onBack = { screen = Screen.Home },
                            onMemory = {
                                memoryViewModel.refresh()
                                screen = Screen.Memory
                            },
                        )
                        Screen.Memory -> MemoryScreen(
                            vm = memoryViewModel,
                            onBack = {
                                settingsViewModel.refresh()
                                screen = Screen.Settings
                            },
                        )
                        Screen.AgentProfile -> agentProfileViewModel?.let { vm ->
                            val returnTo = profileReturnScreen
                            AgentProfileScreen(
                                vm = vm,
                                onBack = {
                                    chatsViewModel.refresh()
                                    if (returnTo == Screen.Chat) {
                                        chatViewModel.state.value.chatId
                                            ?.let(chatViewModel::refreshFromStore)
                                    }
                                    screen = returnTo
                                },
                                onOpenThread = { id ->
                                    chatViewModel.open(id)
                                    screen = Screen.Chat
                                },
                                onDeleted = { handleAgentDeleted() },
                            )
                        }
                        Screen.GroupManagement -> groupManagementViewModel?.let { vm ->
                            val returnTo = groupReturnScreen
                            GroupManagementScreen(
                                vm = vm,
                                onBack = {
                                    chatsViewModel.refresh()
                                    if (returnTo == Screen.Chat) {
                                        selectedGroupId?.let(chatViewModel::refreshFromStore)
                                    }
                                    screen = returnTo
                                },
                            )
                        }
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
                            onCheckAgain = { target ->
                                browserUrl = null
                                chatViewModel.recheck(target)
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (::container.isInitialized) {
            container.presence.setForeground(true)
            container.approvalManager.expireOverdue()
            chatViewModel.state.value.chatId?.let { chatViewModel.refreshFromStore(it) }
        }
    }

    override fun onStop() {
        super.onStop()
        if (::container.isInitialized) container.presence.setForeground(false)
    }

    private fun openAgentProfile(agentId: Long, from: Screen) {
        selectedAgentId = agentId
        profileReturnScreen = from
        agentProfileViewModel = AgentProfileViewModel(
            agentId = agentId,
            agents = container.agentStore,
            store = container.chatStore,
            scope = lifecycleScope,
            onDeleteAgent = { id -> container.deleteAgent(id) },
        )
        screen = Screen.AgentProfile
    }

    private fun openGroupManagement(threadId: Long, from: Screen) {
        selectedGroupId = threadId
        groupReturnScreen = from
        groupManagementViewModel = GroupManagementViewModel(
            threadId = threadId,
            store = container.chatStore,
            agents = container.agentStore,
            scope = lifecycleScope,
        )
        screen = Screen.GroupManagement
    }

    private fun handleAgentDeleted() {
        val deletedId = selectedAgentId
        val chatState = chatViewModel.state.value
        val currentChat = chatState.chatId
        val ownedChatGone = deletedId != null && chatState.agentId == deletedId
        val threadGone = currentChat != null && !container.chatStore.threadExists(currentChat)
        if (ownedChatGone || threadGone) chatViewModel.stop()
        if (currentChat != null && container.chatStore.threadExists(currentChat)) {
            chatViewModel.refreshFromStore(currentChat)
        }
        chatsViewModel.refresh()
        settingsViewModel.refresh()
        agentProfileViewModel = null
        selectedAgentId = null
        screen = Screen.Home
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openChatFromIntent(intent)
    }

    private fun openChatFromIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val chatId = intent.getLongExtra(ScheduleNotifier.EXTRA_CHAT_ID, -1L)
        if (chatId <= 0L) return false
        val approvalId = intent.getLongExtra(ScheduleNotifier.EXTRA_APPROVAL_ID, -1L)
            .takeIf { it > 0L }
        intent.removeExtra(ScheduleNotifier.EXTRA_CHAT_ID)
        intent.removeExtra(ScheduleNotifier.EXTRA_APPROVAL_ID)
        if (!container.chatStore.chatExists(chatId)) return false
        chatViewModel.open(chatId, approvalId)
        screen = Screen.Chat
        return true
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (AppPrefs.notificationPermissionAsked(container.prefs)) return
        AppPrefs.setNotificationPermissionAsked(container.prefs)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** The browser tab opens on the newest page the agent touched, or blank for a fresh tab. */
    private fun lastVisitedUrl(feed: List<FeedItem>): String? =
        feed.filterIsInstance<FeedItem.Visiting>().lastOrNull()?.url
            ?: feed.filterIsInstance<FeedItem.Interacting>().lastOrNull()?.url
}
