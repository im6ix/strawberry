package ai.strawberry.ui.home

import ai.strawberry.AppPrefs
import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.ChatSummary
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Home list state: history rows without empty chats, plus the non-secret display name
 * from the shared prefs instance the rest of the app already uses.
 */
class ChatsViewModel(
    private val store: ChatStore,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val agentStore: AgentStore? = null,
) {

    private val _summaries = MutableStateFlow<List<ChatSummary>>(emptyList())
    val summaries: StateFlow<List<ChatSummary>> = _summaries.asStateFlow()

    private val _defaultChat = MutableStateFlow<ChatSummary?>(null)
    val defaultChat: StateFlow<ChatSummary?> = _defaultChat.asStateFlow()

    private val _agents = MutableStateFlow<List<Agent>>(emptyList())
    val agents: StateFlow<List<Agent>> = _agents.asStateFlow()

    private val _displayName = MutableStateFlow(readDisplayName())
    val displayName: StateFlow<String> = _displayName.asStateFlow()

    init {
        scope.launch { refresh() }
    }

    fun refresh() {
        _summaries.value = store.summaries().filter { it.title.isNotBlank() }
        _defaultChat.value = store.defaultChatSummary()
        _agents.value = agentStore?.list().orEmpty()
        _displayName.value = readDisplayName()
    }

    fun createGroup(memberIds: List<Long>, title: String = ""): Long? {
        if (memberIds.isEmpty()) return null
        val thread = runCatching { store.createGroupThread(memberIds, title) }.getOrNull() ?: return null
        refresh()
        return thread.id
    }

    private fun readDisplayName(): String = AppPrefs.displayName(prefs)

}
