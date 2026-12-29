package ai.strawberry.ui.settings

import ai.strawberry.AppPrefs
import ai.strawberry.net.ModelCatalog
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.common.ImageStore
import ai.strawberry.ui.theme.ThemeMode
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Settings state over the activity's real [prefs], [secure] and [store], so a key saved here
 * is the key the next send reads. Secrets only ever surface as a presence flag.
 */
class SettingsViewModel(
    private val prefs: SharedPreferences,
    private val secure: SecurePrefs,
    private val store: ChatStore,
    private val scope: CoroutineScope,
    private val context: Context,
    private val onApiKeySaved: () -> Unit = {},
    private val onHistoryCleared: () -> Unit = {},
) {

    private val _displayName = MutableStateFlow(AppPrefs.displayName(prefs))
    val displayName: StateFlow<String> = _displayName.asStateFlow()

    private val _defaultModelId = MutableStateFlow(AppPrefs.defaultModel(prefs))
    val defaultModelId: StateFlow<String> = _defaultModelId.asStateFlow()

    private val _hasApiKey = MutableStateFlow(secure.apiKey() != null)
    val hasApiKey: StateFlow<Boolean> = _hasApiKey.asStateFlow()

    private val _chatCount = MutableStateFlow(store.summaries().size)
    val chatCount: StateFlow<Int> = _chatCount.asStateFlow()

    private val _approvalTtlHours = MutableStateFlow(AppPrefs.approvalTtlHours(prefs))
    val approvalTtlHours: StateFlow<Long> = _approvalTtlHours.asStateFlow()

    private val _themeMode = MutableStateFlow(AppPrefs.themeMode(prefs))
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    init {
        scope.launch { refresh() }
        scope.launch {
            ModelCatalog.availableFlow.collect {
                if (_defaultModelId.value.isBlank()) {
                    _defaultModelId.value = AppPrefs.defaultModel(prefs)
                }
            }
        }
    }

    /** Re-reads prefs and history, e.g. when the screen is entered after new chats. */
    fun refresh() {
        _displayName.value = AppPrefs.displayName(prefs)
        _chatCount.value = store.summaries().size
        _approvalTtlHours.value = AppPrefs.approvalTtlHours(prefs)
        _themeMode.value = AppPrefs.themeMode(prefs)
    }

    fun saveApiKey(k: String) {
        val key = k.trim()
        if (key.isEmpty()) return
        secure.saveApiKey(key)
        _hasApiKey.value = secure.apiKey() != null
        onApiKeySaved()
    }

    fun setDisplayName(n: String) {
        val name = n.trim()
        AppPrefs.setDisplayName(prefs, name)
        _displayName.value = name
    }

    fun setDefaultModel(id: String) {
        AppPrefs.setDefaultModel(prefs, id)
        _defaultModelId.value = id
    }

    fun setApprovalTtlHours(hours: Long) {
        AppPrefs.setApprovalTtlHours(prefs, hours)
        _approvalTtlHours.value = AppPrefs.approvalTtlHours(prefs)
    }

    fun setThemeMode(mode: ThemeMode) {
        AppPrefs.setThemeMode(prefs, mode)
        _themeMode.value = mode
    }

    fun clearHistory() {
        // Cancel schedules and pending background work before clearing chats so a racing run
        // cannot deliver a message into the freshly cleared history.
        onHistoryCleared()
        store.clearAll()
        ImageStore.clear(context)
        _chatCount.value = store.summaries().size
    }

}
