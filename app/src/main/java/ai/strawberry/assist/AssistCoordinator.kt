package ai.strawberry.assist

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.WebViewResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
    private var loadJob: Job? = null

    override suspend fun request(url: String): Boolean {
        // A new request supersedes any stale one so its finally block cannot clear this request.
        pending?.takeIf { !it.isCompleted }?.complete(false)
        loadJob?.cancel()
        loadJob = null

        val deferred = CompletableDeferred<Boolean>()
        val assist = AssistRequest(url)
        pending = deferred
        _request.value = assist
        // The UI opens the assist screen as soon as request appears, so start the visible load
        // immediately; tapping the stuck card or Continue is an idempotent retry.
        onAssistTapped()
        return try {
            deferred.await()
        } finally {
            if (pending === deferred) {
                pending = null
                loadJob?.cancel()
                loadJob = null
                if (_request.value === assist) _request.value = null
            }
        }
    }

    /** Load the page in the visible WebView once and watch it land; repeated taps are no-ops while loading. */
    fun onAssistTapped() {
        val assist = _request.value ?: return
        if (loadJob?.isActive == true) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val clean = engine.load(assist.url, visible = true) is WebViewResult.Extracted
            if (clean && _request.value === assist) {
                loadJob = null
                resume(cleared = true)
            }
        }
        loadJob = job
        job.start()
    }

    /** Clean visible load (true) or the human gave up (false). */
    fun resume(cleared: Boolean) {
        if (!cleared) {
            loadJob?.cancel()
            loadJob = null
        }
        pending?.complete(cleared)
    }

    fun cancel() = resume(cleared = false)
}
