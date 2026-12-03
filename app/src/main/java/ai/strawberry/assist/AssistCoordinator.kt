package ai.strawberry.assist

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.WebViewResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AssistRequest(val url: String)

/**
 * Pauses a run on the page the human must clear. The UI observes [request], shows the engine's
 * WebView, and calls [onAssistTapped]; a clean visible load calls [resume] with true.
 */
class AssistCoordinator(
    private val engine: AndroidWebViewEngine,
    private val scope: CoroutineScope = MainScope(),
) : AssistGateway {

    private val _request = MutableStateFlow<AssistRequest?>(null)
    val request: StateFlow<AssistRequest?> = _request.asStateFlow()

    private var pending: CompletableDeferred<Boolean>? = null

    override suspend fun request(url: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pending = deferred
        _request.value = AssistRequest(url)
        return try {
            deferred.await()
        } finally {
            if (pending === deferred) pending = null
            _request.value = null
        }
    }

    /** Human tapped the "stuck" card: load the page in the visible WebView and watch it land. */
    fun onAssistTapped() {
        val assist = _request.value ?: return
        scope.launch {
            val clean = engine.load(assist.url, visible = true) is WebViewResult.Extracted
            if (clean && _request.value === assist) resume(cleared = true)
        }
    }

    /** Clean visible load (true) or the human gave up (false). */
    fun resume(cleared: Boolean) {
        pending?.complete(cleared)
    }

    fun cancel() = resume(cleared = false)
}
