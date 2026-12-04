package ai.strawberry.ui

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
) {

    private val _summaries = MutableStateFlow<List<ChatSummary>>(emptyList())
    val summaries: StateFlow<List<ChatSummary>> = _summaries.asStateFlow()

    private val _displayName = MutableStateFlow(readDisplayName())
    val displayName: StateFlow<String> = _displayName.asStateFlow()

    init {
        scope.launch { refresh() }
    }

    fun refresh() {
        _summaries.value = store.summaries().filter { it.title.isNotBlank() }
        _displayName.value = readDisplayName()
    }

    private fun readDisplayName(): String = prefs.getString(DISPLAY_NAME, "").orEmpty()

    private companion object {
        const val DISPLAY_NAME = "display_name"
    }
}
