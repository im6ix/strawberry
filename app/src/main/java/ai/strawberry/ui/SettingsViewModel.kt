package ai.strawberry.ui

import ai.strawberry.net.ModelCatalog
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.ChatStore
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
) {

    private val _displayName = MutableStateFlow(readDisplayName())
    val displayName: StateFlow<String> = _displayName.asStateFlow()

    private val _defaultModelId = MutableStateFlow(readDefaultModel())
    val defaultModelId: StateFlow<String> = _defaultModelId.asStateFlow()

    private val _hasApiKey = MutableStateFlow(secure.apiKey() != null)
    val hasApiKey: StateFlow<Boolean> = _hasApiKey.asStateFlow()

    private val _chatCount = MutableStateFlow(store.summaries().size)
    val chatCount: StateFlow<Int> = _chatCount.asStateFlow()

    init {
        scope.launch { refresh() }
    }

    /** Re-reads prefs and history, e.g. when the screen is entered after new chats. */
    fun refresh() {
        _displayName.value = readDisplayName()
        _chatCount.value = store.summaries().size
    }

    fun saveApiKey(k: String) {
        val key = k.trim()
        if (key.isEmpty()) return
        secure.saveApiKey(key)
        _hasApiKey.value = secure.apiKey() != null
    }

    fun setDisplayName(n: String) {
        val name = n.trim()
        prefs.edit().putString(DISPLAY_NAME, name).apply()
        _displayName.value = name
    }

    fun setDefaultModel(id: String) {
        prefs.edit().putString(DEFAULT_MODEL, id).apply()
        _defaultModelId.value = id
    }

    fun clearHistory() {
        store.clearAll()
        ImageStore.clear(context)
        _chatCount.value = store.summaries().size
    }

    private fun readDisplayName(): String = prefs.getString(DISPLAY_NAME, "").orEmpty()

    private fun readDefaultModel(): String =
        prefs.getString(DEFAULT_MODEL, ModelCatalog.DEFAULT_MODEL) ?: ModelCatalog.DEFAULT_MODEL

    private companion object {
        const val DISPLAY_NAME = "display_name"
        const val DEFAULT_MODEL = "default_model"
    }
}
